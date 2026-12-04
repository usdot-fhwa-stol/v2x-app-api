package usdot.v2x.app.api.provider;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Thrown when an admin change is valid on its own but would leave another part
 * of a provider's configuration invalid, for example a topic variable change
 * that would push an ACL rule past its subscribe limit. Mapped to HTTP 409.
 */
public class ProviderConfigurationConflictException extends ResponseStatusException {

    public ProviderConfigurationConflictException(String reason) {
        super(HttpStatus.CONFLICT, reason);
    }
}
