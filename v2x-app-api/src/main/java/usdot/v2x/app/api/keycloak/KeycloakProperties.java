package usdot.v2x.app.api.keycloak;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration properties for Keycloak integration.
 */
@Configuration
@ConfigurationProperties(prefix = "keycloak")
@Data
public class KeycloakProperties {
    private String realm;
    private String clientId;
    private String clientSecret;
    /**
     * Secret of the {@code v2x-mb} client ({@code KEYCLOAK_BROKER_CLIENT_SECRET}).
     * Blank turns broker tokens off.
     */
    @ToString.Exclude
    private String brokerClientSecret;
    private String endpoint;
}
