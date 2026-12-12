package usdot.v2x.app.api.broker;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Thrown when a broker configuration change conflicts with existing
 * configuration, for example deleting a role users still have or pinning a
 * certificate that is already pinned. Mapped to HTTP 409.
 */
public class BrokerConflictException extends ResponseStatusException {

    public BrokerConflictException(String reason) {
        super(HttpStatus.CONFLICT, reason);
    }
}
