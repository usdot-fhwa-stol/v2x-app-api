package usdot.v2x.app.api.provider.proxy;

import java.util.Collections;
import java.util.Set;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.models.provider.ProviderRole;

/**
 * REST proxy from the app to a provider's REST API:
 * {@code /prd/v3/providers/{key}/rest/{endpoint}/...}.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Providers", description = "MQTT providers for the mobile app")
public class RestProxyController {

    /** Path segments before the remainder: prd, v3, providers, {key}, rest, {endpoint}. */
    private static final int PREFIX_SEGMENTS = 6;

    private final RestProxyService proxyService;

    @PreAuthorize("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')")
    @RequestMapping(path = "/prd/v3/providers/{key}/rest/{endpoint}/**", method = { RequestMethod.GET,
            RequestMethod.HEAD, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE })
    @Operation(summary = "Call a provider REST endpoint", description = "Forwards the request to the provider's configured REST endpoint with the server-held credentials for the caller's role. Only endpoints listed for the provider in GET /prd/v3/providers can be called, with their listed methods. Any path after the endpoint name and the query string are appended to the upstream path.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Upstream response (other upstream statuses pass through)"),
            @ApiResponse(responseCode = "400", description = "Invalid path"),
            @ApiResponse(responseCode = "403", description = "Endpoint not available to the caller's role"),
            @ApiResponse(responseCode = "404", description = "Provider or endpoint not found"),
            @ApiResponse(responseCode = "405", description = "Method not allowed for the endpoint"),
            @ApiResponse(responseCode = "502", description = "Upstream unreachable, or it rejected the server's credentials"),
            @ApiResponse(responseCode = "503", description = "The credential encryption key is missing or doesn't match"),
            @ApiResponse(responseCode = "504", description = "Upstream timed out") })
    public Mono<ResponseEntity<byte[]>> proxy(@Parameter(example = "av") @PathVariable("key") String key,
            @Parameter(example = "tim") @PathVariable("endpoint") String endpoint, HttpServletRequest request,
            @RequestBody(required = false) byte[] body) {
        HttpHeaders headers = new HttpHeaders();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, Collections.list(request.getHeaders(name)));
        }
        Set<ProviderRole> roles = ProviderRole.of(SecurityContextHolder.getContext().getAuthentication());
        return proxyService.forward(key, endpoint, HttpMethod.valueOf(request.getMethod()), remainder(request),
                request.getQueryString(), headers, body, roles);
    }

    /**
     * @return the raw path after {@code /rest/{endpoint}}, or empty
     */
    static String remainder(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        int index = 0;
        for (int i = 0; i < PREFIX_SEGMENTS; i++) {
            index = path.indexOf('/', index + 1);
            if (index < 0) {
                return "";
            }
        }
        return path.substring(index);
    }
}
