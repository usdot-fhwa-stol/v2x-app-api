package usdot.v2x.app.api.config;

import java.util.List;
import java.util.stream.Stream;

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

    private static final List<PathPattern> SENSITIVE = Stream
            .of("/prd/v3/admin/providers/{key}/credentials/**", "/prd/v3/broker/token/**")
            .map(PathPatternParser.defaultInstance::parse).toList();

    private SensitiveRequestPaths() {
    }

    /**
     * @param requestUri the request URI, without query string
     * @return true when the request body may contain secrets
     */
    public static boolean isSensitive(String requestUri) {
        if (requestUri == null) {
            return false;
        }
        PathContainer path = PathContainer.parsePath(requestUri);
        return SENSITIVE.stream().anyMatch(pattern -> pattern.matches(path));
    }
}
