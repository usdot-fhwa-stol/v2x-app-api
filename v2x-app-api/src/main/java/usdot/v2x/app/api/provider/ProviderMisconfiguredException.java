package usdot.v2x.app.api.provider;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Thrown when a provider's stored configuration can't be served to the app,
 * for example because an ACL rule uses a topic variable whose environment
 * default was removed. This is a server problem, so it maps to HTTP 503.
 */
public class ProviderMisconfiguredException extends ResponseStatusException {

    public ProviderMisconfiguredException(String reason, Throwable cause) {
        super(HttpStatus.SERVICE_UNAVAILABLE, reason, cause);
    }
}
