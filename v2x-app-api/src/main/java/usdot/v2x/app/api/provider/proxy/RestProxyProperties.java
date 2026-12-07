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

    /**
     * Upstream calls taking longer than this return 504
     * ({@code PROVIDER_REST_PROXY_TIMEOUT}). It's a ceiling, not a delay:
     * normal calls return as soon as the upstream answers. 30 seconds matches
     * the shared WebClient read timeout ({@code WEB_CLIENT_READ_TIMEOUT}) used
     * for Thingspace, since AV's response times aren't known yet.
     */
    private Duration timeout = Duration.ofSeconds(30);

    /** Largest upstream response body the proxy buffers, in bytes. */
    private int maxResponseBytes = 10 * 1024 * 1024;

    /**
     * OAuth2 tokens are refreshed this long before they expire, so a cached
     * token never expires while a proxied call is in flight. Keep it at least
     * as long as {@link #timeout}.
     * <p>
     * The token is the proxy's own upstream token, cached on the server and
     * shared by callers; the app never sees it. A call that times out doesn't
     * invalidate it: the next call reuses the cached token until it is due
     * for refresh.
     */
    private Duration tokenRefreshMargin = Duration.ofSeconds(30);
}
