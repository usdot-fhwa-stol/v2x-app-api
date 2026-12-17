package com.neaera.cvmec.kafkaproducer.config;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Message types kafka-producer sends with {@code retain = true}.
 * jpo-mec-deposit publishes those as MQTT retained messages. An unchanged
 * retained message is sent once, again after a failed send or a content
 * change, and once after this process restarts.
 */
@Configuration
@ConfigurationProperties(prefix = "kafka-producer.retain")
@Data
public class RetainProperties {

    /** Message type codes from {@code geofence_deployments.msg_type}, e.g. TIM. */
    private Set<String> messageTypes = new LinkedHashSet<>(Set.of("TIM"));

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
