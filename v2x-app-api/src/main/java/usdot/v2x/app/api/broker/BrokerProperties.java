package usdot.v2x.app.api.broker;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;
import lombok.ToString;

/**
 * Settings for managing the built-in MQTT broker ({@code mqtt-broker.*}).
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

    /** Calls to the broker's admin API taking longer than this fail with 504. */
    private Duration timeout = Duration.ofSeconds(10);

    /** Shortest password accepted for a broker user. */
    private int minPasswordLength = 12;

    /** bcrypt cost factor for broker user passwords. */
    private int bcryptStrength = 10;
}
