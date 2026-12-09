package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashSet;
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
    /** Geohashes whose retained message was removed and must be cleared. */
    private final Set<String> pendingRetainedClears = new LinkedHashSet<>();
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
     * Updates the cache with new geohash payload messages. A geohash that had
     * a retained message before and has none now is queued for
     * {@link #drainPendingRetainedClears()}, so its retained copy is cleared.
     * 
     * @param messages List of GeohashPayloadMessage to cache
     */
    public void updateCache(List<GeohashPayloadMessage> messages) {
        lock.writeLock().lock();
        try {
            Set<String> retainedBefore = retainedGeohashes();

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
     * Removes cached messages whose deployment has reached its end time,
     * drops geohashes left with no messages, and queues a clear for each
     * geohash left without a retained message. The database query already
     * leaves expired deployments out; this stops them between refreshes.
     *
     * @param now the current time
     * @return the number of messages removed
     */
    public int evictExpired(Instant now) {
        lock.writeLock().lock();
        try {
            Set<String> retainedBefore = retainedGeohashes();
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
                queueRetainedClears(retainedBefore);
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
     * Queues a clear again after it failed to send, unless the geohash has a
     * retained message again (which replaces the retained copy anyway).
     *
     * @param geohash the geohash whose clear failed
     */
    public void requeueRetainedClear(String geohash) {
        lock.writeLock().lock();
        try {
            if (!retainedGeohashes().contains(geohash)) {
                pendingRetainedClears.add(geohash);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns the geohashes whose retained message has been removed since the
     * last call, and forgets them. Send one clear for each before publishing
     * the cache again.
     *
     * @return the geohashes to clear, in the order they were removed
     */
    public List<String> drainPendingRetainedClears() {
        lock.writeLock().lock();
        try {
            List<String> drained = new ArrayList<>(pendingRetainedClears);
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
     * Clears the entire cache, queueing a clear for every geohash that had a
     * retained message.
     */
    public void clearCache() {
        lock.writeLock().lock();
        try {
            Set<String> retainedBefore = retainedGeohashes();
            geohashCache.clear();
            queueRetainedClears(retainedBefore);
            lastSent.clear();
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
    }

    /**
     * @return the geohashes that currently have at least one retained message;
     *         call with the write lock held
     */
    private Set<String> retainedGeohashes() {
        return geohashCache.entrySet().stream()
                .filter(entry -> entry.getValue().stream().anyMatch(GeoHashRoutedMsg::isRetain))
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Queues a clear for each geohash in {@code retainedBefore} that no longer
     * has a retained message, and drops pending clears for geohashes that have
     * one again (the new message replaces the retained copy). Call with the
     * write lock held.
     *
     * @param retainedBefore geohashes that had a retained message before the change
     */
    private void queueRetainedClears(Set<String> retainedBefore) {
        Set<String> retainedNow = retainedGeohashes();
        pendingRetainedClears.removeAll(retainedNow);
        for (String geohash : retainedBefore) {
            if (!retainedNow.contains(geohash)) {
                pendingRetainedClears.add(geohash);
            }
        }
        if (!pendingRetainedClears.isEmpty()) {
            log.info("{} geohashes have a retained message to clear", pendingRetainedClears.size());
        }
    }
}
