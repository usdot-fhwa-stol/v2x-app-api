package com.neaera.cvmec.kafkaproducer.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import java.time.Duration;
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

    // ------------------------------------------------- expiry and send on change

    private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");
    private static final Duration REFRESH = Duration.ofMinutes(5);

    @Test
    void evictExpiredClearsOnlyGeohashesLeftWithoutARetainedMessage() {
        cache.updateCache(List.of(
                // dqcjq: its only TIM expires.
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", NOW),
                // dqcjr: one TIM expires, another stays.
                new GeohashPayloadMessage("dqcjr", "0020", "TIM", NOW.minusSeconds(1)),
                new GeohashPayloadMessage("dqcjr", "0021", "TIM", NOW.plusSeconds(60)),
                // dqcjs: the TIM expires, a MAP with no end time stays.
                new GeohashPayloadMessage("dqcjs", "0022", "TIM", NOW),
                new GeohashPayloadMessage("dqcjs", "0012", "MAP", null),
                // dqcjt: an expired MAP, never retained.
                new GeohashPayloadMessage("dqcjt", "0013", "MAP", NOW)));

        assertEquals(4, cache.evictExpired(NOW));

        assertEquals(List.of("dqcjq", "dqcjs"), cache.drainPendingRetainedClears().stream().sorted().toList());
        assertFalse(cache.containsGeohash("dqcjq"));
        assertFalse(cache.containsGeohash("dqcjt"));
        assertEquals(1, cache.getByGeohash("dqcjr").size());
        assertEquals(1, cache.getByGeohash("dqcjs").size());
        assertEquals(0, cache.evictExpired(NOW));
        assertTrue(cache.drainPendingRetainedClears().isEmpty());
    }

    @Test
    void aRetainedMessageIsDueOnceThenAgainAfterTheRefreshInterval() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));

        List<GeoHashRoutedMsg> first = cache.messagesDue(NOW, REFRESH);
        assertEquals(1, first.size());
        cache.markSent(first.get(0), NOW);

        assertTrue(cache.messagesDue(NOW.plusSeconds(1), REFRESH).isEmpty());
        assertTrue(cache.messagesDue(NOW.plus(REFRESH).minusSeconds(1), REFRESH).isEmpty());
        assertEquals(1, cache.messagesDue(NOW.plus(REFRESH), REFRESH).size());
    }

    @Test
    void aRetainedMessageNotMarkedSentIsDueAgain() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.messagesDue(NOW, REFRESH);
        // No markSent: the send failed.
        assertEquals(1, cache.messagesDue(NOW.plusSeconds(1), REFRESH).size());
    }

    @Test
    void aChangedPayloadOrEndTimeIsDueAtOnce() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.markSent(cache.messagesDue(NOW, REFRESH).get(0), NOW);

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));
        assertEquals(1, cache.messagesDue(NOW.plusSeconds(1), REFRESH).size());
        cache.markSent(cache.messagesDue(NOW.plusSeconds(1), REFRESH).get(0), NOW.plusSeconds(1));

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", END.plusSeconds(3600))));
        assertEquals(1, cache.messagesDue(NOW.plusSeconds(2), REFRESH).size());
    }

    @Test
    void aRebuildWithTheSameRowsDoesNotResend() {
        List<GeohashPayloadMessage> rows = List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjr", "0020", "TIM", null));
        cache.updateCache(rows);
        cache.messagesDue(NOW, REFRESH).forEach(message -> cache.markSent(message, NOW));

        cache.updateCache(List.copyOf(rows));

        assertTrue(cache.messagesDue(NOW.plusSeconds(1), REFRESH).isEmpty());
        assertTrue(cache.drainPendingRetainedClears().isEmpty());
    }

    @Test
    void messagesThatAreNotRetainedAreDueEveryTick() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0012", "MAP", null)));
        for (int tick = 0; tick < 3; tick++) {
            List<GeoHashRoutedMsg> due = cache.messagesDue(NOW.plusSeconds(tick), REFRESH);
            assertEquals(1, due.size());
            cache.markSent(due.get(0), NOW.plusSeconds(tick));
        }
    }

    @Test
    void markSentIgnoresMessagesNoLongerCached() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        GeoHashRoutedMsg old = cache.messagesDue(NOW, REFRESH).get(0);
        cache.updateCache(List.of());
        cache.markSent(old, NOW);
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        assertEquals(1, cache.messagesDue(NOW.plusSeconds(1), REFRESH).size());
    }

    @Test
    void aFailedClearIsRequeuedUnlessTheGeohashIsRetainedAgain() {
        cache.requeueRetainedClear("dqcjq");
        assertEquals(List.of("dqcjq"), cache.drainPendingRetainedClears());

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.requeueRetainedClear("dqcjq");
        assertTrue(cache.drainPendingRetainedClears().isEmpty());
    }
}
