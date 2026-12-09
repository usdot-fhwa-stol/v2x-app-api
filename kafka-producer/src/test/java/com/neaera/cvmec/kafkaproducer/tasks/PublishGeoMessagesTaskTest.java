package com.neaera.cvmec.kafkaproducer.tasks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import com.neaera.cvmec.kafkaproducer.services.GeohashCacheService;
import com.neaera.cvmec.kafkaproducer.services.KafkaProducerService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PublishGeoMessagesTaskTest {

    private static final Instant START = Instant.parse("2026-12-09T12:00:00Z");

    /** A clock the test moves forward by hand. */
    private static final class SteppingClock extends Clock {
        private Instant now = START;

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final List<GeoHashRoutedMsg> sent = new ArrayList<>();
    private final List<String> cleared = new ArrayList<>();
    private boolean failSends;
    private SteppingClock clock;
    private GeohashCacheService cache;
    private PublishGeoMessagesTask task;

    @BeforeEach
    void setUp() {
        clock = new SteppingClock();
        RetainProperties retain = new RetainProperties();
        retain.setRefreshInterval(Duration.ofMinutes(5));
        cache = new GeohashCacheService(retain);
        KafkaProducerService producer = mock(KafkaProducerService.class);
        when(producer.sendGeoHashRoutedMsgAsProtobuf(any())).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return failSends ? CompletableFuture.failedFuture(new RuntimeException("broker down"))
                    : CompletableFuture.completedFuture(null);
        });
        when(producer.sendRetainedClear(anyString())).thenAnswer(invocation -> {
            cleared.add(invocation.getArgument(0));
            return failSends ? CompletableFuture.failedFuture(new RuntimeException("broker down"))
                    : CompletableFuture.completedFuture(null);
        });
        task = new PublishGeoMessagesTask(cache, producer, retain, clock);
    }

    @AfterEach
    void tearDown() {
        task.shutdown();
    }

    private List<String> tick() {
        sent.clear();
        cleared.clear();
        task.publishCachedMessages();
        clock.advance(Duration.ofSeconds(1));
        return sent.stream().map(GeoHashRoutedMsg::getGeohash).sorted().toList();
    }

    @Test
    void retainedMessagesAreSentOnChangeAndOnRefreshOthersEveryTick() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", null),
                new GeohashPayloadMessage("dqcjr", "0012", "MAP", null)));

        assertEquals(List.of("dqcjq", "dqcjr"), tick());
        assertEquals(List.of("dqcjr"), tick());
        assertEquals(List.of("dqcjr"), tick());

        clock.advance(Duration.ofMinutes(5));
        assertEquals(List.of("dqcjq", "dqcjr"), tick());
        assertEquals(List.of("dqcjr"), tick());
    }

    @Test
    void aChangedRetainedMessageIsSentAtOnce() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", null)));
        tick();
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "0020", "TIM", null)));
        assertEquals(List.of("dqcjq"), tick());
        assertTrue(cleared.isEmpty());
    }

    @Test
    void aFailedSendIsRetriedOnTheNextTick() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", null)));
        failSends = true;
        assertEquals(List.of("dqcjq"), tick());
        failSends = false;
        assertEquals(List.of("dqcjq"), tick());
        assertEquals(List.of(), tick());
    }

    @Test
    void anExpiredRetainedMessageStopsAndIsClearedWithinATick() {
        cache.updateCache(List.of(
                new GeohashPayloadMessage("dqcjq", "001f", "TIM", START.plusSeconds(2)),
                new GeohashPayloadMessage("dqcjr", "0012", "MAP", START.plusSeconds(2))));

        assertEquals(List.of("dqcjq", "dqcjr"), tick());
        assertEquals(List.of("dqcjr"), tick());

        // Now at expires_at: nothing is sent, and the retained TIM is cleared.
        assertEquals(List.of(), tick());
        assertEquals(List.of("dqcjq"), cleared);
        tick();
        assertTrue(cleared.isEmpty());
    }

    @Test
    void aFailedClearIsSentAgain() {
        cache.updateCache(List.of(new GeohashPayloadMessage("dqcjq", "001f", "TIM", null)));
        tick();
        cache.updateCache(List.of());
        failSends = true;
        tick();
        assertEquals(List.of("dqcjq"), cleared);
        failSends = false;
        tick();
        assertEquals(List.of("dqcjq"), cleared);
        tick();
        assertTrue(cleared.isEmpty());
    }
}
