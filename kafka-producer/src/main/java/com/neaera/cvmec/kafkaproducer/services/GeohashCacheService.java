package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import java.util.ArrayList;
import java.util.Collections;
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

            int totalMessages = geohashCache.values().stream().mapToInt(List::size).sum();
            log.info("Cache updated with {} GeoHashRoutedMsg messages across {} unique geohashes",
                    totalMessages, geohashCache.size());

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
            log.info("Cache cleared");
        } finally {
            lock.writeLock().unlock();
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
