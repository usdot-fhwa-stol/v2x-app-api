package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import usdot.v2x.app.api.models.broker.MqttBrokerRole;
import usdot.v2x.app.api.models.broker.MqttBrokerUser;

/**
 * Admin view of a broker user. The password hash is never returned.
 */
@Schema(description = "A broker user")
public record BrokerUserResponse(
        String username,
        boolean enabled,
        String description,
        List<String> roles,
        @Schema(description = "Whether the user can log in with a password") boolean hasPassword,
        @Schema(description = "Number of client certificates pinned to the user") long certificateCount,
        Instant createdAt,
        Instant updatedAt,
        String createdBy,
        String updatedBy) {

    public static BrokerUserResponse from(MqttBrokerUser user, long certificateCount) {
        return new BrokerUserResponse(user.getUsername(), user.isEnabled(), user.getDescription(),
                user.getRoles().stream().map(MqttBrokerRole::getName).sorted().toList(),
                user.getPasswordHash() != null, certificateCount,
                user.getCreatedAt(), user.getUpdatedAt(), user.getCreatedBy(), user.getUpdatedBy());
    }
}
