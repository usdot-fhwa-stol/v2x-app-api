package usdot.v2x.app.api.models.dto.provider;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Admin request to create or replace a REST proxy endpoint.
 */
@Data
@Schema(description = "Create or replace a REST proxy allowlist entry")
public class RestEndpointRequest {

    @Schema(description = "Endpoint name used in /prd/v3/providers/{key}/rest/{name}: lower-case letters, digits and '-'", example = "tim", requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;

    @Schema(description = "Upstream path relative to the provider's REST base URL", example = "/tims", requiredMode = Schema.RequiredMode.REQUIRED)
    private String path;

    @Schema(description = "HTTP methods the proxy forwards", example = "[\"GET\"]", defaultValue = "[\"GET\"]")
    private List<String> allowedMethods;

    @Schema(description = "Roles that may call the endpoint (USER, DEPOSITOR, ADMIN); omit or leave empty for every role")
    private List<String> roles;
}
