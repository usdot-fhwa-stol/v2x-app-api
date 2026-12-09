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
        service = new KafkaProducerService(template, topics, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void expirySecondsComeFromTheDeploymentEndTime() {
        assertEquals(0, KafkaProducerService.expirySeconds(null, NOW));
        assertEquals(3600, KafkaProducerService.expirySeconds(NOW.plusSeconds(3600), NOW));
        // Rounded up, so the message never expires before the deployment ends.
        assertEquals(2, KafkaProducerService.expirySeconds(NOW.plusMillis(1500), NOW));
        // Past its end time but not yet deactivated: expire at once, not never.
        assertEquals(1, KafkaProducerService.expirySeconds(NOW, NOW));
        assertEquals(1, KafkaProducerService.expirySeconds(NOW.minusSeconds(60), NOW));
        assertEquals(Integer.MAX_VALUE, KafkaProducerService.expirySeconds(Instant.MAX, NOW));
    }

    @Test
    void retainedMessageCarriesRetainAndExpiry() throws Exception {
        GeoHashRoutedMsg message = new GeoHashRoutedMsg("001f", "dqcjq", true, NOW.plusSeconds(86400));

        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg proto = service.toProtobuf(message);

        assertTrue(proto.getRetain());
        assertEquals(86400, proto.getExpirySeconds());
        assertArrayEquals(new byte[] { 0x00, 0x1f }, proto.getMsgBytes().toByteArray());
        assertEquals(NOW.getEpochSecond(), proto.getTime().getSeconds());
    }

    @Test
    void retainedMessagesAreKeyedByGeohash() throws Exception {
        service.sendGeoHashRoutedMsgAsProtobuf(new GeoHashRoutedMsg("001f", "dqcjq", true, null));
        verify(template).send(eq("topic.GeoHashRoutedMsg"), eq("dqcjq"), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void retainedClearIsRetainedWithAnEmptyPayload() throws Exception {
        service.sendRetainedClear("dqcjq");

        ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
        verify(template).send(eq("topic.GeoHashRoutedMsg"), eq("dqcjq"), sent.capture());
        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg proto = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                .parseFrom(sent.getValue());
        assertTrue(proto.getRetain());
        assertTrue(proto.getMsgBytes().isEmpty());
        assertEquals("dqcjq", proto.getGeohash());
        assertEquals(0, proto.getExpirySeconds());
    }

    @Test
    void otherMessagesAreNotRetained() throws Exception {
        GeoHashRoutedMsg message = new GeoHashRoutedMsg("001f", "dqcjq", false, null);
        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg proto = service.toProtobuf(message);
        assertFalse(proto.getRetain());
        assertEquals(0, proto.getExpirySeconds());

        service.sendGeoHashRoutedMsgAsProtobuf(message);
        verify(template).send(eq("topic.GeoHashRoutedMsg"), anyString(), org.mockito.ArgumentMatchers.any());
    }
}
