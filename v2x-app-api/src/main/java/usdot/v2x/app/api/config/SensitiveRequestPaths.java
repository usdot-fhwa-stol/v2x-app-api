package usdot.v2x.app.api.config;

import java.util.regex.Pattern;

/**
 * Request paths whose bodies may contain secrets and must never be cached for,
 * or written to, the error log.
 */
public final class SensitiveRequestPaths {

    /** Replaces the request body of a sensitive request in the error log. */
    public static final String REDACTED = "[redacted]";

    private static final Pattern PROVIDER_CREDENTIALS = Pattern
            .compile("^/prd/v3/admin/providers/[^/]+/credentials(/.*)?$");

    /** MQTT broker users: request bodies carry passwords. */
    private static final Pattern BROKER_USERS = Pattern.compile("^/prd/v3/admin/broker/users(/.*)?$");

    private SensitiveRequestPaths() {
    }

    /**
     * @param requestUri the request URI, without query string
     * @return true when the request body may contain secrets
     */
    public static boolean isSensitive(String requestUri) {
        return requestUri != null && (PROVIDER_CREDENTIALS.matcher(requestUri).matches()
                || BROKER_USERS.matcher(requestUri).matches());
    }
}
