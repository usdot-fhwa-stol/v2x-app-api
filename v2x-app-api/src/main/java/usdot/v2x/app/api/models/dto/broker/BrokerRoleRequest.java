package usdot.v2x.app.api.models.dto.broker;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Admin request to create or replace a broker role and its rules.
 */
@Data
@Schema(description = "Create or replace a broker role. The rules replace the role's current rules.")
public class BrokerRoleRequest {

    @Schema(description = "Role name, the same as the Keycloak client role: letters, digits, '_', '.' or '-'", example = "vehicle", requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;

    @Schema(description = "What the role is for")
    private String description;

    @Schema(description = "The role's ACL rules; omit or leave empty for a role that grants nothing")
    private List<BrokerAclRuleDto> rules;
}
