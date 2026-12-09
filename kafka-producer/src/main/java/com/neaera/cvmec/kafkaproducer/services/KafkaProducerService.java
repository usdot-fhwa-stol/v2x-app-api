package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.config.KafkaTopics;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
@Slf4j
public class KafkaProducerService {

    private final KafkaTemplate<String, byte[]> protobufKafkaTemplate;

    private KafkaTopics kafkaTopics;

    private final Clock clock;

    @Autowired
    public KafkaProducerService(KafkaTemplate<String, byte[]> protobufKafkaTemplate,
            KafkaTopics kafkaTopics) {
        this(protobufKafkaTemplate, kafkaTopics, Clock.systemUTC());
    }

    /**
     * @param protobufKafkaTemplate the Kafka template
     * @param kafkaTopics           the topic names
     * @param clock                 the clock for timestamps and message expiry
     */
    KafkaProducerService(KafkaTemplate<String, byte[]> protobufKafkaTemplate, KafkaTopics kafkaTopics,
            Clock clock) {
        this.protobufKafkaTemplate = protobufKafkaTemplate;
        this.kafkaTopics = kafkaTopics;
        this.clock = clock;
    }

    /**
     * Send GeoHashRoutedMsg as protobuf to Kafka. Retained messages are keyed
     * by geohash, so they stay in order with the clear for the same geohash.
     */
    public void sendGeoHashRoutedMsgAsProtobuf(GeoHashRoutedMsg message) {
        try {
            byte[] serializedMessage = toProtobuf(message).toByteArray();
            String key = message.isRetain() ? message.getGeohash() : UUID.randomUUID().toString();
            protobufKafkaTemplate.send(kafkaTopics.getGeoHashRoutedMsg(), key, serializedMessage);
        } catch (Exception e) {
            log.error("Failed to serialize and send protobuf message: {}", message, e);
        }
    }

    /**
     * Sends a retained message with an empty payload for a geohash, so
     * jpo-mec-deposit clears the retained copy on the broker.
     *
     * @param geohash the geohash whose retained message was removed
     */
    public void sendRetainedClear(String geohash) {
        sendGeoHashRoutedMsgAsProtobuf(GeoHashRoutedMsg.retainedClear(geohash));
        log.info("Sent retained-message clear for geohash {}", geohash);
    }

    /**
     * Builds the protobuf message, stamped with the current time.
     *
     * @param message the cached message
     * @return the protobuf message
     */
    us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg toProtobuf(GeoHashRoutedMsg message) {
        // Use current timestamp for accurate publishing time
        us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg.Builder builder = us.dot.its.jpo.ode.mec.deposit.models.etx.mqtt.GeoHashRoutedMsg
                .newBuilder()
                .setMsgBytes(ByteString.copyFrom(message.getMsgBytes()))
                .setTime(toTimestamp(clock.instant()))
                .setGeohash(message.getGeohash())
                .setRetain(message.isRetain());
        // Unset when the deployment has no end time.
        if (message.getExpiresAt() != null) {
            builder.setExpiresAt(toTimestamp(message.getExpiresAt()));
        }
        return builder.build();
    }

    /**
     * @param instant a point in time
     * @return the same point as a protobuf timestamp
     */
    static Timestamp toTimestamp(Instant instant) {
        return Timestamp.newBuilder()
                .setSeconds(instant.getEpochSecond())
                .setNanos(instant.getNano())
                .build();
    }
}
