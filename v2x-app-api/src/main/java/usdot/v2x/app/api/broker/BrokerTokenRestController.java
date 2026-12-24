package usdot.v2x.app.api.broker;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.models.dto.broker.BrokerTokenResponse;

/**
 * Issues tokens for connecting to V2X-MB.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Providers", description = "MQTT providers for the mobile app")
public class BrokerTokenRestController {

    private final BrokerTokenService tokenService;

    @PreAuthorize("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')")
    @PostMapping(path = BrokerTokenService.TOKEN_PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Get a V2X-MB token", description = "Exchanges the caller's API token for a short-lived token that only V2X-MB, the MQTT broker, accepts. Send the returned username and token as the MQTT username and password, and get a new token before it expires. The request has no body. Sent with Cache-Control: no-store.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Broker token"),
            @ApiResponse(responseCode = "401", description = "The API token is invalid, expired or no longer accepted by Keycloak; sign in again", content = @Content),
            @ApiResponse(responseCode = "403", description = "No API token was sent, or it has no v2x-mb role. After a role is assigned, sign in again", content = @Content),
            @ApiResponse(responseCode = "502", description = "Keycloak refused the API's request or sent an unusable response", content = @Content),
            @ApiResponse(responseCode = "503", description = "Keycloak can't be reached, or broker tokens aren't configured", content = @Content) })
    public Mono<ResponseEntity<BrokerTokenResponse>> createToken() {
        return tokenService.exchange(SecurityContextHolder.getContext().getAuthentication())
                .map(token -> ResponseEntity.ok()
                        .cacheControl(CacheControl.noStore())
                        .header("Pragma", "no-cache")
                        .body(token));
    }
}
