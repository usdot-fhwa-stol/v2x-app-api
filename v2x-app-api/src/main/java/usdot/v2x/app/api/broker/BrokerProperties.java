package usdot.v2x.app.api.broker;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;
import lombok.ToString;

/**
 * Settings for V2X-MB's runtime endpoints ({@code mqtt-broker.*}).
 */
@Data
@Component
@ConfigurationProperties(prefix = "mqtt-broker")
public class BrokerProperties {

    /** Base URL of the broker's internal admin API ({@code MQTT_BROKER_ADMIN_URL}). */
    private String adminUrl = "http://mqtt-broker:8081";

    /**
     * Bearer token for the broker's admin API ({@code MQTT_BROKER_ADMIN_TOKEN});
     * must match the broker's own setting. Empty turns the runtime endpoints off
     * (they return 503); configuration endpoints still work.
     */
    @ToString.Exclude
    private String adminToken = "";

    /**
     * Limit for connecting to the broker's admin API (503 when exceeded) and for its
     * response (504) ({@code MQTT_BROKER_ADMIN_TIMEOUT}). The response to a
     * configuration reload gets 30 seconds more.
     */
    private Duration timeout = Duration.ofSeconds(10);
}
