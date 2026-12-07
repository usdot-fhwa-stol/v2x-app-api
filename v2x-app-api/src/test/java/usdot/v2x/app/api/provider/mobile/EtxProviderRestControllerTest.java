package usdot.v2x.app.api.provider.mobile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;

import reactor.core.publisher.Mono;
import usdot.v2x.app.api.etx.registration.EtxRegistrationService;
import usdot.v2x.app.api.models.etx.registration.ConnectionPostRequest;
import usdot.v2x.app.api.models.etx.registration.ConnectionResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationCheckResponse;
import usdot.v2x.app.api.models.etx.registration.RegistrationPostRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationPutRequest;
import usdot.v2x.app.api.models.etx.registration.RegistrationResponse;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.provider.ProviderNotFoundException;

class EtxProviderRestControllerTest {

    private MobileProviderService providers;
    private EtxRegistrationService registration;
    private EtxProviderRestController controller;

    @BeforeEach
    void setUp() {
        providers = mock(MobileProviderService.class);
        registration = mock(EtxRegistrationService.class);
        controller = new EtxProviderRestController(providers, registration);
        when(providers.requireEtxProvider("etx")).thenReturn(new MqttProvider());
        when(providers.requireEtxProvider("nmi"))
                .thenThrow(new ProviderNotFoundException("Provider 'nmi' has no ETX registration or connection"));
    }

    @Test
    void everyEndpointIsOpenToEveryAppRole() {
        for (Method method : EtxProviderRestController.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(org.springframework.web.bind.annotation.PostMapping.class)
                    || method.isAnnotationPresent(org.springframework.web.bind.annotation.GetMapping.class)
                    || method.isAnnotationPresent(org.springframework.web.bind.annotation.PutMapping.class)) {
                assertEquals("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')",
                        method.getAnnotation(PreAuthorize.class).value(), method.getName());
            }
        }
    }

    @Test
    void registrationResponsesCarryingCertificatesAreNeverCached() {
        RegistrationResponse registered = new RegistrationResponse();
        RegistrationCheckResponse checked = new RegistrationCheckResponse();
        when(registration.register(any(), anyBoolean(), anyInt(), anyInt())).thenReturn(Mono.just(registered));
        when(registration.renew(any(), anyBoolean(), anyInt(), anyInt())).thenReturn(Mono.just(registered));
        when(registration.check("device-1")).thenReturn(Mono.just(checked));

        RegistrationPostRequest post = new RegistrationPostRequest();
        ResponseEntity<RegistrationResponse> created = controller.registerEtxDevice("etx", post, true, 5, 15).block();
        assertSame(registered, created.getBody());
        assertEquals("no-store", created.getHeaders().getCacheControl());
        verify(registration).register(post, true, 5, 15);

        assertEquals("no-store", controller.checkEtxRegistration("etx", "device-1").block().getHeaders().getCacheControl());
        assertEquals("no-store", controller.renewEtxRegistration("etx", new RegistrationPutRequest(), false, 1, 2)
                .block().getHeaders().getCacheControl());
    }

    @Test
    void connectionReturnsTheMqttUrl() {
        ConnectionResponse connection = new ConnectionResponse();
        ConnectionPostRequest request = new ConnectionPostRequest();
        when(registration.connect(request)).thenReturn(Mono.just(connection));
        assertSame(connection, controller.connectEtxDevice("etx", request).block());
    }

    @Test
    void otherProvidersHaveNoRegistrationAndNothingReachesEtx() {
        assertThrows(ProviderNotFoundException.class,
                () -> controller.registerEtxDevice("nmi", new RegistrationPostRequest(), true, 5, 15));
        assertThrows(ProviderNotFoundException.class, () -> controller.checkEtxRegistration("nmi", "device-1"));
        assertThrows(ProviderNotFoundException.class,
                () -> controller.renewEtxRegistration("nmi", new RegistrationPutRequest(), true, 5, 15));
        assertThrows(ProviderNotFoundException.class, () -> controller.connectEtxDevice("nmi", new ConnectionPostRequest()));
        verifyNoInteractions(registration);
    }
}
