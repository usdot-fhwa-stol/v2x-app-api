package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import usdot.v2x.app.api.GlobalExceptionHandler;
import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetricSample;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetrics;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerRetainedMessageList;
import usdot.v2x.app.api.services.ErrorLoggingService;
import usdot.v2x.app.api.utils.SecurityContextUtils;

class BrokerRestControllersTest {

    private BrokerAdminService service;
    private BrokerRuntimeClient runtime;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(BrokerAdminService.class);
        runtime = mock(BrokerRuntimeClient.class);
        SecurityContextUtils security = mock(SecurityContextUtils.class);
        when(security.getCurrentUsername()).thenReturn("admin");
        GlobalExceptionHandler globalHandler = new GlobalExceptionHandler(new ErrorLoggingService());
        mvc = MockMvcBuilders
                .standaloneSetup(new BrokerAdminRestController(service, security, globalHandler),
                        new BrokerRuntimeRestController(runtime, security))
                .setControllerAdvice(globalHandler)
                .build();
    }

    @Test
    void bothControllersAreAdminOnly() {
        for (Class<?> c : List.of(BrokerAdminRestController.class, BrokerRuntimeRestController.class)) {
            PreAuthorize authorization = c.getAnnotation(PreAuthorize.class);
            assertNotNull(authorization, c.getSimpleName());
            assertEquals("hasRole('ROLE_ADMIN')", authorization.value());
        }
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
    void managesTheDenylist() throws Exception {
        Instant expiresAt = Instant.parse("2030-01-01T00:00:00Z");
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        BrokerDeniedSubjectResponse entry = new BrokerDeniedSubjectResponse(3L, "abc", expiresAt, "lost device", now,
                now, "admin", "admin");
        when(service.upsertDeniedSubject(any(), eq("admin"))).thenReturn(entry);
        when(service.listDeniedSubjects()).thenReturn(List.of(entry));

        mvc.perform(post("/prd/v3/admin/broker/denylist").contentType(MediaType.APPLICATION_JSON).content("""
                {"subject":"abc","expiresAt":"2030-01-01T00:00:00Z","description":"lost device"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(3))
                .andExpect(jsonPath("$.subject").value("abc"))
                .andExpect(jsonPath("$.expiresAt").exists());
        verify(service).upsertDeniedSubject(argThat(r -> r.getExpiresAt().equals(expiresAt)), eq("admin"));

        mvc.perform(get("/prd/v3/admin/broker/denylist")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].subject").value("abc"));
        mvc.perform(delete("/prd/v3/admin/broker/denylist/3")).andExpect(status().isOk());
        verify(service).deleteDeniedSubject(3L, "admin");
        mvc.perform(post("/prd/v3/admin/broker/denylist").contentType(MediaType.APPLICATION_JSON)
                .content("{\"subject\":\"abc\",\"expiresAt\":\"tomorrow\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void mapsErrorsToStatusCodes() throws Exception {
        when(service.getRole("missing")).thenThrow(new BrokerNotFoundException("not found"));
        mvc.perform(get("/prd/v3/admin/broker/roles/missing")).andExpect(status().isNotFound());

        when(service.upsertRetainedPolicy(any(), any())).thenThrow(new IllegalArgumentException("bad ttl"));
        mvc.perform(post("/prd/v3/admin/broker/retained-policies").contentType(MediaType.APPLICATION_JSON)
                .content("{\"topicFilter\":\"a\",\"ttlSeconds\":0}")).andExpect(status().isBadRequest());

        when(runtime.status()).thenThrow(new BrokerUnavailableException(HttpStatus.SERVICE_UNAVAILABLE, "down"));
        mvc.perform(get("/prd/v3/admin/broker/status")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void namesTheMissingOrInvalidParameter() throws Exception {
        mvc.perform(delete("/prd/v3/admin/broker/retained-messages"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("'topic'")));
        mvc.perform(get("/prd/v3/admin/broker/client"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("'clientId'")));
        mvc.perform(get("/prd/v3/admin/broker/clients").param("limit", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("'limit'")));
    }

    @Test
    void listsRetainedMessagesWithADefaultFilter() throws Exception {
        when(runtime.retained("#", null, false)).thenReturn(new BrokerRetainedMessageList(List.of(), 0, false));
        mvc.perform(get("/prd/v3/admin/broker/retained-messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void passesTheBrokersTopicValidationErrorsOn() throws Exception {
        // The broker validates retained-message filters and topics; its 400
        // reaches the client as IllegalArgumentException.
        when(runtime.retained("a/#/b", null, false)).thenThrow(new IllegalArgumentException("bad filter"));
        mvc.perform(get("/prd/v3/admin/broker/retained-messages").param("filter", "a/#/b"))
                .andExpect(status().isBadRequest());
        doThrow(new IllegalArgumentException("wildcards")).when(runtime).deleteRetained("a/+");
        mvc.perform(delete("/prd/v3/admin/broker/retained-messages").param("topic", "a/+"))
                .andExpect(status().isBadRequest());

        mvc.perform(delete("/prd/v3/admin/broker/retained-messages").param("topic", "TIM/1"))
                .andExpect(status().isOk());
        verify(runtime).deleteRetained("TIM/1");
    }

    @Test
    void returnsBrokerMetrics() throws Exception {
        when(runtime.metrics()).thenReturn(new BrokerMetrics(List.of(new BrokerMetricSample(
                "mqtt_broker_wide_area_publishes_total", Map.of(), 3))));
        mvc.perform(get("/prd/v3/admin/broker/metrics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.samples[0].name").value("mqtt_broker_wide_area_publishes_total"))
                .andExpect(jsonPath("$.samples[0].value").value(3));
    }

    @ParameterizedTest
    @CsvSource({ "23505, 409", "23503, 409", "23514, 500", "23502, 500", ", 500" })
    void onlyUniqueAndForeignKeyViolationsAreConflicts(String sqlState, int expected) throws Exception {
        when(service.upsertRole(any(), any())).thenThrow(new DataIntegrityViolationException("violation",
                new ConstraintViolationException("violation", new SQLException("violation", sqlState), "some_constraint")));

        mvc.perform(post("/prd/v3/admin/broker/roles").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is(expected));
    }
}
