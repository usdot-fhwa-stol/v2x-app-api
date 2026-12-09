package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class GeohashCacheService {

    private final Map<String, List<GeoHashRoutedMsg>> geohashCache = new ConcurrentHashMap<>();
    /**
     * Retained messages that were removed and must be cleared. Each has its
     * own topic on the broker (jpo-mec-deposit derives it from the payload),
     * so the clear carries the removed message itself.
     */
    private final Map<SendKey, GeoHashRoutedMsg> pendingRetainedClears = new LinkedHashMap<>();
    /**
     * Clears that failed and were queued again. One that goes out late may
     * follow its replacement on the same topic, so the geohash's retained
     * messages are sent again after it (see {@link #retainedClearSent}).
     */
    private final Set<SendKey> retriedClears = new HashSet<>();
    /**
     * When each cached retained message was last sent, so unchanged ones are
     * only sent again after the refresh interval. Keyed by content, so a
     * rebuild with the same rows keeps them.
     */
    private final Map<SendKey, Instant> lastSent = new ConcurrentHashMap<>();
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final RetainProperties retainProperties;

    /**
     * @param retainProperties which message types are sent as retained
     */
    public GeohashCacheService(RetainProperties retainProperties) {
        this.retainProperties = retainProperties;
    }

    /**
     * Updates the cache with new geohash payload messages. Each retained
     * message that was cached before and isn't now (including the old version
     * of a changed payload) is queued for {@link #drainPendingRetainedClears()},
     * so its retained copy is cleared.
     * 
     * @param messages List of GeohashPayloadMessage to cache
     */
    public void updateCache(List<GeohashPayloadMessage> messages) {
        lock.writeLock().lock();
        try {
            Map<SendKey, GeoHashRoutedMsg> retainedBefore = retainedMessages();

            // Clear existing cache and add new messages
            geohashCache.clear();

            for (GeohashPayloadMessage message : messages) {
                if (message.getGeohash() != null) {
                    // Convert GeohashPayloadMessage to GeoHashRoutedMsg
                    GeoHashRoutedMsg routedMsg = new GeoHashRoutedMsg(
                            message.getHexPayload(),
                            message.getGeohash(),
                            retainProperties.isRetained(message.getMsgType()),
                            message.getExpiresAt());
                    geohashCache.computeIfAbsent(message.getGeohash(), k -> new ArrayList<>()).add(routedMsg);
                }
            }

            queueRetainedClears(retainedBefore);
            lastSent.keySet().retainAll(cachedKeys());

            int totalMessages = geohashCache.values().stream().mapToInt(List::size).sum();
            log.info("Cache updated with {} GeoHashRoutedMsg messages across {} unique geohashes",
                    totalMessages, geohashCache.size());

        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Removes cached messages whose deployment has reached its end time and
     * drops geohashes left with no messages. No clear is queued: an expired
     * retained message is removed from the broker by its own MQTT expiry. The
     * database query already leaves expired deployments out; this stops them
     * between refreshes.
     *
     * @param now the current time
     * @return the number of messages removed
     */
    public int evictExpired(Instant now) {
        lock.writeLock().lock();
        try {
            int removed = 0;
            Iterator<Map.Entry<String, List<GeoHashRoutedMsg>>> entries = geohashCache.entrySet().iterator();
            while (entries.hasNext()) {
                List<GeoHashRoutedMsg> messages = entries.next().getValue();
                int before = messages.size();
                messages.removeIf(message -> message.getExpiresAt() != null && !message.getExpiresAt().isAfter(now));
                removed += before - messages.size();
                if (messages.isEmpty()) {
                    entries.remove();
                }
            }
            if (removed > 0) {
                lastSent.keySet().retainAll(cachedKeys());
                log.info("Removed {} cached messages that reached their end time", removed);
            }
            return removed;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns the messages to send on this tick: every message that isn't
     * retained, and each retained message that has never been sent or was
     * last sent at least {@code refresh} ago.
     *
     * @param now     the current time
     * @param refresh how often an unchanged retained message is sent again
     * @return the messages due
     */
    public List<GeoHashRoutedMsg> messagesDue(Instant now, Duration refresh) {
        lock.readLock().lock();
        try {
            return geohashCache.values().stream()
                    .flatMap(List::stream)
                    .filter(message -> {
                        if (!message.isRetain()) {
                            return true;
                        }
                        Instant sent = lastSent.get(SendKey.of(message));
                        return sent == null || !sent.plus(refresh).isAfter(now);
                    })
                    .collect(Collectors.toList());
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Records that Kafka acknowledged a retained message. Call only after a
     * successful send, so a failed one is sent again on the next tick. Ignored
     * for messages that aren't retained or are no longer cached.
     *
     * @param message the message sent
     * @param now     when it was sent
     */
    public void markSent(GeoHashRoutedMsg message, Instant now) {
        if (!message.isRetain()) {
            return;
        }
        lock.readLock().lock();
        try {
            SendKey key = SendKey.of(message);
            if (cachedKeys().contains(key)) {
                lastSent.put(key, now);
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Queues a clear again after it failed to send, unless the same message
     * is cached again (and so is sent again instead).
     *
     * @param message the removed retained message whose clear failed
     */
    public void requeueRetainedClear(GeoHashRoutedMsg message) {
        lock.writeLock().lock();
        try {
            SendKey key = SendKey.of(message);
            if (!retainedMessages().containsKey(key)) {
                pendingRetainedClears.putIfAbsent(key, message);
                retriedClears.add(key);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Records that Kafka acknowledged a clear. When the clear had failed
     * before, it went out after any replacement already published for the
     * same geohash, and may have emptied that replacement's topic (a new
     * payload with the same packet ID). The geohash's cached retained
     * messages are then due again, so they go out right after the clear.
     *
     * @param removed the removed retained message whose clear was sent
     */
    public void retainedClearSent(GeoHashRoutedMsg removed) {
        lock.writeLock().lock();
        try {
            if (retriedClears.remove(SendKey.of(removed))) {
                String geohash = removed.getGeohash();
                lastSent.keySet().removeIf(key -> key.geohash().equals(geohash));
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns the retained messages removed since the last call, and forgets
     * them. Send one clear for each before publishing the cache again.
     *
     * @return the removed messages, in the order they were removed
     */
    public List<GeoHashRoutedMsg> drainPendingRetainedClears() {
        lock.writeLock().lock();
        try {
            List<GeoHashRoutedMsg> drained = new ArrayList<>(pendingRetainedClears.values());
            pendingRetainedClears.clear();
            return drained;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Retrieves all geohash routed messages for a specific geohash
     * 
     * @param geohash The geohash key to lookup
     * @return List of GeoHashRoutedMsg for the geohash, or empty list if not found
     */
    public List<GeoHashRoutedMsg> getByGeohash(String geohash) {
        lock.readLock().lock();
        try {
            List<GeoHashRoutedMsg> messages = geohashCache.get(geohash);
            return messages != null ? new ArrayList<>(messages) : Collections.emptyList();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Retrieves all cached geohash routed messages
     * 
     * @return List of all cached GeoHashRoutedMsg objects
     */
    public List<GeoHashRoutedMsg> getAllMessages() {
        lock.readLock().lock();
        try {
            return geohashCache.values().stream()
                    .flatMap(List::stream)
                    .collect(Collectors.toList());
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Checks if a geohash exists in the cache
     * 
     * @param geohash The geohash to check
     * @return true if exists, false otherwise
     */
    public boolean containsGeohash(String geohash) {
        lock.readLock().lock();
        try {
            return geohashCache.containsKey(geohash);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Returns the number of cached messages
     * 
     * @return total number of messages in the cache
     */
    public int getCacheSize() {
        lock.readLock().lock();
        try {
            return geohashCache.values().stream().mapToInt(List::size).sum();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Returns the number of unique geohashes in the cache
     * 
     * @return number of unique geohashes
     */
    public int getUniqueGeohashCount() {
        lock.readLock().lock();
        try {
            return geohashCache.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Clears the entire cache, queueing a clear for every retained message.
     */
    public void clearCache() {
        lock.writeLock().lock();
        try {
            Map<SendKey, GeoHashRoutedMsg> retainedBefore = retainedMessages();
            geohashCache.clear();
            queueRetainedClears(retainedBefore);
            lastSent.clear();
            retriedClears.retainAll(pendingRetainedClears.keySet());
            log.info("Cache cleared");
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * @return the send keys of the retained messages in the cache; call with
     *         a lock held
     */
    private Set<SendKey> cachedKeys() {
        return geohashCache.values().stream()
                .flatMap(List::stream)
                .filter(GeoHashRoutedMsg::isRetain)
                .map(SendKey::of)
                .collect(Collectors.toSet());
    }

    /**
     * What makes a retained message the same as one already sent: its
     * geohash, payload and end time. A change to any of them is sent at once.
     */
    record SendKey(String geohash, String payloadHex, Instant expiresAt) {
        static SendKey of(GeoHashRoutedMsg message) {
            return new SendKey(message.getGeohash(), HexFormat.of().formatHex(message.getMsgBytes()),
                    message.getExpiresAt());
        }

        /** @return geohash and payload, which decide the message's topic */
        String topicKey() {
            return geohash + "/" + payloadHex;
        }
    }

    /**
     * @return the retained messages in the cache by send key; call with a
     *         lock held
     */
    private Map<SendKey, GeoHashRoutedMsg> retainedMessages() {
        Map<SendKey, GeoHashRoutedMsg> retained = new LinkedHashMap<>();
        geohashCache.values().stream()
                .flatMap(List::stream)
                .filter(GeoHashRoutedMsg::isRetain)
                .forEach(message -> retained.putIfAbsent(SendKey.of(message), message));
        return retained;
    }

    /**
     * Queues a clear for each message in {@code retainedBefore} that is no
     * longer cached, and drops pending clears for messages cached again.
     * <p>
     * A changed payload is the old message removed and a new one added, so the
     * old one is cleared; the clear goes out before the new message, keyed by
     * the same geohash, so the two stay in order. When only the end time
     * changes (same geohash and payload, so the same topic), the new message
     * replaces the retained copy and no clear is queued. Call with the write
     * lock held.
     *
     * @param retainedBefore the retained messages before the change
     */
    private void queueRetainedClears(Map<SendKey, GeoHashRoutedMsg> retainedBefore) {
        Map<SendKey, GeoHashRoutedMsg> retainedNow = retainedMessages();
        pendingRetainedClears.keySet().removeAll(retainedNow.keySet());
        retriedClears.removeAll(retainedNow.keySet());
        Set<String> sameTopicNow = retainedNow.keySet().stream()
                .map(SendKey::topicKey)
                .collect(Collectors.toSet());
        retainedBefore.forEach((key, message) -> {
            if (!retainedNow.containsKey(key) && !sameTopicNow.contains(key.topicKey())) {
                pendingRetainedClears.putIfAbsent(key, message);
            }
        });
        if (!pendingRetainedClears.isEmpty()) {
            log.info("{} retained messages to clear", pendingRetainedClears.size());
        }
    }
}