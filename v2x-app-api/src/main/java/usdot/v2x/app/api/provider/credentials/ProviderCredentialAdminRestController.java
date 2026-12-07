package usdot.v2x.app.api.provider.credentials;

import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import usdot.v2x.app.api.models.dto.provider.CredentialAdminResponse;
import usdot.v2x.app.api.models.dto.provider.CredentialRequest;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/**
 * Admin endpoints for per-role provider credential sets. Responses mask
 * secrets unless {@code reveal=true} is requested for one role, which is
 * audit-logged. Every response is sent with {@code Cache-Control: no-store},
 * and request bodies on these paths are kept out of the error log.
 */
@RestController
@RequestMapping(path = "/prd/v3/admin/providers/{key}/credentials", produces = MediaType.APPLICATION_JSON_VALUE)
@PreAuthorize("hasRole('ROLE_ADMIN')")
@RequiredArgsConstructor
@Tag(name = "Provider Administration", description = "Manage MQTT providers, ACL rules, topic variables and REST proxy endpoints (Admin only)")
public class ProviderCredentialAdminRestController {

    private final ProviderCredentialService credentialService;
    private final SecurityContextUtils securityContextUtils;

    @GetMapping
    @Operation(summary = "List a provider's credential sets", description = "One entry per role that has a set. Secrets are masked.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found")
    public ResponseEntity<List<CredentialAdminResponse>> list(@PathVariable("key") String key) {
        return noStore(credentialService.list(key));
    }

    @GetMapping("/{role}")
    @Operation(summary = "Get one role's credential set", description = "Secrets are masked unless reveal=true, which returns plaintext and writes an audit log entry (admin, provider, role, time; never the value).", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "Unknown role"),
            @ApiResponse(responseCode = "404", description = "Provider or credential set not found"),
            @ApiResponse(responseCode = "503", description = "Reveal requested but the encryption key is missing or doesn't match") })
    public ResponseEntity<CredentialAdminResponse> get(@PathVariable("key") String key,
            @Parameter(example = "DEPOSITOR") @PathVariable("role") String role,
            @RequestParam(name = "reveal", defaultValue = "false") boolean reveal) {
        return noStore(credentialService.get(key, role, reveal, username()));
    }

    @PutMapping("/{role}")
    @Operation(summary = "Set or rotate one role's credential set", description = "Replaces the whole set; omitted fields are cleared. Secrets are stored encrypted.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Credential set saved (secrets masked)"),
            @ApiResponse(responseCode = "400", description = "Invalid credential set or role"),
            @ApiResponse(responseCode = "404", description = "Provider not found"),
            @ApiResponse(responseCode = "503", description = "The encryption key is not configured") })
    public ResponseEntity<CredentialAdminResponse> set(@PathVariable("key") String key,
            @PathVariable("role") String role, @RequestBody CredentialRequest request) {
        return noStore(credentialService.set(key, role, request, username()));
    }

    @DeleteMapping("/{role}")
    @Operation(summary = "Delete one role's credential set", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider or credential set not found")
    public ResponseEntity<Void> delete(@PathVariable("key") String key, @PathVariable("role") String role) {
        credentialService.delete(key, role, username());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).build();
    }

    private String username() {
        return securityContextUtils.getCurrentUsername();
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
