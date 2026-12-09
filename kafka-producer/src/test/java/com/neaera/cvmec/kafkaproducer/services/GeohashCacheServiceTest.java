package com.neaera.cvmec.kafkaproducer.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GeohashCacheServiceTest {

    private static final Instant END = Instant.parse("2026-12-31T00:00:00Z");

    private GeohashCacheService cache;

    @BeforeEach
    void setUp() {
        cache = new GeohashCacheService(new RetainProperties());
    }

    @Test
    void timsAreRetainedWithTheirEndTimeAndOtherTypesAreNot() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjr", "0012", "MAP", null)));

        GeoHashRoutedMsg tim = cache.getByGeohash("dqcjq").get(0);
        assertTrue(tim.isRetain());
        assertEquals(END, tim.getExpiresAt());
        assertFalse(cache.getByGeohash("dqcjr").get(0).isRetain());
    }

    @Test
    void removingARetainedMessageQueuesOneClear() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjr", "0012", "MAP", null)));
        assertTrue(cache.drainPendingRetainedClears().isEmpty());

        cache.updateCache(List.of());

        // Only the geohash that had a retained message, and only once.
        assertEquals(List.of("dqcjq"), cache.drainPendingRetainedClears());
        assertTrue(cache.drainPendingRetainedClears().isEmpty());
    }

    @Test
    void aGeohashThatKeepsARetainedMessageIsNotCleared() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));

        assertTrue(cache.drainPendingRetainedClears().isEmpty());
    }

    @Test
    void aGeohashThatOnlyKeepsUnretainedMessagesIsCleared() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjq", "0012", "MAP", null)));

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0012", "MAP", null)));

        assertEquals(List.of("dqcjq"), cache.drainPendingRetainedClears());
    }

    @Test
    void aPendingClearIsDroppedWhenTheGeohashGetsARetainedMessageAgain() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.updateCache(List.of());
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));

        assertTrue(cache.drainPendingRetainedClears().isEmpty());
    }

    @Test
    void clearingTheCacheQueuesClears() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.clearCache();
        assertEquals(List.of("dqcjq"), cache.drainPendingRetainedClears());
    }

    @Test
    void retainedMessageTypesAreConfigurableAndCaseInsensitive() {
        RetainProperties properties = new RetainProperties();
        properties.setMessageTypes(new java.util.LinkedHashSet<>(List.of("tim", "MAP")));
        assertTrue(properties.isRetained("TIM"));
        assertTrue(properties.isRetained("map"));
        assertFalse(properties.isRetained("SPAT"));
        assertFalse(properties.isRetained(null));
    }
}
