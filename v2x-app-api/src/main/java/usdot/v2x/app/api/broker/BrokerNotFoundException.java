package usdot.v2x.app.api.broker;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Thrown when a broker role, user, certificate, CA, policy, client or retained
 * message does not exist. Mapped to HTTP 404.
 */
public class BrokerNotFoundException extends ResponseStatusException {

    public BrokerNotFoundException(String reason) {
        super(HttpStatus.NOT_FOUND, reason);
    }
}
