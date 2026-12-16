package com.neaera.cvmec.kafkaproducer.config;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Message types kafka-producer sends with {@code retain = true}, and how
 * often it sends an unchanged one again. jpo-mec-deposit publishes a retained
 * type as an MQTT retained message.
 */
@Configuration
@ConfigurationProperties(prefix = "kafka-producer.retain")
@Data
public class RetainProperties {

    /** Message type codes from {@code geofence_deployments.msg_type}, e.g. TIM. */
    private Set<String> messageTypes = new LinkedHashSet<>(Set.of("TIM"));

    /**
     * How often an unchanged retained message is sent to Kafka again. A new
     * or changed one is sent at once. Types that are not retained are sent
     * every second.
     * <p>
     * This is not a Kafka consumer offset. MQTT retain is stored by the
     * broker after jpo-mec-deposit publishes. The Kafka log also holds clears
     * and older payloads, so the earliest offset replays those too. The
     * refresh sends only messages still in the cache. Providers that do not
     * retain still receive that periodic copy.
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
