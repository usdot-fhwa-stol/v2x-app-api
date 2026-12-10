package com.neaera.cvmec.kafkaproducer.services;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.neaera.cvmec.kafkaproducer.config.KafkaTopics;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

class KafkaProducerServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");

    private KafkaTemplate<String, byte[]> template;
    private KafkaProducerService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        template = mock(KafkaTemplate.class);
        KafkaTopics topics = new KafkaTopics();
        topics.setGeoHashRoutedMsg("topic.GeoHashRoutedMsg");
        org.mockito.Mockito.when(template.send(anyString(), anyString(), org.mockito.ArgumentMatchers.any(byte[].class)))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        service = new KafkaProducerService(template, topics, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void retainedMessageCarriesRetainAndTheDeploymentEndTime() throws Exception {
        Instant end = NOW.plusSeconds(86400).plusNanos(250);
        GeoHashRoutedMsg message = new GeoHashRoutedMsg("001f", "dqcjq", true, end);

        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg proto = service.toProtobuf(message);

        assertTrue(proto.getRetain());
        assertTrue(proto.hasExpiresAt());
        assertEquals(end.getEpochSecond(), proto.getExpiresAt().getSeconds());
        assertEquals(250, proto.getExpiresAt().getNanos());
        assertArrayEquals(new byte[] { 0x00, 0x1f }, proto.getMsgBytes().toByteArray());
        assertEquals(NOW.getEpochSecond(), proto.getTime().getSeconds());
    }

    @Test
    void retainedMessagesAreKeyedByGeohash() throws Exception {
        service.sendGeoHashRoutedMsgAsProtobuf(new GeoHashRoutedMsg("001f", "dqcjq", true, null));
        verify(template).send(eq("topic.GeoHashRoutedMsg"), eq("dqcjq"), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void retainedClearCarriesTheRemovedMessageWithAnEndTimeAlreadyPassed() throws Exception {
        service.sendRetainedClear(new GeoHashRoutedMsg("001f", "dqcjq", true, NOW.plusSeconds(3600)));

        ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
        verify(template).send(eq("topic.GeoHashRoutedMsg"), eq("dqcjq"), sent.capture());
        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg proto = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                .parseFrom(sent.getValue());
        assertTrue(proto.getRetain());
        // Its own payload, so jpo-mec-deposit can find that TIM's topic.
        assertArrayEquals(new byte[] { 0x00, 0x1f }, proto.getMsgBytes().toByteArray());
        assertEquals("dqcjq", proto.getGeohash());
        // expiresAt = Timestamp(seconds 0): "clear only".
        assertTrue(proto.hasExpiresAt());
        assertEquals(0, proto.getExpiresAt().getSeconds());
        assertEquals(0, proto.getExpiresAt().getNanos());
    }

    @Test
    void otherMessagesAreNotRetained() throws Exception {
        GeoHashRoutedMsg message = new GeoHashRoutedMsg("001f", "dqcjq", false, null);
        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg proto = service.toProtobuf(message);
        assertFalse(proto.getRetain());
        // No end time: expiresAt is unset.
        assertFalse(proto.hasExpiresAt());

        service.sendGeoHashRoutedMsgAsProtobuf(message);
        verify(template).send(eq("topic.GeoHashRoutedMsg"), anyString(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void aFailedSendCompletesExceptionally() {
        org.mockito.Mockito.when(template.send(anyString(), anyString(), org.mockito.ArgumentMatchers.any(byte[].class)))
                .thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new RuntimeException("broker down")));
        assertTrue(service.sendGeoHashRoutedMsgAsProtobuf(new GeoHashRoutedMsg("001f", "dqcjq", true, null))
                .isCompletedExceptionally());
    }
}
