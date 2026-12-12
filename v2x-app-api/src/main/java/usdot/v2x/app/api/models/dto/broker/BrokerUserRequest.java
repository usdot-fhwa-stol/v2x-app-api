package usdot.v2x.app.api.models.dto.broker;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.ToString;

/**
 * Admin request to create or replace a broker user.
 */
@Data
@Schema(description = "Create or replace a broker user. Omitted fields take their defaults, except password: "
        + "omitting it keeps the current password (or none, for a new user).")
public class BrokerUserRequest {

    @Schema(description = "Username: letters, digits, '_', '.', '@', ':' or '-' (at most 128)", example = "obu-1234", requiredMode = Schema.RequiredMode.REQUIRED)
    private String username;

    @ToString.Exclude
    @Schema(description = "New password; stored as a bcrypt hash. Omit to keep the current one. A user without a password logs in with a client certificate only.")
    private String password;

    @Schema(description = "Whether the user can log in. Disabling a user disconnects its clients.", defaultValue = "true")
    private Boolean enabled;

    @Schema(description = "What the user is for")
    private String description;

    @Schema(description = "Names of the roles whose ACL rules apply to the user", example = "[\"vehicle\"]")
    private List<String> roles;
}
