package com.neaera.cvmec.kafkaproducer.config;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Which deployment message types are sent with {@code retain = true}, so
 * jpo-mec-deposit publishes them as MQTT retained messages (one per topic; a
 * TIM topic that ends in a {@code packetId} level gets one per TIM), and how
 * often an unchanged one is sent again.
 */
@Configuration
@ConfigurationProperties(prefix = "kafka-producer.retain")
@Data
public class RetainProperties {

    /** Message type codes from {@code geofence_deployments.msg_type}, e.g. TIM. */
    private Set<String> messageTypes = new LinkedHashSet<>(Set.of("TIM"));

    /**
     * How often an unchanged retained message is sent again. Retained
     * messages are otherwise sent only when they are new or change; other
     * message types are sent every second.
     */
    private Duration refreshInterval = Duration.ofMinutes(5);

    /**
     * @param msgType a deployment's message type, or {@code null}
     * @return whether messages of that type are retained (case-insensitive)
     */
    public boolean isRetained(String msgType) {
        if (msgType == null) {
            return false;
        }
        String code = msgType.trim().toUpperCase(Locale.ROOT);
        return messageTypes.stream().anyMatch(type -> type.trim().toUpperCase(Locale.ROOT).equals(code));
    }
}
