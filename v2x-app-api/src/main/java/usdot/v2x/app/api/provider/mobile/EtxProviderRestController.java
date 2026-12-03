package usdot.v2x.app.api.provider.mobile;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.etx.registration.EtxRegistrationService;
import usdot.v2x.app.api.models.etx.registration.ConnectionPostRequest;
import usdot.v2x.app.api.models.etx.registration.ConnectionResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationCheckResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationPostRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationPutRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationResponse;

// Use Spring's @RequestBody here, not io.swagger's: the swagger annotation breaks body parsing.

/**
 * Provider-scoped ETX device registration and connection for the app. Only
 * enabled {@code ETX_CONNECTION} providers have these endpoints. Request and
 * response bodies are the same as the v2 endpoints, and both use
 * {@link EtxRegistrationService}. Responses that carry the client certificate
 * and private key are sent with {@code Cache-Control: no-store}.
 */
@RestController
@RequestMapping(path = "/prd/v3/providers/{key}", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
@Tag(name = "Providers", description = "MQTT providers for the mobile app")
public class EtxProviderRestController {

    private static final String APP_ROLES = "hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')";

    private final MobileProviderService mobileProviderService;
    private final EtxRegistrationService registrationService;

    @PreAuthorize(APP_ROLES)
    @PostMapping("/registration")
    @Operation(summary = "Register an ETX device", description = "Registers a device with ETX and returns its device ID and client certificate (cert.pem, key.pem, ca.pem). Same body and behavior as POST /prd/v2/registration. Sent with Cache-Control: no-store.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Device ID and client certificate"),
            @ApiResponse(responseCode = "404", description = "Provider not found, disabled, or not an ETX-connection provider") })
    public Mono<ResponseEntity<RegistrationResponse>> registerEtxDevice(@Parameter(example = "etx") @PathVariable("key") String key,
            @RequestBody RegistrationPostRequest request,
            @Parameter(description = "Poll a pending registration until it completes") @RequestParam(name = "retry", required = false, defaultValue = "true") boolean retry,
            @Parameter(description = "Number of polls for a pending registration") @RequestParam(name = "num_retries", required = false, defaultValue = "5") Integer numRetries,
            @Parameter(description = "Seconds between polls") @RequestParam(name = "num_sec_to_sleep", required = false, defaultValue = "15") Integer secondsBetween) {
        mobileProviderService.requireEtxProvider(key);
        return registrationService.register(request, retry, numRetries, secondsBetween).map(EtxProviderRestController::noStore);
    }

    @PreAuthorize(APP_ROLES)
    @GetMapping("/registration")
    @Operation(summary = "Check an ETX device registration", description = "Returns the registration status and certificate for a device. Same as GET /prd/v2/registration. Sent with Cache-Control: no-store.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found, disabled, or not an ETX-connection provider")
    public Mono<ResponseEntity<RegistrationCheckResponse>> checkEtxRegistration(@PathVariable("key") String key,
            @Parameter(description = "Device ID", required = true, example = "f7306888-94c9-478b-a076-bba9378563a9") @RequestParam("DeviceID") String deviceId) {
        mobileProviderService.requireEtxProvider(key);
        return registrationService.check(deviceId).map(EtxProviderRestController::noStore);
    }

    @PreAuthorize(APP_ROLES)
    @PutMapping("/registration")
    @Operation(summary = "Renew an ETX device registration", description = "Renews a registration, e.g. for a new certificate. Same body and behavior as PUT /prd/v2/registration. Sent with Cache-Control: no-store.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found, disabled, or not an ETX-connection provider")
    public Mono<ResponseEntity<RegistrationResponse>> renewEtxRegistration(@PathVariable("key") String key,
            @RequestBody RegistrationPutRequest request,
            @RequestParam(name = "retry", required = false, defaultValue = "true") boolean retry,
            @RequestParam(name = "num_retries", required = false, defaultValue = "5") Integer numRetries,
            @RequestParam(name = "num_sec_to_sleep", required = false, defaultValue = "15") Integer secondsBetween) {
        mobileProviderService.requireEtxProvider(key);
        return registrationService.renew(request, retry, numRetries, secondsBetween).map(EtxProviderRestController::noStore);
    }

    @PreAuthorize(APP_ROLES)
    @PostMapping("/connection")
    @Operation(summary = "Connect an ETX device", description = "Reports the device's location and network and returns the MQTT URL to connect to. Same body and behavior as POST /prd/v2/connection.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found, disabled, or not an ETX-connection provider")
    public Mono<ConnectionResponse> connectEtxDevice(@PathVariable("key") String key, @RequestBody ConnectionPostRequest request) {
        mobileProviderService.requireEtxProvider(key);
        return registrationService.connect(request);
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
