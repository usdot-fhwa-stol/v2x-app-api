package usdot.v2x.app.api.provider.mobile;

import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.broker.BrokerTokenService;
import usdot.v2x.app.api.models.dto.provider.MobileMessageTopicsResponse;
import usdot.v2x.app.api.models.dto.provider.MobileProviderResponse;
import usdot.v2x.app.api.models.provider.ProviderRole;

/**
 * Mobile endpoints that list MQTT providers and serve their ACL rules and
 * message topics.
 */
@RestController
@RequestMapping(path = "/prd/v3/providers", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
@Tag(name = "Providers", description = "MQTT providers for the mobile app")
public class MobileProviderRestController {

    private final MobileProviderService mobileProviderService;

    @PreAuthorize("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')")
    @GetMapping
    @Operation(summary = "List providers", description = "Enabled providers in key order: connection settings, payload format, the REST proxy endpoints the caller may use, and where to fetch ACL rules, message topics and MQTT credentials or tokens. Contains no secrets or upstream URLs.", security = @SecurityRequirement(name = "BearerAuth"))
    public List<MobileProviderResponse> listAvailableProviders() {
        return mobileProviderService.listProviders(callerRoles(),
                BrokerTokenService.hasBrokerRole(SecurityContextHolder.getContext().getAuthentication()));
    }

    @PreAuthorize("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')")
    @GetMapping("/{key}/acl-rules")
    @Operation(summary = "Get a provider's ACL rules", description = "For ETX, the same result as GET /prd/v2/acl-rules. For other providers, the rules that apply to the caller's role in the ETX format plus geohash settings, with {name} variables resolved; the app expands '@'.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "ACL rules"),
            @ApiResponse(responseCode = "404", description = "Provider not found or disabled"),
            @ApiResponse(responseCode = "503", description = "A stored rule can't be resolved; an administrator must fix it") })
    public Mono<Object> getAclRules(@Parameter(example = "av") @PathVariable("key") String key) {
        return mobileProviderService.aclRules(key, callerRoles());
    }

    @PreAuthorize("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')")
    @GetMapping("/{key}/message-topics")
    @Operation(summary = "Get a provider's message topics", description = "For each J2735 message type the caller may publish or subscribe to: the topic with {name} variables resolved, the payload format, and the payload encoding (BINARY bytes or a HEX string). The app replaces '@' with the geohash path and, for subscriptions, expands '|' alternatives. For providers other than ETX, only topics allowed by the caller's ACL rules are listed.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Message topics"),
            @ApiResponse(responseCode = "404", description = "Provider not found or disabled"),
            @ApiResponse(responseCode = "503", description = "A stored rule or message topic can't be resolved; an administrator must fix it") })
    public MobileMessageTopicsResponse getMessageTopics(@Parameter(example = "av") @PathVariable("key") String key) {
        return mobileProviderService.messageTopics(key, callerRoles());
    }

    private static java.util.Set<ProviderRole> callerRoles() {
        return ProviderRole.of(SecurityContextHolder.getContext().getAuthentication());
    }
}
