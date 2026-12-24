package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.repositories.broker.MqttBrokerDeniedSubjectRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRetainedPolicyRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRoleRepository;

/** Runs the admin service against real repositories (H2). */
@DataJpaTest
@ActiveProfiles("test")
class BrokerAdminServiceJpaTest {

    @Autowired
    private TestEntityManager entityManager;
    @Autowired
    private MqttBrokerRoleRepository roles;
    @Autowired
    private MqttBrokerDeniedSubjectRepository deniedSubjects;
    @Autowired
    private MqttBrokerRetainedPolicyRepository policies;

    private BrokerAdminService service;

    @BeforeEach
    void setUp() {
        service = new BrokerAdminService(roles, deniedSubjects, policies);
    }

    private static BrokerRoleRequest role(String name, BrokerAclRuleDto... rules) {
        BrokerRoleRequest r = new BrokerRoleRequest();
        r.setName(name);
        r.setRules(List.of(rules));
        return r;
    }

    private static BrokerAclRuleDto rule(String filter, BrokerAclAction action, BrokerAclPermission permission) {
        return new BrokerAclRuleDto(filter, action, permission);
    }

    @Test
    void replacingARoleCanKeepARuleAsIs() {
        service.upsertRole(role("vehicle", rule("a/#", BrokerAclAction.PUBLISH, null),
                rule("b/#", BrokerAclAction.SUBSCRIBE, null)), "admin");
        entityManager.clear();

        BrokerRoleResponse replaced = service.upsertRole(role("vehicle",
                rule("c/#", BrokerAclAction.ALL, BrokerAclPermission.DENY),
                rule("a/#", BrokerAclAction.PUBLISH, null)), "admin2");
        entityManager.clear();

        BrokerRoleResponse read = service.getRole("vehicle");
        assertEquals(List.of("c/#", "a/#"), read.rules().stream().map(BrokerAclRuleDto::getTopicFilter).toList());
        assertEquals("admin", read.createdBy());
        assertEquals("admin2", read.updatedBy());
        assertEquals(replaced.rules(), read.rules());
    }

    @Test
    void deletingARoleDeletesItsRules() {
        service.upsertRole(role("vehicle", rule("a/#", BrokerAclAction.ALL, null)), "admin");
        service.deleteRole("vehicle", "admin");
        entityManager.flush();
        assertTrue(service.listRoles().isEmpty());
    }

    @Test
    void replacingADenylistEntryKeepsItsIdAndCreator() {
        Instant expiresAt = Instant.parse("2100-01-01T00:00:00Z");
        BrokerDeniedSubjectRequest request = new BrokerDeniedSubjectRequest();
        request.setSubject("abc");
        request.setExpiresAt(expiresAt);
        long id = service.upsertDeniedSubject(request, "admin").id();
        entityManager.clear();
        request.setExpiresAt(expiresAt.plusSeconds(60));
        service.upsertDeniedSubject(request, "admin2");
        entityManager.clear();

        List<BrokerDeniedSubjectResponse> listed = service.listDeniedSubjects();
        assertEquals(1, listed.size());
        assertEquals(id, listed.get(0).id());
        assertEquals(expiresAt.plusSeconds(60), listed.get(0).expiresAt());
        assertEquals("admin", listed.get(0).createdBy());
        assertEquals("admin2", listed.get(0).updatedBy());

        service.deleteDeniedSubject(id, "admin");
        entityManager.flush();
        assertEquals(0, deniedSubjects.count());
    }

    @Test
    void changingOnlyRulesMovesUpdatedAt() {
        service.upsertRole(role("vehicle", rule("a/#", BrokerAclAction.ALL, null)), "admin");
        entityManager.clear();
        Instant roleSaved = service.getRole("vehicle").updatedAt();
        entityManager.clear();

        service.upsertRole(role("vehicle", rule("#", BrokerAclAction.ALL, null)), "admin");
        entityManager.clear();

        assertTrue(service.getRole("vehicle").updatedAt().isAfter(roleSaved));
    }

    @Test
    void listingRolesDoesntRunAQueryPerRole() {
        for (int i = 0; i < 10; i++) {
            service.upsertRole(role("role-" + i, rule("a/#", BrokerAclAction.ALL, null),
                    rule("b/#", BrokerAclAction.ALL, null)), "admin");
        }
        entityManager.clear();
        Statistics statistics = entityManager.getEntityManager().getEntityManagerFactory()
                .unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        try {
            statistics.clear();
            List<BrokerRoleResponse> listedRoles = service.listRoles();
            assertEquals(2, statistics.getPrepareStatementCount());
            assertEquals(10, listedRoles.size());
            assertEquals(2, listedRoles.get(9).rules().size());
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }
}
