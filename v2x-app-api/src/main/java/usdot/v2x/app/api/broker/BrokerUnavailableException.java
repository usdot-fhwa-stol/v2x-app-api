package usdot.v2x.app.api.broker;

import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

/**
 * Thrown when the broker's admin API can't be used: not configured (503),
 * unreachable (503), too slow (504) or answering with an error (502).
 */
public class BrokerUnavailableException extends ResponseStatusException {

    public BrokerUnavailableException(HttpStatusCode status, String reason) {
        super(status, reason);
    }

    public BrokerUnavailableException(HttpStatusCode status, String reason, Throwable cause) {
        super(status, reason, cause);
    }
}
