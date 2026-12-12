package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import usdot.v2x.app.api.models.broker.MqttBrokerRetainedPolicy;

/**
 * Admin view of a retained message policy.
 */
@Schema(description = "A retained message expiry policy")
public record BrokerRetainedPolicyResponse(
        @Schema(description = "Policy ID, used to delete it") Long id,
        String topicFilter,
        Long ttlSeconds,
        String description,
        Instant createdAt,
        Instant updatedAt,
        String createdBy,
        String updatedBy) {

    public static BrokerRetainedPolicyResponse from(MqttBrokerRetainedPolicy p) {
        return new BrokerRetainedPolicyResponse(p.getId(), p.getTopicFilter(), p.getTtlSeconds(), p.getDescription(),
                p.getCreatedAt(), p.getUpdatedAt(), p.getCreatedBy(), p.getUpdatedBy());
    }
}
