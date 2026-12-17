package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import org.junit.jupiter.api.Test;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

public class ProtobufSerializationTest {

    @Test
    public void testProtobufSerialization() {
        // Create a sample Java object
        GeoHashRoutedMsg javaMessage = new GeoHashRoutedMsg();
        javaMessage.setMsgBytes("48656c6c6f20576f726c64"); // "Hello World" in hex
        javaMessage.setGeohash("9q8yy");

        // Convert to protobuf
        Instant instant = Instant.now();
        Timestamp timestamp = Timestamp.newBuilder()
                .setSeconds(instant.getEpochSecond())
                .setNanos(instant.getNano())
                .build();

        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg protobufMessage = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                .newBuilder()
                .setMsgBytes(ByteString.copyFrom(javaMessage.getMsgBytes()))
                .setTime(timestamp)
                .setGeohash(javaMessage.getGeohash())
                .build();

        // Serialize to byte array
        byte[] serializedData = protobufMessage.toByteArray();

        // Deserialize back
        try {
            us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg deserializedMessage = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                    .parseFrom(serializedData);

            // Verify data integrity
            assertEquals(javaMessage.getGeohash(), deserializedMessage.getGeohash());
            assertArrayEquals(javaMessage.getMsgBytes(), deserializedMessage.getMsgBytes().toByteArray());
            assertEquals(timestamp.getSeconds(), deserializedMessage.getTime().getSeconds());
            assertEquals(timestamp.getNanos(), deserializedMessage.getTime().getNanos());

            System.out.println("Protobuf serialization test passed!");
            System.out.println("Serialized size: " + serializedData.length + " bytes");
            System.out.println("Geohash: " + deserializedMessage.getGeohash());

        } catch (Exception e) {
            fail("Failed to deserialize protobuf message: " + e.getMessage());
        }
    }

    @Test
    public void retainAndExpiresAtRoundTrip() throws Exception {
        Timestamp expiresAt = Timestamp.newBuilder().setSeconds(1798675200L).setNanos(500).build();
        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg message = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                .newBuilder()
                .setMsgBytes(ByteString.copyFrom(new byte[] { 0x00, 0x1f }))
                .setGeohash("dqcjq")
                .setRetain(true)
                .setExpiresAt(expiresAt)
                .build();

        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg parsed = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                .parseFrom(message.toByteArray());

        assertTrue(parsed.getRetain());
        assertTrue(parsed.hasExpiresAt());
        assertEquals(expiresAt, parsed.getExpiresAt());
        assertEquals("dqcjq", parsed.getGeohash());
        // Field numbers are shared with jpo-mec-deposit's copy of the proto.
        assertEquals(4, us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg.RETAIN_FIELD_NUMBER);
        assertEquals(5, us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg.EXPIRESAT_FIELD_NUMBER);
    }

    @Test
    public void messagesWithoutTheNewFieldsDefaultToNotRetainedAndNoExpiry() throws Exception {
        // What an older producer sends: fields 1-3 only.
        byte[] old = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg.newBuilder()
                .setMsgBytes(ByteString.copyFrom(new byte[] { 0x01 }))
                .setGeohash("9q8yy")
                .build()
                .toByteArray();

        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg parsed = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                .parseFrom(old);

        assertFalse(parsed.getRetain());
        assertFalse(parsed.hasExpiresAt());
    }
}