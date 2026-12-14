package com.neaera.cvmec.kafkaproducer.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GeohashCacheServiceTest {

    private static final Instant END = Instant.parse("2026-12-31T00:00:00Z");

    private GeohashCacheService cache;

    @Test
    void overlappingMapsKeepSeparateKeysAndClearOnlyRemovedCells() {
        RetainProperties props = new RetainProperties();
        props.setMessageTypes(java.util.Set.of("TIM", "MAP"));
        cache = new GeohashCacheService(props);
        var a = new GeohashPayloadMessage("dqcjpsy", "0012aa", "MAP", null, 11L);
        var b = new GeohashPayloadMessage("dqcjpsy", "0012aa", "MAP", null, 12L);
        cache.updateCache(List.of(a, b));
        assertEquals(2, cache.getByGeohash("dqcjpsy").size());
        a.setHexPayload("0012bb");
        cache.updateCache(List.of(a, b));
        assertTrue(cache.drainPendingRetainedClears().isEmpty());
        cache.updateCache(List.of(b));
        var clears = cache.drainPendingRetainedClears();
        assertEquals(1, clears.size());
        var clear = GeoHashRoutedMsg.retainedClear(clears.get(0));
        assertEquals(11L, clear.getMapDeploymentId());
        assertEquals(Instant.EPOCH, clear.getExpiresAt());
        assertEquals(12L, cache.getByGeohash("dqcjpsy").get(0).getMapDeploymentId());
    }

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

    /** @return the pending clears as "geohash:payload", sorted */
    private List<String> drainClears() {
        return cache.drainPendingRetainedClears().stream()
                .map(message -> message.getGeohash() + ":" + HexFormat.of().formatHex(message.getMsgBytes()))
                .sorted()
                .toList();
    }

    @Test
    void removingARetainedMessageQueuesOneClearCarryingThatMessage() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjr", "0012", "MAP", null)));
        assertTrue(drainClears().isEmpty());

        cache.updateCache(List.of());

        // Only the retained message, only once, with its own payload.
        List<GeoHashRoutedMsg> clears = cache.drainPendingRetainedClears();
        assertEquals(1, clears.size());
        assertEquals("dqcjq", clears.get(0).getGeohash());
        assertEquals("001f", HexFormat.of().formatHex(clears.get(0).getMsgBytes()));
        assertTrue(drainClears().isEmpty());
    }

    @Test
    void deletingOneOfTwoDeploymentsInAGeohashClearsThatOne() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));

        assertEquals(List.of("dqcjq:001f"), drainClears());
    }

    @Test
    void aChangedPayloadClearsTheOldMessage() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));

        assertEquals(List.of("dqcjq:001f"), drainClears());
    }

    @Test
    void aChangedEndTimeAloneQueuesNoClear() {
        // Same geohash and payload, so the same topic: the new message replaces it.
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END.plusSeconds(3600))));

        assertTrue(drainClears().isEmpty());
    }

    @Test
    void aGeohashThatOnlyKeepsUnretainedMessagesIsCleared() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjq", "0012", "MAP", null)));

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0012", "MAP", null)));

        assertEquals(List.of("dqcjq:001f"), drainClears());
    }

    @Test
    void aPendingClearIsDroppedOnlyWhenTheSameMessageIsCachedAgain() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.updateCache(List.of());
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        assertTrue(drainClears().isEmpty());

        cache.updateCache(List.of());
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));
        assertEquals(List.of("dqcjq:001f"), drainClears());
    }

    @Test
    void clearingTheCacheQueuesClears() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", END),
                new GeohashPayloadMessage("dqcjq", "0020", "TIM", END)));
        cache.clearCache();
        assertEquals(List.of("dqcjq:001f", "dqcjq:0020"), drainClears());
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
    void evictExpiredRemovesExpiredMessagesAndQueuesNoClears() {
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

        // Their MQTT expiry removes them from the broker.
        assertTrue(drainClears().isEmpty());
        assertFalse(cache.containsGeohash("dqcjq"));
        assertFalse(cache.containsGeohash("dqcjt"));
        assertEquals(1, cache.getByGeohash("dqcjr").size());
        assertEquals(1, cache.getByGeohash("dqcjs").size());
        assertEquals(0, cache.evictExpired(NOW));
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
    void evictionDropsRetainedKeysBeforeLateAcknowledgements() {
        var rows = List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END));
        cache.updateCache(rows);
        GeoHashRoutedMsg old = cache.messagesDue(NOW, REFRESH).get(0);
        assertEquals(1, cache.evictExpired(END));
        cache.markSent(old, NOW);
        cache.updateCache(rows);
        assertEquals(1, cache.messagesDue(NOW, REFRESH).size());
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
    void aFailedClearIsRequeuedUnlessTheMessageIsCachedAgain() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.updateCache(List.of());
        GeoHashRoutedMsg removed = cache.drainPendingRetainedClears().get(0);

        cache.requeueRetainedClear(removed);
        assertEquals(List.of("dqcjq:001f"), drainClears());

        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", END)));
        cache.requeueRetainedClear(removed);
        assertTrue(drainClears().isEmpty());
    }
}
