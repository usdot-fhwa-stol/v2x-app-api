package usdot.v2x.app.api.config;

import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Request paths whose bodies may contain secrets and must never be cached for,
 * or written to, the error log. Paths are matched the way Spring MVC routes
 * them, so percent-encoding or matrix parameters don't hide a sensitive path.
 */
public final class SensitiveRequestPaths {

    /** Replaces the request body of a sensitive request in the error log. */
    public static final String REDACTED = "[redacted]";

    private static final PathPattern PROVIDER_CREDENTIALS = PathPatternParser.defaultInstance
            .parse("/prd/v3/admin/providers/{key}/credentials/**");

    private SensitiveRequestPaths() {
    }

    /**
     * @param requestUri the request URI, without query string
     * @return true when the request body may contain secrets
     */
    public static boolean isSensitive(String requestUri) {
        return requestUri != null && PROVIDER_CREDENTIALS.matches(PathContainer.parsePath(requestUri));
    }
}
