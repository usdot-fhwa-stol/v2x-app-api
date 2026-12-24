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

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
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
        GlobalExceptionHandler globalHandler = new GlobalExceptionHandler(new ErrorLoggingService());
        mvc = MockMvcBuilders
                .standaloneSetup(new BrokerAdminRestController(service, security, globalHandler))
                .setControllerAdvice(globalHandler)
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
