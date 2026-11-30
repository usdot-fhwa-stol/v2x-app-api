package usdot.v2x.app.api.models.dto.provider;

import java.util.Arrays;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;
import usdot.v2x.app.api.models.provider.ProviderRole;

/**
 * Admin view of a REST proxy endpoint.
 */
@Data
@Schema(description = "REST proxy allowlist entry (admin view)")
public class RestEndpointResponse {

    private String name;
    private String path;
    private List<String> allowedMethods;
    @Schema(description = "Roles that may call the endpoint; empty means every role")
    private List<String> roles;

    public static RestEndpointResponse from(MqttProviderRestEndpoint endpoint) {
        RestEndpointResponse response = new RestEndpointResponse();
        response.setName(endpoint.getName());
        response.setPath(endpoint.getPath());
        response.setAllowedMethods(Arrays.asList(endpoint.getAllowedMethods().split(",")));
        response.setRoles(ProviderRole.names(ProviderRole.parseCsv(endpoint.getRoles())));
        return response;
    }
}
