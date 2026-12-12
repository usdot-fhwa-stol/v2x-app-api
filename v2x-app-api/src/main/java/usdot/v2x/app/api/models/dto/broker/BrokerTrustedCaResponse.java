package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import usdot.v2x.app.api.models.broker.MqttBrokerTrustedCa;

/**
 * Admin view of a trusted client CA.
 */
@Schema(description = "A CA trusted to issue broker client certificates")
public record BrokerTrustedCaResponse(
        String name,
        @Schema(description = "Lower-case hex SHA-256 of the DER certificate") String fingerprintSha256,
        String subject,
        Instant notAfter,
        boolean enabled,
        String description,
        Instant createdAt,
        Instant updatedAt,
        String createdBy,
        String updatedBy) {

    public static BrokerTrustedCaResponse from(MqttBrokerTrustedCa ca) {
        return new BrokerTrustedCaResponse(ca.getName(), ca.getFingerprintSha256(), ca.getSubject(),
                ca.getNotAfter(), ca.isEnabled(), ca.getDescription(), ca.getCreatedAt(), ca.getUpdatedAt(),
                ca.getCreatedBy(), ca.getUpdatedBy());
    }
}
