package usdot.v2x.app.api.provider.credentials;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.EnumSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import usdot.v2x.app.api.GlobalExceptionHandler;
import usdot.v2x.app.api.models.dto.provider.CredentialAdminResponse;
import usdot.v2x.app.api.models.dto.provider.MobileCredentialsResponse;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.services.ErrorLoggingService;
import usdot.v2x.app.api.utils.SecurityContextUtils;

class ProviderCredentialControllersTest {

    private final ProviderCredentialService service = mock(ProviderCredentialService.class);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void adminCredentialEndpointsAreAdminOnly() {
        PreAuthorize authorization = ProviderCredentialAdminRestController.class.getAnnotation(PreAuthorize.class);
        assertNotNull(authorization);
        assertEquals("hasRole('ROLE_ADMIN')", authorization.value());
    }

    @Test
    void mobileCredentialsAreOpenToEveryAppRole() throws NoSuchMethodException {
        PreAuthorize authorization = ProviderCredentialsRestController.class
                .getMethod("getCredentials", String.class).getAnnotation(PreAuthorize.class);
        assertEquals("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')",
                authorization.value());
    }

    @Test
    void revealIsPassedThroughAndNeverCached() throws Exception {
        SecurityContextUtils security = mock(SecurityContextUtils.class);
        when(security.getCurrentUsername()).thenReturn("admin");
        CredentialAdminResponse revealed = new CredentialAdminResponse();
        revealed.setRole("USER");
        revealed.setMqttPassword("plain");
        revealed.setRevealed(true);
        when(service.get("av", "USER", true, "admin")).thenReturn(revealed);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProviderCredentialAdminRestController(service, security))
                .build();

        mvc.perform(get("/prd/v3/admin/providers/av/credentials/USER").param("reveal", "true"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.mqttPassword").value("plain"));
    }

    @Test
    void mobileCredentialsUseTheCallersRolesAndAreNeverCached() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken("dev", "n/a", "ROLE_DEPOSITOR", "ROLE_USER"));
        when(service.mobileCredentials("av", EnumSet.of(ProviderRole.USER, ProviderRole.DEPOSITOR)))
                .thenReturn(new MobileCredentialsResponse("av", "DEPOSITOR",
                        new MobileCredentialsResponse.Mqtt("av-dep", "secret"), Instant.EPOCH));
        when(service.mobileCredentials(eq("nmi"), any()))
                .thenThrow(new ProviderNotFoundException("No MQTT credentials for provider 'nmi'"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProviderCredentialsRestController(service))
                .setControllerAdvice(new GlobalExceptionHandler(new ErrorLoggingService()))
                .build();

        mvc.perform(get("/prd/v3/providers/av/credentials"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.credentialRole").value("DEPOSITOR"))
                .andExpect(jsonPath("$.mqtt.username").value("av-dep"));
        mvc.perform(get("/prd/v3/providers/nmi/credentials")).andExpect(status().isNotFound());
    }
}
