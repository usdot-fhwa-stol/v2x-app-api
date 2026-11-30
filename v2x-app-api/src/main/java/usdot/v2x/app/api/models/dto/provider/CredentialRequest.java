package usdot.v2x.app.api.models.dto.provider;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.ToString;

/**
 * Admin request to set (or rotate) one role's credential set. Replaces the
 * whole set: omitted fields are cleared.
 */
@Data
@Schema(description = "Set or rotate a provider credential set for one role. Replaces the whole set.")
public class CredentialRequest {

    @Schema(description = "MQTT username returned to the app")
    private String mqttUsername;

    @ToString.Exclude
    @Schema(description = "MQTT password returned to the app; stored encrypted")
    private String mqttPassword;

    @Schema(description = "REST username for Basic auth (proxy only)")
    private String restUsername;

    @Schema(description = "OAuth2 client ID (proxy only)")
    private String restClientId;

    @ToString.Exclude
    @Schema(description = "REST password, API key, bearer token or OAuth2 client secret (proxy only); stored encrypted")
    private String restSecret;

    @Schema(description = "Header that carries the API key for API_KEY auth", example = "X-API-Key")
    private String restApiKeyHeader;

    @Schema(description = "OAuth2 token URL for OAUTH2_CLIENT_CREDENTIALS auth")
    private String restTokenUrl;

    @Schema(description = "OAuth2 scope for OAUTH2_CLIENT_CREDENTIALS auth")
    private String restScope;
}
