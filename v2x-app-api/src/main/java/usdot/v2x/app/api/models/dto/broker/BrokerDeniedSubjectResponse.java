package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import usdot.v2x.app.api.models.broker.MqttBrokerDeniedSubject;

/**
 * Admin view of a denylist entry.
 */
@Schema(description = "A token subject that can't connect to the broker until expiresAt")
public record BrokerDeniedSubjectResponse(
        @Schema(description = "Entry ID, used to delete it") Long id,
        String subject,
        Instant expiresAt,
        String description,
        Instant createdAt,
        Instant updatedAt,
        String createdBy,
        String updatedBy) {

    public static BrokerDeniedSubjectResponse from(MqttBrokerDeniedSubject d) {
        return new BrokerDeniedSubjectResponse(d.getId(), d.getSubject(), d.getExpiresAt(), d.getDescription(),
                d.getCreatedAt(), d.getUpdatedAt(), d.getCreatedBy(), d.getUpdatedBy());
    }
}
