package usdot.v2x.app.api.broker;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * Settings for managing V2X-MB ({@code mqtt-broker.*}).
 */
@Data
@Component
@ConfigurationProperties(prefix = "mqtt-broker")
public class BrokerProperties {

    /** Shortest password accepted for a broker user. */
    private int minPasswordLength = 12;

    /** bcrypt cost factor for broker user passwords. */
    private int bcryptStrength = 10;
}
