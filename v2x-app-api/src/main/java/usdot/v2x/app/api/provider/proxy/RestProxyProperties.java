package usdot.v2x.app.api.provider.proxy;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * Settings for the provider REST proxy ({@code provider.rest-proxy.*}).
 */
@Data
@Component
@ConfigurationProperties(prefix = "provider.rest-proxy")
public class RestProxyProperties {

    /** Upstream calls taking longer than this return 504. */
    private Duration timeout = Duration.ofSeconds(30);

    /** Largest upstream response body the proxy buffers, in bytes. */
    private int maxResponseBytes = 10 * 1024 * 1024;

    /** OAuth2 tokens are refreshed this long before they expire. */
    private Duration tokenRefreshMargin = Duration.ofSeconds(30);
}
