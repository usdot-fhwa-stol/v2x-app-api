package usdot.v2x.app.api.models.dto.provider;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.ToString;

/**
 * Admin view of one role's credential set. Secrets are masked unless the admin
 * explicitly asked to reveal them.
 */
@Data
@Schema(description = "Provider credential set (admin view). Secrets are masked unless revealed.")
public class CredentialAdminResponse {

    /** Shown in place of a secret that is set but not revealed. */
    public static final String MASK = "********";

    @Schema(example = "DEPOSITOR")
    private String role;
    private String mqttUsername;
    @ToString.Exclude
    @Schema(description = "'********' when set, plaintext only when revealed")
    private String mqttPassword;
    private String restUsername;
    private String restClientId;
    @ToString.Exclude
    @Schema(description = "'********' when set, plaintext only when revealed")
    private String restSecret;
    private String restApiKeyHeader;
    private String restTokenUrl;
    private String restScope;
    @Schema(description = "Encryption key version the secrets were written with")
    private Integer keyVersion;
    @Schema(description = "True when the secrets were written with an older key and must be re-entered")
    private boolean staleKey;
    @Schema(description = "True when secrets are shown in plaintext")
    private boolean revealed;
    private Instant updatedAt;
    private String updatedBy;
}
