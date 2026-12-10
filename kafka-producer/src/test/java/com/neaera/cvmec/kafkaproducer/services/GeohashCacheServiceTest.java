package com.neaera.cvmec.kafkaproducer.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class GeohashCacheServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");

    @Test
    void evictExpiredRemovesMessagesAtOrPastTheirEndTime() {
        GeohashCacheService cache = new GeohashCacheService();
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", NOW.minusSeconds(1)),
                new GeohashPayloadMessage("dqcjq", "0020", NOW.plusSeconds(60)),
                new GeohashPayloadMessage("dqcjr", "0012", NOW),
                new GeohashPayloadMessage("dqcjs", "0013", null)));

        assertEquals(2, cache.evictExpired(NOW));
        assertEquals(1, cache.getByGeohash("dqcjq").size());
        assertFalse(cache.containsGeohash("dqcjr"));
        assertTrue(cache.containsGeohash("dqcjs"));
        assertEquals(0, cache.evictExpired(NOW));
    }
}
