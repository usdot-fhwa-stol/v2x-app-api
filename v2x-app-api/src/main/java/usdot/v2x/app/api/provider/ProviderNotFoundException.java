package usdot.v2x.app.api.provider;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Thrown when a provider, or one of its rules, variables, endpoints or
 * credential sets, does not exist. Mapped to HTTP 404.
 */
public class ProviderNotFoundException extends ResponseStatusException {

    public ProviderNotFoundException(String reason) {
        super(HttpStatus.NOT_FOUND, reason);
    }
}
