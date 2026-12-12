package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerCertificateRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerUserRequest;
import usdot.v2x.app.api.repositories.broker.MqttBrokerClientCertificateRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRetainedPolicyRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRoleRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerTrustedCaRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerUserRepository;

/** Runs the admin service against real repositories (H2). */
@DataJpaTest
@ActiveProfiles("test")
class BrokerAdminServiceJpaTest {

    @Autowired
    private TestEntityManager entityManager;
    @Autowired
    private MqttBrokerRoleRepository roles;
    @Autowired
    private MqttBrokerUserRepository users;
    @Autowired
    private MqttBrokerClientCertificateRepository certs;
    @Autowired
    private MqttBrokerTrustedCaRepository cas;
    @Autowired
    private MqttBrokerRetainedPolicyRepository policies;

    private BrokerAdminService service;

    @BeforeEach
    void setUp() {
        BrokerProperties props = new BrokerProperties();
        props.setBcryptStrength(4);
        service = new BrokerAdminService(roles, users, certs, cas, policies, props);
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
    void usersGetRolesAndRolesInUseCantBeDeleted() {
        service.upsertRole(role("vehicle"), "admin");
        service.upsertRole(role("rsu"), "admin");
        BrokerUserRequest user = new BrokerUserRequest();
        user.setUsername("obu-1");
        user.setPassword("correct horse battery");
        user.setRoles(List.of("vehicle", "rsu"));
        service.upsertUser(user, "admin");
        entityManager.clear();

        assertEquals(List.of("rsu", "vehicle"), service.getUser("obu-1").roles());
        assertEquals(1, service.listUsers("rsu").size());
        assertThrows(BrokerConflictException.class, () -> service.deleteRole("rsu", "admin"));

        user.setPassword(null);
        user.setRoles(List.of("vehicle"));
        service.upsertUser(user, "admin");
        entityManager.clear();
        assertTrue(service.getUser("obu-1").hasPassword());
        service.deleteRole("rsu", "admin");
        entityManager.flush();
        assertEquals(List.of("vehicle"), service.listRoles().stream().map(BrokerRoleResponse::name).toList());
    }

    @Test
    void deletingAUserDeletesItsCertificates() throws Exception {
        BrokerUserRequest user = new BrokerUserRequest();
        user.setUsername("obu-1");
        service.upsertUser(user, "admin");
        BrokerCertificateRequest cert = new BrokerCertificateRequest();
        cert.setCertificatePem(BrokerCertificatesTest.pem("client.pem"));
        service.addCertificate("obu-1", cert, "admin");
        assertEquals(1, service.getUser("obu-1").certificateCount());
        assertEquals(1, service.listUsers(null).get(0).certificateCount());
        assertThrows(BrokerConflictException.class, () -> service.addCertificate("obu-1", cert, "admin"));

        service.deleteUser("obu-1", "admin");
        entityManager.flush();
        assertEquals(0, certs.count());
        assertEquals(0, users.count());
    }
}
