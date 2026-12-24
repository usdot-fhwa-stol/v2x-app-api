package usdot.v2x.app.api.models.dto.broker;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Credentials for one V2X-MB connection.
 */
@Schema(description = "Credentials for connecting to V2X-MB")
public record BrokerTokenResponse(
        @Schema(description = "MQTT username", example = "jdoe") String username,
        @Schema(description = "MQTT password: a Keycloak token that only V2X-MB accepts") String token,
        @Schema(description = "Seconds until the token expires and the broker disconnects the client", example = "3600") long expiresIn) {

    /** Leaves out the token: Spring logs response bodies at DEBUG level. */
    @Override
    public String toString() {
        return "BrokerTokenResponse[username=" + username + ", expiresIn=" + expiresIn + "]";
    }
}
