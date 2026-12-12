package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import usdot.v2x.app.api.models.broker.MqttBrokerClientCertificate;

/**
 * Admin view of a pinned client certificate.
 */
@Schema(description = "A client certificate pinned to a broker user")
public record BrokerCertificateResponse(
        @Schema(description = "Lower-case hex SHA-256 of the DER certificate") String fingerprintSha256,
        String subject,
        String issuer,
        @Schema(description = "Serial number in hex") String serialNumber,
        Instant notBefore,
        Instant notAfter,
        String description,
        Instant createdAt,
        String createdBy) {

    public static BrokerCertificateResponse from(MqttBrokerClientCertificate c) {
        return new BrokerCertificateResponse(c.getFingerprintSha256(), c.getSubject(), c.getIssuer(),
                c.getSerialNumber(), c.getNotBefore(), c.getNotAfter(), c.getDescription(), c.getCreatedAt(),
                c.getCreatedBy());
    }
}
