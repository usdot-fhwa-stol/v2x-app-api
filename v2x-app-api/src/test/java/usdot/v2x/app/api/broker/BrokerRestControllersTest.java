package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import usdot.v2x.app.api.GlobalExceptionHandler;
import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerUserResponse;
import usdot.v2x.app.api.services.ErrorLoggingService;
import usdot.v2x.app.api.utils.SecurityContextUtils;

class BrokerRestControllersTest {

    private BrokerAdminService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(BrokerAdminService.class);
        SecurityContextUtils security = mock(SecurityContextUtils.class);
        when(security.getCurrentUsername()).thenReturn("admin");
        mvc = MockMvcBuilders
                .standaloneSetup(new BrokerAdminRestController(service, security))
                .setControllerAdvice(new GlobalExceptionHandler(new ErrorLoggingService()))
                .build();
    }

    @Test
    void configurationControllerIsAdminOnly() {
        Class<?> c = BrokerAdminRestController.class;
        PreAuthorize authorization = c.getAnnotation(PreAuthorize.class);
        assertNotNull(authorization, c.getSimpleName());
        assertEquals("hasRole('ROLE_ADMIN')", authorization.value());
    }

    @Test
    void upsertsARole() throws Exception {
        when(service.upsertRole(any(), eq("admin"))).thenReturn(new BrokerRoleResponse("vehicle", null,
                List.of(new BrokerAclRuleDto("v/${username}/#", BrokerAclAction.PUBLISH, BrokerAclPermission.ALLOW)),
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"), "admin", "admin"));

        mvc.perform(post("/prd/v3/admin/broker/roles").contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"vehicle","rules":[{"topicFilter":"v/${username}/#","action":"PUBLISH"}]}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("vehicle"))
                .andExpect(jsonPath("$.rules[0].topicFilter").value("v/${username}/#"));
        verify(service).upsertRole(argThat(r -> r.getRules().get(0).getAction() == BrokerAclAction.PUBLISH),
                eq("admin"));
    }

    @Test
    void userResponsesNeverIncludeThePassword() throws Exception {
        when(service.upsertUser(any(), eq("admin"))).thenReturn(new BrokerUserResponse("obu-1@fleet", true, null,
                List.of("vehicle"), true, 0, null, null, "admin", "admin"));

        mvc.perform(post("/prd/v3/admin/broker/users").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"obu-1@fleet\",\"password\":\"correct horse battery\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasPassword").value(true))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.passwordHash").doesNotExist());
    }

    @Test
    void usernamesWithDotsAndAtSignsReachTheService() throws Exception {
        mvc.perform(delete("/prd/v3/admin/broker/users/obu.1@fleet")).andExpect(status().isOk());
        verify(service).deleteUser("obu.1@fleet", "admin");
    }

    @Test
    void mapsErrorsToStatusCodes() throws Exception {
        when(service.getRole("missing")).thenThrow(new BrokerNotFoundException("not found"));
        mvc.perform(get("/prd/v3/admin/broker/roles/missing")).andExpect(status().isNotFound());

        org.mockito.Mockito.doThrow(new BrokerConflictException("in use")).when(service).deleteRole("vehicle", "admin");
        mvc.perform(delete("/prd/v3/admin/broker/roles/vehicle")).andExpect(status().isConflict());

        when(service.upsertRetainedPolicy(any(), any())).thenThrow(new IllegalArgumentException("bad ttl"));
        mvc.perform(post("/prd/v3/admin/broker/retained-policies").contentType(MediaType.APPLICATION_JSON)
                .content("{\"topicFilter\":\"a\",\"ttlSeconds\":0}")).andExpect(status().isBadRequest());
    }
}
