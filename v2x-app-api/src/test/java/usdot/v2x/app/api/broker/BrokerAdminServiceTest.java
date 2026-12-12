package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.broker.MqttBrokerClientCertificate;
import usdot.v2x.app.api.models.broker.MqttBrokerRetainedPolicy;
import usdot.v2x.app.api.models.broker.MqttBrokerRole;
import usdot.v2x.app.api.models.broker.MqttBrokerTrustedCa;
import usdot.v2x.app.api.models.broker.MqttBrokerUser;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerCertificateRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerTrustedCaRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerUserRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerUserResponse;
import usdot.v2x.app.api.repositories.broker.MqttBrokerClientCertificateRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRetainedPolicyRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRoleRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerTrustedCaRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerUserRepository;

class BrokerAdminServiceTest {

    private MqttBrokerRoleRepository roles;
    private MqttBrokerUserRepository users;
    private MqttBrokerClientCertificateRepository certs;
    private MqttBrokerTrustedCaRepository cas;
    private MqttBrokerRetainedPolicyRepository policies;
    private BrokerAdminService service;

    @BeforeEach
    void setUp() {
        roles = mock(MqttBrokerRoleRepository.class);
        users = mock(MqttBrokerUserRepository.class);
        certs = mock(MqttBrokerClientCertificateRepository.class);
        cas = mock(MqttBrokerTrustedCaRepository.class);
        policies = mock(MqttBrokerRetainedPolicyRepository.class);
        BrokerProperties props = new BrokerProperties();
        props.setBcryptStrength(4);
        service = new BrokerAdminService(roles, users, certs, cas, policies, props);
        when(roles.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        when(users.saveAndFlush(any())).thenAnswer(i -> {
            MqttBrokerUser u = i.getArgument(0);
            if (u.getId() == null) {
                u.setId(7L);
            }
            return u;
        });
        when(certs.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        when(cas.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        when(policies.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
    }

    private static MqttBrokerRole role(String name) {
        MqttBrokerRole r = new MqttBrokerRole();
        r.setId((long) name.hashCode());
        r.setName(name);
        return r;
    }

    private static MqttBrokerUser user(String name) {
        MqttBrokerUser u = new MqttBrokerUser();
        u.setId(7L);
        u.setUsername(name);
        return u;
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
        when(roles.findByName("vehicle")).thenReturn(Optional.empty());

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
        when(roles.findByName("vehicle")).thenReturn(Optional.of(existing));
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
        assertThrows(IllegalArgumentException.class, () -> service.upsertRole(roleRequest("bad name"), "admin"));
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
    void wontDeleteARoleUsersHave() {
        when(roles.findByName("vehicle")).thenReturn(Optional.of(role("vehicle")));
        when(users.findAllByRoles_NameOrderByUsernameAsc("vehicle")).thenReturn(List.of(user("obu-1")));

        assertThrows(BrokerConflictException.class, () -> service.deleteRole("vehicle", "admin"));
        verify(roles, never()).delete(any());
    }

    @Test
    void deletesAnUnusedRole() {
        MqttBrokerRole r = role("vehicle");
        when(roles.findByName("vehicle")).thenReturn(Optional.of(r));
        when(users.findAllByRoles_NameOrderByUsernameAsc("vehicle")).thenReturn(List.of());

        service.deleteRole("vehicle", "admin");
        verify(roles).delete(r);
    }

    @Test
    void missingRoleIsNotFound() {
        when(roles.findByName("nope")).thenReturn(Optional.empty());
        assertThrows(BrokerNotFoundException.class, () -> service.getRole("nope"));
    }

    // -------------------------------------------------------------------- users

    private static BrokerUserRequest userRequest(String name, String password, String... roleNames) {
        BrokerUserRequest r = new BrokerUserRequest();
        r.setUsername(name);
        r.setPassword(password);
        r.setRoles(List.of(roleNames));
        return r;
    }

    @Test
    void createsAUserWithABcryptPassword() {
        when(users.findByUsername("obu-1")).thenReturn(Optional.empty());
        when(roles.findAllByNameIn(any())).thenReturn(List.of(role("vehicle")));
        ArgumentCaptor<MqttBrokerUser> saved = ArgumentCaptor.forClass(MqttBrokerUser.class);

        BrokerUserResponse response = service.upsertUser(userRequest("obu-1", "correct horse battery", "vehicle"),
                "admin");

        verify(users).saveAndFlush(saved.capture());
        String hash = saved.getValue().getPasswordHash();
        assertTrue(hash.startsWith("$2a$"));
        assertTrue(new BCryptPasswordEncoder().matches("correct horse battery", hash));
        assertTrue(response.enabled());
        assertTrue(response.hasPassword());
        assertEquals(List.of("vehicle"), response.roles());
    }

    @Test
    void omittedPasswordKeepsTheCurrentOne() {
        MqttBrokerUser existing = user("obu-1");
        existing.setPasswordHash("$2a$04$existing");
        when(users.findByUsername("obu-1")).thenReturn(Optional.of(existing));

        BrokerUserRequest request = userRequest("obu-1", null);
        request.setEnabled(false);
        BrokerUserResponse response = service.upsertUser(request, "admin");

        assertEquals("$2a$04$existing", existing.getPasswordHash());
        assertFalse(response.enabled());
        assertTrue(response.roles().isEmpty());
    }

    @Test
    void rejectsBadUsersAndPasswords() {
        assertThrows(IllegalArgumentException.class,
                () -> service.upsertUser(userRequest("bad user", "correct horse battery"), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertUser(userRequest("u", "short"), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.upsertUser(userRequest("u", "é".repeat(37)), "admin")); // 74 bytes
        when(roles.findAllByNameIn(any())).thenReturn(List.of());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.upsertUser(userRequest("u", null, "ghost"), "admin"));
        assertTrue(e.getMessage().contains("ghost"));
        verify(users, never()).saveAndFlush(any());
    }

    @Test
    void clearsAPassword() {
        MqttBrokerUser existing = user("obu-1");
        existing.setPasswordHash("$2a$04$existing");
        when(users.findByUsername("obu-1")).thenReturn(Optional.of(existing));

        assertFalse(service.clearPassword("obu-1", "admin").hasPassword());
        assertNull(existing.getPasswordHash());
    }

    @Test
    void deletingAUserDeletesItsCertificatesFirst() {
        MqttBrokerUser u = user("obu-1");
        when(users.findByUsername("obu-1")).thenReturn(Optional.of(u));

        service.deleteUser("obu-1", "admin");

        InOrder order = inOrder(certs, users);
        order.verify(certs).deleteAllByUserId(7L);
        order.verify(users).delete(u);
    }

    // ------------------------------------------------------ client certificates

    @Test
    void pinsAClientCertificate() throws Exception {
        when(users.findByUsername("obu-1")).thenReturn(Optional.of(user("obu-1")));
        when(certs.findByFingerprintSha256(any())).thenReturn(Optional.empty());
        BrokerCertificateRequest request = new BrokerCertificateRequest();
        request.setCertificatePem(BrokerCertificatesTest.pem("client.pem"));

        var response = service.addCertificate("obu-1", request, "admin");

        assertEquals(64, response.fingerprintSha256().length());
        assertEquals("O=Test,CN=obu-1", response.subject());
        ArgumentCaptor<MqttBrokerClientCertificate> saved = ArgumentCaptor.forClass(MqttBrokerClientCertificate.class);
        verify(certs).saveAndFlush(saved.capture());
        assertEquals(7L, saved.getValue().getUserId());
    }

    @Test
    void wontPinACertificateTwice() throws Exception {
        when(users.findByUsername("obu-1")).thenReturn(Optional.of(user("obu-1")));
        MqttBrokerClientCertificate existing = new MqttBrokerClientCertificate();
        existing.setUserId(8L);
        when(certs.findByFingerprintSha256(any())).thenReturn(Optional.of(existing));
        when(users.findById(8L)).thenReturn(Optional.of(user("other")));
        BrokerCertificateRequest request = new BrokerCertificateRequest();
        request.setCertificatePem(BrokerCertificatesTest.pem("client.pem"));

        BrokerConflictException e = assertThrows(BrokerConflictException.class,
                () -> service.addCertificate("obu-1", request, "admin"));
        assertTrue(e.getReason().contains("other"));
    }

    @Test
    void unpinsOnlyTheUsersOwnCertificate() {
        when(users.findByUsername("obu-1")).thenReturn(Optional.of(user("obu-1")));
        MqttBrokerClientCertificate someoneElses = new MqttBrokerClientCertificate();
        someoneElses.setUserId(8L);
        String fp = "ab".repeat(32);
        when(certs.findByFingerprintSha256(fp)).thenReturn(Optional.of(someoneElses));

        assertThrows(BrokerNotFoundException.class, () -> service.deleteCertificate("obu-1", fp.toUpperCase(), "a"));
        verify(certs, never()).delete(any());

        someoneElses.setUserId(7L);
        service.deleteCertificate("obu-1", fp, "a");
        verify(certs, times(1)).delete(someoneElses);
    }

    // -------------------------------------------------------------- trusted CAs

    @Test
    void savesATrustedCaButNotALeafCertificate() throws Exception {
        when(cas.findByFingerprintSha256(any())).thenReturn(Optional.empty());
        when(cas.findByName("fleet")).thenReturn(Optional.empty());
        BrokerTrustedCaRequest request = new BrokerTrustedCaRequest();
        request.setName("fleet");
        request.setCertificatePem(BrokerCertificatesTest.pem("ca.pem"));

        var saved = service.upsertTrustedCa(request, "admin");
        assertEquals("CN=Test Broker CA", saved.subject());
        assertTrue(saved.enabled());

        request.setCertificatePem(BrokerCertificatesTest.pem("client.pem"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertTrustedCa(request, "admin"));
    }

    @Test
    void sameCaUnderAnotherNameConflicts() throws Exception {
        MqttBrokerTrustedCa other = new MqttBrokerTrustedCa();
        other.setName("old");
        when(cas.findByFingerprintSha256(any())).thenReturn(Optional.of(other));
        BrokerTrustedCaRequest request = new BrokerTrustedCaRequest();
        request.setName("fleet");
        request.setCertificatePem(BrokerCertificatesTest.pem("ca.pem"));

        assertThrows(BrokerConflictException.class, () -> service.upsertTrustedCa(request, "admin"));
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
