package usdot.v2x.app.api.provider.credentials;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
import usdot.v2x.app.api.models.dto.provider.MobileCredentialsResponse;
import usdot.v2x.app.api.models.provider.ProviderRole;

/**
 * Mobile endpoint that returns the MQTT credentials for the caller's role.
 */
@RestController
@RequestMapping(path = "/prd/v3/providers", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
@Tag(name = "Providers", description = "MQTT providers for the mobile app")
public class ProviderCredentialsRestController {

    private final ProviderCredentialService credentialService;

    @PreAuthorize("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')")
    @GetMapping("/{key}/credentials")
    @Operation(summary = "Get MQTT credentials", description = "Returns the MQTT credentials for the caller's role, chosen in the order ADMIN -> DEPOSITOR -> USER starting from the caller's highest role. REST credentials are never returned. Sent with Cache-Control: no-store.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "MQTT credentials"),
            @ApiResponse(responseCode = "404", description = "Provider not found or disabled, or no MQTT credentials apply to the caller (e.g. NMI)"),
            @ApiResponse(responseCode = "503", description = "The encryption key is missing or doesn't match") })
    public ResponseEntity<MobileCredentialsResponse> getCredentials(
            @Parameter(example = "av") @PathVariable("key") String key) {
        var roles = ProviderRole.of(SecurityContextHolder.getContext().getAuthentication());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .body(credentialService.mobileCredentials(key, roles));
    }
}
