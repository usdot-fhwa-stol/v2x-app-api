package usdot.v2x.app.api.provider.credentials;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import usdot.v2x.app.api.config.crypto.CryptoProperties;
import usdot.v2x.app.api.config.provider.MqttTopicProperties;
import usdot.v2x.app.api.crypto.AesGcmEncryptor;
import usdot.v2x.app.api.crypto.CredentialEncryptionUnavailableException;
import usdot.v2x.app.api.models.dto.provider.CredentialAdminResponse;
import usdot.v2x.app.api.models.dto.provider.CredentialRequest;
import usdot.v2x.app.api.models.dto.provider.MobileCredentialsResponse;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderCredential;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.provider.admin.ProviderAdminService;
import usdot.v2x.app.api.repositories.provider.J2735MessageIdRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderCredentialRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderMessageTopicRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderTopicVariableRepository;

@DataJpaTest
@ActiveProfiles("test")
class ProviderCredentialServiceTest {

    // base64 of "0123456789abcdef0123456789abcdef" and "fedcba9876543210fedcba9876543210"; test-only keys
    private static final String KEY_1 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final String KEY_2 = "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=";

    @Autowired
    private MqttProviderRepository providerRepository;
    @Autowired
    private MqttProviderAclRuleRepository aclRuleRepository;
    @Autowired
    private MqttProviderTopicVariableRepository topicVariableRepository;
    @Autowired
    private MqttProviderRestEndpointRepository restEndpointRepository;
    @Autowired
    private MqttProviderCredentialRepository credentialRepository;
    @Autowired
    private MqttProviderMessageTopicRepository messageTopicRepository;
    @Autowired
    private J2735MessageIdRepository j2735MessageIdRepository;

    private ProviderAdminService adminService;
    private ProviderCredentialAudit audit;
    private ProviderCredentialService service;

    @BeforeEach
    void setUp() {
        adminService = new ProviderAdminService(providerRepository, aclRuleRepository, topicVariableRepository,
                restEndpointRepository, messageTopicRepository, j2735MessageIdRepository,
                new TopicVariableService(new MqttTopicProperties(), topicVariableRepository));
        audit = mock(ProviderCredentialAudit.class);
        service = serviceWithKey(KEY_1, 1);
        adminService.upsertProvider(provider("av", true), "admin");
    }

    @Test
    void storesSecretsEncryptedAndMasksThemByDefault() {
        service.set("av", "user", mqttAndRest("av-user", "mqtt-secret", "rest-secret"), "admin");

        MqttProviderCredential stored = credentialRepository.findAll().get(0);
        assertEquals(ProviderRole.USER, stored.getCredentialRole());
        assertTrue(stored.getMqttPasswordEnc().startsWith("v1:"));
        assertFalse(stored.getMqttPasswordEnc().contains("mqtt-secret"));
        assertFalse(stored.getRestSecretEnc().contains("rest-secret"));
        assertEquals(1, stored.getKeyVersion());

        CredentialAdminResponse listed = service.list("av").get(0);
        assertEquals("USER", listed.getRole());
        assertEquals("av-user", listed.getMqttUsername());
        assertEquals(CredentialAdminResponse.MASK, listed.getMqttPassword());
        assertEquals(CredentialAdminResponse.MASK, listed.getRestSecret());
        assertFalse(listed.isRevealed());
        assertFalse(listed.isStaleKey());
        verify(audit).set("admin", "av", ProviderRole.USER);
    }

    @Test
    void maskedGetDoesNotAuditButRevealReturnsPlaintextAndAudits() {
        service.set("av", "DEPOSITOR", mqttAndRest("av-dep", "mqtt-secret", null), "admin");

        CredentialAdminResponse masked = service.get("av", "DEPOSITOR", false, "admin");
        assertEquals(CredentialAdminResponse.MASK, masked.getMqttPassword());
        assertNull(masked.getRestSecret());

        CredentialAdminResponse revealed = service.get("av", "DEPOSITOR", true, "admin2");
        assertEquals("mqtt-secret", revealed.getMqttPassword());
        assertTrue(revealed.isRevealed());
        verify(audit).revealed("admin2", "av", ProviderRole.DEPOSITOR);
    }

    @Test
    void afterKeyRotationMaskedListWorksAndFlagsStaleValuesButRevealFails() {
        service.set("av", "USER", mqttAndRest("av-user", "mqtt-secret", null), "admin");
        ProviderCredentialService rotated = serviceWithKey(KEY_2, 2);

        CredentialAdminResponse listed = rotated.list("av").get(0);
        assertTrue(listed.isStaleKey());
        assertEquals(1, listed.getKeyVersion());
        assertThrows(CredentialEncryptionUnavailableException.class,
                () -> rotated.get("av", "USER", true, "admin"));

        rotated.set("av", "USER", mqttAndRest("av-user", "new-secret", null), "admin");
        assertFalse(rotated.list("av").get(0).isStaleKey());
        assertEquals("new-secret", rotated.get("av", "USER", true, "admin").getMqttPassword());
    }

    @Test
    void settingCredentialsWithoutAKeyReturns503AndStoresNothing() {
        ProviderCredentialService noKey = serviceWithKey(null, 1);
        CredentialEncryptionUnavailableException error = assertThrows(CredentialEncryptionUnavailableException.class,
                () -> noKey.set("av", "USER", mqttAndRest("av-user", "mqtt-secret", null), "admin"));
        assertEquals(503, error.getStatusCode().value());
        assertEquals(0, credentialRepository.count());
    }

    @Test
    void setReplacesTheWholeSet() {
        service.set("av", "USER", mqttAndRest("av-user", "mqtt-secret", "rest-secret"), "admin");
        service.set("av", "USER", mqttAndRest("av-user2", "mqtt-secret2", null), "admin");

        assertEquals(1, credentialRepository.count());
        CredentialAdminResponse revealed = service.get("av", "USER", true, "admin");
        assertEquals("av-user2", revealed.getMqttUsername());
        assertEquals("mqtt-secret2", revealed.getMqttPassword());
        assertNull(revealed.getRestSecret());
    }

    @Test
    void rejectsInvalidSets() {
        CredentialRequest passwordOnly = new CredentialRequest();
        passwordOnly.setMqttPassword("secret");
        assertThrows(IllegalArgumentException.class, () -> service.set("av", "USER", passwordOnly, "admin"));

        assertThrows(IllegalArgumentException.class,
                () -> service.set("av", "USER", new CredentialRequest(), "admin"));

        CredentialRequest badHeader = mqttAndRest("u", "p", "s");
        badHeader.setRestApiKeyHeader("X Api Key");
        assertThrows(IllegalArgumentException.class, () -> service.set("av", "USER", badHeader, "admin"));

        CredentialRequest badTokenUrl = mqttAndRest("u", "p", "s");
        badTokenUrl.setRestTokenUrl("ftp://auth.example.com/token");
        assertThrows(IllegalArgumentException.class, () -> service.set("av", "USER", badTokenUrl, "admin"));
        // Neither the message nor a cause may quote the URL: both are logged.
        badTokenUrl.setRestTokenUrl("https://client:hunter 2@auth.example.com/token");
        IllegalArgumentException invalid = assertThrows(IllegalArgumentException.class,
                () -> service.set("av", "USER", badTokenUrl, "admin"));
        assertEquals("restTokenUrl is not a valid URL", invalid.getMessage());
        assertNull(invalid.getCause());

        assertThrows(IllegalArgumentException.class,
                () -> service.set("av", "OWNER", mqttAndRest("u", "p", null), "admin"));
        assertEquals(0, credentialRepository.count());
    }

    @Test
    void deleteRemovesOneRoleAndAudits() {
        service.set("av", "USER", mqttAndRest("av-user", "p", null), "admin");
        service.delete("av", "USER", "admin");
        assertEquals(0, credentialRepository.count());
        verify(audit).deleted("admin", "av", ProviderRole.USER);
        assertThrows(ProviderNotFoundException.class, () -> service.delete("av", "USER", "admin"));
    }

    @Test
    void fallbackChainStartsAtTheCallersHighestRole() {
        assertEquals(List.of(ProviderRole.ADMIN, ProviderRole.DEPOSITOR, ProviderRole.USER),
                ProviderCredentialService.fallbackChain(EnumSet.of(ProviderRole.ADMIN)));
        assertEquals(List.of(ProviderRole.DEPOSITOR, ProviderRole.USER),
                ProviderCredentialService.fallbackChain(EnumSet.of(ProviderRole.USER, ProviderRole.DEPOSITOR)));
        assertEquals(List.of(ProviderRole.USER), ProviderCredentialService.fallbackChain(EnumSet.of(ProviderRole.USER)));
        assertTrue(ProviderCredentialService.fallbackChain(Set.of()).isEmpty());
    }

    @Test
    void mqttAndRestCredentialsAreSelectedIndependently() {
        service.set("av", "ADMIN", mqttAndRest(null, null, "admin-rest"), "admin");
        service.set("av", "DEPOSITOR", mqttAndRest("av-dep", "dep-mqtt", null), "admin");
        service.set("av", "USER", mqttAndRest("av-user", "user-mqtt", "user-rest"), "admin");
        MqttProvider av = adminService.getProvider("av");

        Set<ProviderRole> admin = EnumSet.of(ProviderRole.ADMIN);
        assertEquals(ProviderRole.DEPOSITOR, service
                .select(av, admin, MqttProviderCredential::hasMqttCredentials).orElseThrow().getCredentialRole());
        assertEquals(ProviderRole.ADMIN, service
                .select(av, admin, MqttProviderCredential::hasRestCredentials).orElseThrow().getCredentialRole());

        Set<ProviderRole> depositor = EnumSet.of(ProviderRole.DEPOSITOR);
        assertEquals(ProviderRole.DEPOSITOR, service
                .select(av, depositor, MqttProviderCredential::hasMqttCredentials).orElseThrow().getCredentialRole());
        assertEquals(ProviderRole.USER, service
                .select(av, depositor, MqttProviderCredential::hasRestCredentials).orElseThrow().getCredentialRole());

        assertTrue(service.select(av, Set.of(), MqttProviderCredential::hasMqttCredentials).isEmpty());
    }

    @Test
    void mobileCredentialsReturnTheCallersMqttSetOnly() {
        service.set("av", "DEPOSITOR", mqttAndRest("av-dep", "dep-mqtt", "dep-rest"), "admin");
        service.set("av", "USER", mqttAndRest("av-user", "user-mqtt", null), "admin");

        MobileCredentialsResponse depositor = service.mobileCredentials("av", EnumSet.of(ProviderRole.DEPOSITOR));
        assertEquals("av", depositor.getProvider());
        assertEquals("DEPOSITOR", depositor.getCredentialRole());
        assertEquals("av-dep", depositor.getMqtt().getUsername());
        assertEquals("dep-mqtt", depositor.getMqtt().getPassword());

        MobileCredentialsResponse user = service.mobileCredentials("av", EnumSet.of(ProviderRole.USER));
        assertEquals("user-mqtt", user.getMqtt().getPassword());
        assertTrue(service.hasMqttCredentials(adminService.getProvider("av"), EnumSet.of(ProviderRole.USER)));
    }

    @Test
    void mobileCredentialsAre404ForMissingDisabledOrUncredentialedProviders() {
        assertThrows(ProviderNotFoundException.class,
                () -> service.mobileCredentials("av", EnumSet.of(ProviderRole.USER)));
        assertThrows(ProviderNotFoundException.class,
                () -> service.mobileCredentials("missing", EnumSet.of(ProviderRole.USER)));

        service.set("av", "USER", mqttAndRest("av-user", "user-mqtt", null), "admin");
        adminService.setEnabled("av", false, "admin");
        assertThrows(ProviderNotFoundException.class,
                () -> service.mobileCredentials("av", EnumSet.of(ProviderRole.USER)));
    }

    @Test
    void restOnlySetDoesNotGiveMqttCredentials() {
        service.set("av", "USER", mqttAndRest(null, null, "user-rest"), "admin");
        assertFalse(service.hasMqttCredentials(adminService.getProvider("av"), EnumSet.of(ProviderRole.USER)));
        assertThrows(ProviderNotFoundException.class,
                () -> service.mobileCredentials("av", EnumSet.of(ProviderRole.USER)));
        assertNotEquals(null, credentialRepository.findAll().get(0).getRestSecretEnc());
    }

    private ProviderCredentialService serviceWithKey(String key, int version) {
        CryptoProperties properties = new CryptoProperties();
        properties.setEncryptionKey(key);
        properties.setKeyVersion(version);
        return new ProviderCredentialService(credentialRepository, providerRepository, adminService,
                new AesGcmEncryptor(properties), audit);
    }

    private static CredentialRequest mqttAndRest(String mqttUser, String mqttPassword, String restSecret) {
        CredentialRequest request = new CredentialRequest();
        request.setMqttUsername(mqttUser);
        request.setMqttPassword(mqttPassword);
        request.setRestSecret(restSecret);
        return request;
    }

    static ProviderRequest provider(String key, boolean enabled) {
        ProviderRequest request = new ProviderRequest();
        request.setKey(key);
        request.setDisplayName(key.toUpperCase());
        request.setType(key.toUpperCase());
        request.setEnabled(enabled);
        request.setMqttHost("broker.example.com");
        request.setMqttProtocol("tcp");
        request.setMqttPort(1883);
        request.setPayloadFormat(PayloadFormat.UNSIGNED_UPER);
        return request;
    }
}
