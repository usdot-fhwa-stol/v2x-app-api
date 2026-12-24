package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.broker.MqttBrokerDeniedSubject;
import usdot.v2x.app.api.models.broker.MqttBrokerRetainedPolicy;
import usdot.v2x.app.api.models.broker.MqttBrokerRole;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.repositories.broker.MqttBrokerDeniedSubjectRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRetainedPolicyRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRoleRepository;

class BrokerAdminServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private MqttBrokerRoleRepository roles;
    private MqttBrokerDeniedSubjectRepository deniedSubjects;
    private MqttBrokerRetainedPolicyRepository policies;
    private BrokerAdminService service;

    @BeforeEach
    void setUp() {
        roles = mock(MqttBrokerRoleRepository.class);
        deniedSubjects = mock(MqttBrokerDeniedSubjectRepository.class);
        policies = mock(MqttBrokerRetainedPolicyRepository.class);
        service = new BrokerAdminService(roles, deniedSubjects, policies);
        service.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        when(roles.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        when(deniedSubjects.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        when(policies.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
    }

    private static MqttBrokerRole role(String name) {
        MqttBrokerRole r = new MqttBrokerRole();
        r.setId((long) name.hashCode());
        r.setName(name);
        return r;
    }

    private static BrokerRoleRequest roleRequest(String name, BrokerAclRuleDto... rules) {
        BrokerRoleRequest r = new BrokerRoleRequest();
        r.setName(name);
        r.setRules(List.of(rules));
        return r;
    }

    // -------------------------------------------------------------------- roles

    @Test
    void createsARoleWithOrderedRulesDefaultingToAllow() {
        when(roles.findForUpdateByName("vehicle")).thenReturn(Optional.empty());

        BrokerRoleResponse saved = service.upsertRole(roleRequest("vehicle",
                new BrokerAclRuleDto("vehicles/${username}/#", BrokerAclAction.PUBLISH, null),
                new BrokerAclRuleDto("vehicles/+/secret", BrokerAclAction.ALL, BrokerAclPermission.DENY)), "admin");

        assertEquals("vehicle", saved.name());
        assertEquals(2, saved.rules().size());
        assertEquals(BrokerAclPermission.ALLOW, saved.rules().get(0).getPermission());
        assertEquals(BrokerAclPermission.DENY, saved.rules().get(1).getPermission());
        assertEquals("admin", saved.createdBy());
    }

    @Test
    void replacingARoleFlushesTheOldRulesFirst() {
        MqttBrokerRole existing = role("vehicle");
        existing.getRules().add(new usdot.v2x.app.api.models.broker.MqttBrokerAclRule());
        when(roles.findForUpdateByName("vehicle")).thenReturn(Optional.of(existing));
        List<Integer> sizesAtFlush = new ArrayList<>();
        when(roles.saveAndFlush(any())).thenAnswer(i -> {
            sizesAtFlush.add(((MqttBrokerRole) i.getArgument(0)).getRules().size());
            return i.getArgument(0);
        });

        service.upsertRole(roleRequest("vehicle", new BrokerAclRuleDto("a/#", BrokerAclAction.SUBSCRIBE, null)),
                "admin");

        assertEquals(List.of(0, 1), sizesAtFlush);
    }

    @Test
    void rejectsInvalidRoles() {
        for (String name : List.of("bad name", ".", "..")) {
            assertThrows(IllegalArgumentException.class, () -> service.upsertRole(roleRequest(name), "admin"));
        }
        assertThrows(IllegalArgumentException.class, () -> service.upsertRole(
                roleRequest("r", new BrokerAclRuleDto("a/#/b", BrokerAclAction.PUBLISH, null)), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertRole(
                roleRequest("r", new BrokerAclRuleDto("a", null, null)), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertRole(roleRequest("r",
                new BrokerAclRuleDto("a", BrokerAclAction.PUBLISH, BrokerAclPermission.ALLOW),
                new BrokerAclRuleDto("a", BrokerAclAction.PUBLISH, BrokerAclPermission.DENY)), "admin"));
        verify(roles, never()).saveAndFlush(any());
    }

    @Test
    void deletesARole() {
        MqttBrokerRole r = role("vehicle");
        when(roles.findForUpdateByName("vehicle")).thenReturn(Optional.of(r));

        service.deleteRole("vehicle", "admin");
        verify(roles).delete(r);
    }

    @Test
    void missingRoleIsNotFound() {
        when(roles.findByName("nope")).thenReturn(Optional.empty());
        assertThrows(BrokerNotFoundException.class, () -> service.getRole("nope"));
    }

    // ---------------------------------------------------------- denied subjects

    private static BrokerDeniedSubjectRequest denyRequest(String subject, Instant expiresAt) {
        BrokerDeniedSubjectRequest r = new BrokerDeniedSubjectRequest();
        r.setSubject(subject);
        r.setExpiresAt(expiresAt);
        r.setDescription("lost device");
        return r;
    }

    @Test
    void upsertsDeniedSubjectsBySubject() {
        when(deniedSubjects.findBySubject("abc")).thenReturn(Optional.empty());
        // Pasted whitespace would keep the entry from ever matching a token.
        var created = service.upsertDeniedSubject(denyRequest(" abc\n", NOW.plusSeconds(1)), "admin");
        assertEquals("abc", created.subject());
        assertEquals("admin", created.createdBy());

        MqttBrokerDeniedSubject existing = new MqttBrokerDeniedSubject();
        existing.setId(3L);
        existing.setSubject("abc");
        existing.setCreatedBy("admin");
        when(deniedSubjects.findBySubject("abc")).thenReturn(Optional.of(existing));
        var updated = service.upsertDeniedSubject(denyRequest("abc", NOW.plusSeconds(7200)), "admin2");
        assertEquals(3L, updated.id());
        assertEquals(NOW.plusSeconds(7200), updated.expiresAt());
        assertEquals("lost device", updated.description());
        assertEquals("admin", updated.createdBy());
        assertEquals("admin2", updated.updatedBy());
    }

    @Test
    void rejectsBadDeniedSubjects() {
        for (String subject : new String[] { null, "", "  ", "a\u0000b", "é", "a".repeat(256) }) {
            BrokerDeniedSubjectRequest request = denyRequest(subject, NOW.plusSeconds(60));
            assertThrows(IllegalArgumentException.class, () -> service.upsertDeniedSubject(request, "admin"));
        }
        for (Instant expiresAt : new Instant[] { null, NOW, NOW.minusSeconds(1) }) {
            BrokerDeniedSubjectRequest request = denyRequest("abc", expiresAt);
            assertThrows(IllegalArgumentException.class, () -> service.upsertDeniedSubject(request, "admin"));
        }
        verify(deniedSubjects, never()).saveAndFlush(any());
    }

    @Test
    void deletesDeniedSubjectsById() {
        MqttBrokerDeniedSubject existing = new MqttBrokerDeniedSubject();
        when(deniedSubjects.findById(3L)).thenReturn(Optional.of(existing));
        service.deleteDeniedSubject(3L, "admin");
        verify(deniedSubjects).delete(existing);
        assertThrows(BrokerNotFoundException.class, () -> service.deleteDeniedSubject(9L, "admin"));
    }

    // ------------------------------------------------------ retained policies

    @Test
    void upsertsRetainedPoliciesByFilter() {
        MqttBrokerRetainedPolicy existing = new MqttBrokerRetainedPolicy();
        existing.setId(3L);
        existing.setTopicFilter("TIM/#");
        existing.setTtlSeconds(60L);
        when(policies.findByTopicFilter("TIM/#")).thenReturn(Optional.of(existing));
        BrokerRetainedPolicyRequest request = new BrokerRetainedPolicyRequest();
        request.setTopicFilter("TIM/#");
        request.setTtlSeconds(3600L);

        var saved = service.upsertRetainedPolicy(request, "admin");
        assertEquals(3L, saved.id());
        assertEquals(3600L, saved.ttlSeconds());
    }

    @Test
    void rejectsBadRetainedPolicies() {
        BrokerRetainedPolicyRequest request = new BrokerRetainedPolicyRequest();
        request.setTopicFilter("TIM/#");
        for (Long ttl : new Long[] { null, 0L, -1L, 315_360_001L }) {
            request.setTtlSeconds(ttl);
            assertThrows(IllegalArgumentException.class, () -> service.upsertRetainedPolicy(request, "admin"));
        }
        request.setTtlSeconds(10L);
        request.setTopicFilter("a/${username}");
        assertThrows(IllegalArgumentException.class, () -> service.upsertRetainedPolicy(request, "admin"));
    }

    @Test
    void deletingAMissingPolicyIsNotFound() {
        when(policies.findById(9L)).thenReturn(Optional.empty());
        assertThrows(BrokerNotFoundException.class, () -> service.deleteRetainedPolicy(9L, "admin"));
    }
}
