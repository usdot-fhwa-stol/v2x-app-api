package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import usdot.v2x.app.api.models.broker.MqttBrokerRole;

/**
 * Admin view of a broker role.
 */
@Schema(description = "A broker role and its ACL rules")
public record BrokerRoleResponse(
        String name,
        String description,
        List<BrokerAclRuleDto> rules,
        Instant createdAt,
        Instant updatedAt,
        String createdBy,
        String updatedBy) {

    public static BrokerRoleResponse from(MqttBrokerRole role) {
        return new BrokerRoleResponse(role.getName(), role.getDescription(),
                role.getRules().stream().map(BrokerAclRuleDto::from).toList(),
                role.getCreatedAt(), role.getUpdatedAt(), role.getCreatedBy(), role.getUpdatedBy());
    }
}
