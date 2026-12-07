package usdot.v2x.app.api.etx.registration;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;
import usdot.v2x.app.api.models.etx.registration.ConnectionPostRequest;
import usdot.v2x.app.api.models.etx.registration.ConnectionResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationCheckResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationClientSubType;
import usdot.v2x.app.api.models.etx.registration.RegistrationClientType;
import usdot.v2x.app.api.models.etx.registration.RegistrationPostRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationResponse;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.provider.mobile.EtxProviderRestController;
import usdot.v2x.app.api.provider.mobile.MobileProviderService;
import usdot.v2x.app.api.services.RegistrationLogService;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/**
 * The v3 ETX registration and connection endpoints must behave exactly like
 * the v2 ones: same ETX calls, same registration-limit check, same registration
 * log entries, same response.
 */
class EtxRegistrationParityTest {

    @Test
    void v3RegistrationAndConnectionMatchV2() throws Exception {
        RegistrationApi api = mock(RegistrationApi.class);
        RegistrationLogService log = mock(RegistrationLogService.class);
        SecurityContextUtils security = mock(SecurityContextUtils.class);
        when(security.determineVendorId()).thenReturn("vendor");
        when(security.determineRequestedBy()).thenReturn("user");
        RegistrationResponse registered = new RegistrationResponse();
        registered.setDeviceId("device-1");
        RegistrationCheckResponse checked = new RegistrationCheckResponse();
        checked.setDeviceId("device-1");
        ConnectionResponse connected = new ConnectionResponse();
        when(api.clientRegistrationRetryPending(any(), any(Integer.class), any(Integer.class))).thenReturn(Mono.just(registered));
        when(api.checkRegistration("device-1", "vendor")).thenReturn(Mono.just(checked));
        when(api.clientConnectionPost(any())).thenReturn(Mono.just(connected));
        EtxRegistrationService service = new EtxRegistrationService(api, log, security);

        RegistrationRestController v2 = new RegistrationRestController(api);
        Field field = RegistrationRestController.class.getDeclaredField("etxRegistrationService");
        field.setAccessible(true);
        field.set(v2, service);
        MobileProviderService providers = mock(MobileProviderService.class);
        when(providers.requireEtxProvider("etx")).thenReturn(new MqttProvider());
        EtxProviderRestController v3 = new EtxProviderRestController(providers, service);

        RegistrationPostRequest request = new RegistrationPostRequest();
        request.setClientType(RegistrationClientType.Vehicle);
        request.setClientSubtype(RegistrationClientSubType.PassengerCar);
        ConnectionPostRequest connection = new ConnectionPostRequest();
        connection.setDeviceId("device-1");

        assertSame(v2.postRegistration(request, true, 5, 15).block(), v3.registerEtxDevice("etx", request, true, 5, 15).block().getBody());
        assertSame(v2.checkRegistration("device-1").block(), v3.checkEtxRegistration("etx", "device-1").block().getBody());
        assertSame(v2.postConnection(connection).block(), v3.connectEtxDevice("etx", connection).block());

        verify(log, times(2)).ensureCapacityForRegistration("vendor", "user");
        verify(log, times(2)).logRegistration(registered, RegistrationClientType.Vehicle,
                RegistrationClientSubType.PassengerCar, "vendor", "user");
        verify(log, times(4)).updateLastConnected("device-1");
        verify(api, times(2)).clientRegistrationRetryPending(request, 5, 15);
    }
}
