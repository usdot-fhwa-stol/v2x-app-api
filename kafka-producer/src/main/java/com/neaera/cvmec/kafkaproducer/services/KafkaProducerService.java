package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.config.KafkaTopics;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@Service
@Slf4j
public class KafkaProducerService {

    private final KafkaTemplate<String, byte[]> protobufKafkaTemplate;

    private KafkaTopics kafkaTopics;

    private final Clock clock;

    /**
     * @param protobufKafkaTemplate the Kafka template
     * @param kafkaTopics           the topic names
     * @param clock                 the clock for message timestamps
     */
    public KafkaProducerService(KafkaTemplate<String, byte[]> protobufKafkaTemplate, KafkaTopics kafkaTopics,
            Clock clock) {
        this.protobufKafkaTemplate = protobufKafkaTemplate;
        this.kafkaTopics = kafkaTopics;
        this.clock = clock;
    }

    /**
     * Send GeoHashRoutedMsg as protobuf to Kafka. Retained messages are keyed
     * by geohash, so they stay in order with the clear for the same geohash.
     *
     * @param message the message to send
     * @return completes when Kafka acknowledges the message, or exceptionally
     *         if it can't be serialized or sent
     */
    public CompletableFuture<?> sendGeoHashRoutedMsgAsProtobuf(GeoHashRoutedMsg message) {
        try {
            byte[] serializedMessage = toProtobuf(message).toByteArray();
            String key = message.isRetain() ? message.getGeohash() : UUID.randomUUID().toString();
            return protobufKafkaTemplate.send(kafkaTopics.getGeoHashRoutedMsg(), key, serializedMessage)
                    .whenComplete((result, error) -> {
                        if (error != null) {
                            log.error("Failed to send protobuf message for geohash {}", message.getGeohash(), error);
                        }
                    });
        } catch (Exception e) {
            log.error("Failed to serialize and send protobuf message: {}", message, e);
            return CompletableFuture.failedFuture(e);
        }
    }

    /**
     * Sends the clear for a removed retained message: its own payload and
     * geohash, with {@code retain = true} and {@code expiresAt} at the epoch
     * (already passed), so jpo-mec-deposit clears that message's retained
     * copy on the broker without publishing it.
     *
     * @param removed the retained message that was removed
     * @return completes when Kafka acknowledges the clear, or exceptionally
     */
    public CompletableFuture<?> sendRetainedClear(GeoHashRoutedMsg removed) {
        log.info("Sending retained-message clear for geohash {}", removed.getGeohash());
        return sendGeoHashRoutedMsgAsProtobuf(GeoHashRoutedMsg.retainedClear(removed));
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
                .setRetain(message.isRetain())
                .setMapDeploymentId(message.getMapDeploymentId());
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
