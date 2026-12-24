package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Admin request to deny a token subject, or to replace its denylist entry.
 */
@Data
@Schema(description = "Deny a token subject, or replace its entry. The broker rejects the subject's logins and disconnects "
        + "its sessions until expiresAt.")
public class BrokerDeniedSubjectRequest {

    @Schema(description = "The token's sub claim, which is the Keycloak user ID", example = "3f0c9a52-6d1e-4b8f-9a51-0c4c1a2b7d11", requiredMode = Schema.RequiredMode.REQUIRED)
    private String subject;

    @Schema(description = "When the entry ends; must be in the future, and later than the expiry of the subject's tokens", example = "2030-01-01T00:00:00Z", requiredMode = Schema.RequiredMode.REQUIRED)
    private Instant expiresAt;

    @Schema(description = "Why the subject is denied")
    private String description;
}
