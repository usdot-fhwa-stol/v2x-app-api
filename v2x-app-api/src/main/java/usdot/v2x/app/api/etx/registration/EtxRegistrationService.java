package usdot.v2x.app.api.etx.registration;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.models.etx.ErrorResponse;
import usdot.v2x.app.api.models.etx.ErrorResponseException;
import usdot.v2x.app.api.models.etx.registration.CompleteResponse;
import usdot.v2x.app.api.models.etx.registration.ConnectionPostRequest;
import usdot.v2x.app.api.models.etx.registration.ConnectionResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationCheckResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationConnectionPostRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationPostRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationPutRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationResponse;
import usdot.v2x.app.api.services.RegistrationLogService;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/**
 * ETX device registration and connection: register a device (which returns
 * its client certificate), renew or check a registration, and get the MQTT
 * URL to connect to. Registration limits are enforced and every registration
 * and connection is recorded in the registration log.
 * <p>
 * Shared by the v2 endpoints ({@code /prd/v2/registration},
 * {@code /prd/v2/connection}) and the provider-scoped v3 endpoints
 * ({@code /prd/v3/providers/{key}/registration} and {@code .../connection}),
 * so both always behave the same.
 */
@Service
@RequiredArgsConstructor
public class EtxRegistrationService {

    private final RegistrationApi registrationApi;
    private final RegistrationLogService registrationLogService;
    private final SecurityContextUtils securityContextUtils;

    /**
     * Registers a device for the caller's vendor (depositors use the depositor
     * vendor ID) after making room under the registration limits.
     *
     * @param retry when true, a pending registration is polled
     *              {@code numRetries} times, {@code secondsBetween} apart
     * @return the device ID and its client certificate
     */
    public Mono<RegistrationResponse> register(RegistrationPostRequest request, boolean retry, int numRetries,
            int secondsBetween) {
        String vendorId = securityContextUtils.determineVendorId();
        String requestedBy = securityContextUtils.determineRequestedBy();
        registrationLogService.ensureCapacityForRegistration(vendorId, requestedBy);

        Mono<RegistrationResponse> registration = retry
                ? registrationApi.clientRegistrationRetryPending(request, numRetries, secondsBetween)
                : registrationApi.clientRegistrationPost(request);
        return registration.doOnSuccess(response -> {
            if (response != null) {
                registrationLogService.logRegistration(response, request.getClientType(),
                        request.getClientSubtype(), vendorId, requestedBy);
            }
        });
    }

    /**
     * Renews an existing registration, e.g. to get a new certificate.
     */
    public Mono<RegistrationResponse> renew(RegistrationPutRequest request, boolean retry, int numRetries,
            int secondsBetween) {
        String vendorId = securityContextUtils.determineVendorId();
        String requestedBy = securityContextUtils.determineRequestedBy();
        registrationLogService.ensureCapacityForRegistration(vendorId, requestedBy);

        return retry
                ? registrationApi.clientRegistrationPutRetryPending(request, numRetries, secondsBetween)
                : registrationApi.clientRegistrationPut(request);
    }

    /**
     * Checks a device's registration and records it as last connected.
     */
    public Mono<RegistrationCheckResponse> check(String deviceId) {
        return registrationApi.checkRegistration(deviceId, securityContextUtils.determineVendorId())
                .doOnSuccess(response -> {
                    if (response != null && response.getDeviceId() != null) {
                        registrationLogService.updateLastConnected(response.getDeviceId());
                    }
                });
    }

    /**
     * Reports the device's location and network and returns the MQTT URL to
     * connect to; records the device as last connected.
     */
    public Mono<ConnectionResponse> connect(ConnectionPostRequest request) {
        return registrationApi.clientConnectionPost(request)
                .doOnSuccess(response -> {
                    if (response != null && request.getDeviceId() != null) {
                        registrationLogService.updateLastConnected(request.getDeviceId());
                    }
                });
    }

    /**
     * Registers then connects in one call. Only used by the deprecated
     * {@code POST /prd/v2/registration-connection}.
     */
    public Mono<CompleteResponse> registerAndConnect(RegistrationConnectionPostRequest request, int numRetries,
            int secondsBetween) {
        String vendorId = securityContextUtils.determineVendorId();
        String requestedBy = securityContextUtils.determineRequestedBy();
        registrationLogService.ensureCapacityForRegistration(vendorId, requestedBy);

        return registrationApi
                .clientRegistrationRetryPending(request.getRegistrationPostRequest(), numRetries, secondsBetween)
                .flatMap(registration -> {
                    if (registration == null) {
                        return Mono.error(new ErrorResponseException(
                                new ErrorResponse("Failed to register device", "unknown error"),
                                HttpStatus.INTERNAL_SERVER_ERROR));
                    }
                    registrationLogService.logRegistration(registration,
                            request.getRegistrationPostRequest().getClientType(),
                            request.getRegistrationPostRequest().getClientSubtype(), vendorId, requestedBy);
                    return registrationApi
                            .clientConnectionPost(request.getConnectionPostRequest(registration.getDeviceId()))
                            .doOnSuccess(connection -> {
                                if (connection != null && registration.getDeviceId() != null) {
                                    registrationLogService.updateLastConnected(registration.getDeviceId());
                                }
                            })
                            .map(connection -> new CompleteResponse(registration, connection));
                });
    }
}
