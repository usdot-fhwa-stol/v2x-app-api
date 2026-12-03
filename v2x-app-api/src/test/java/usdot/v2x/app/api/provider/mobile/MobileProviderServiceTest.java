package usdot.v2x.app.api.provider.mobile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import usdot.v2x.app.api.config.crypto.CryptoProperties;
import usdot.v2x.app.api.config.etx.EtxProperties;
import usdot.v2x.app.api.config.provider.MqttTopicProperties;
import usdot.v2x.app.api.crypto.AesGcmEncryptor;
import usdot.v2x.app.api.etx.registration.RegistrationApi;
import usdot.v2x.app.api.models.dto.provider.AclRuleRequest;
import usdot.v2x.app.api.models.dto.provider.CredentialRequest;
import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;
import usdot.v2x.app.api.models.dto.provider.MobileAclRuleResponse;
import usdot.v2x.app.api.models.dto.provider.MobileProviderResponse;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.ProviderMisconfiguredException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.provider.admin.ProviderAdminService;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialAudit;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialService;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderCredentialRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderTopicVariableRepository;

@DataJpaTest
@ActiveProfiles("test")
class MobileProviderServiceTest {

    private static final Set<ProviderRole> USER = EnumSet.of(ProviderRole.USER);
    private static final Set<ProviderRole> DEPOSITOR = EnumSet.of(ProviderRole.DEPOSITOR);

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

    private MqttTopicProperties topicProperties;
    private ProviderAdminService admin;
    private ProviderCredentialService credentials;
    private RegistrationApi registrationApi;
    private MobileProviderService service;

    @BeforeEach
    void setUp() {
        topicProperties = new MqttTopicProperties();
        Map<String, List<String>> av = new LinkedHashMap<>();
        av.put("publishAgency", List.of("DDOT"));
        av.put("subscribeAgency", List.of("DDOT", "Raven"));
        topicProperties.getTopicVariables().put("av", av);
        TopicVariableService variables = new TopicVariableService(topicProperties, topicVariableRepository);
        admin = new ProviderAdminService(providerRepository, aclRuleRepository, topicVariableRepository,
                restEndpointRepository, variables);
        CryptoProperties crypto = new CryptoProperties();
        crypto.setEncryptionKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
        credentials = new ProviderCredentialService(credentialRepository, providerRepository, admin,
                new AesGcmEncryptor(crypto), mock(ProviderCredentialAudit.class));
        registrationApi = mock(RegistrationApi.class);
        service = new MobileProviderService(providerRepository, aclRuleRepository, restEndpointRepository,
                variables, credentials, registrationApi, new EtxProperties());
        seedLikeMigration010();
    }

    @Test
    void listsEnabledProvidersInPriorityOrderLikeTheDesignExample() throws Exception {
        JsonNode providers = new ObjectMapper().valueToTree(service.listProviders(USER));

        assertEquals(3, providers.size());
        assertEquals(new ObjectMapper().readTree("""
                {"key":"etx","type":"ETX","displayName":"ETX","enabled":true,"priority":0,
                 "mqtt":{"connectionSource":"ETX_CONNECTION","authType":"ETX_CERT"},
                 "payloadFormat":"GEO_ROUTED_PROTO_UNSIGNED_UPER","aclRulesPath":"/prd/v3/providers/etx/acl-rules",
                 "registrationPath":"/prd/v3/providers/etx/registration","connectionPath":"/prd/v3/providers/etx/connection"}
                """), providers.get(0));
        assertEquals(new ObjectMapper().readTree("""
                {"key":"nmi","type":"NMI","displayName":"OmniTrust National Mobility Interchange","enabled":true,
                 "priority":10,"mqtt":{"connectionSource":"STATIC","host":"mqtt.us.mobilityinterchange.com",
                 "protocol":"tcp","port":1883,"tls":false},
                 "payloadFormat":"IEEE1609_2_SIGNED_UPER","aclRulesPath":"/prd/v3/providers/nmi/acl-rules"}
                """), providers.get(1));
        assertEquals("av", providers.get(2).get("key").asText());
    }

    @Test
    void disabledAndDeletedProvidersAreHidden() {
        admin.setEnabled("av", false, "admin");
        admin.deleteProvider("nmi", "admin");
        assertEquals(List.of("etx"), service.listProviders(USER).stream().map(MobileProviderResponse::getKey).toList());
        assertThrows(ProviderNotFoundException.class, () -> service.aclRules("av", USER));
        assertThrows(ProviderNotFoundException.class, () -> service.aclRules("nmi", USER));
    }

    @Test
    void credentialsPathAndRestEndpointsDependOnTheCallersRole() {
        credentials.set("av", "DEPOSITOR", mqtt("av-dep", "secret"), "admin");
        admin.upsertRestEndpoint("av", endpoint("tim", "/tims", List.of("GET"), List.of()), "admin");
        admin.upsertRestEndpoint("av", endpoint("deposit", "/deposits", List.of("POST"), List.of("DEPOSITOR")),
                "admin");

        MobileProviderResponse depositorView = av(service.listProviders(DEPOSITOR));
        assertEquals("/prd/v3/providers/av/credentials", depositorView.getCredentialsPath());
        assertEquals(List.of("deposit", "tim"), List.copyOf(depositorView.getRest().getEndpoints().keySet()));
        assertEquals("/prd/v3/providers/av/rest/deposit", depositorView.getRest().getEndpoints().get("deposit").getPath());
        assertEquals(List.of("POST"), depositorView.getRest().getEndpoints().get("deposit").getMethods());

        MobileProviderResponse userView = av(service.listProviders(USER));
        assertNull(userView.getCredentialsPath());
        assertEquals(List.of("tim"), List.copyOf(userView.getRest().getEndpoints().keySet()));
    }

    @Test
    void restEndpointsAreHiddenWithoutABaseUrl() {
        admin.upsertRestEndpoint("av", endpoint("tim", "/tims", List.of("GET"), List.of()), "admin");
        ProviderRequest noBaseUrl = avRequest();
        noBaseUrl.setRestBaseUrl(null);
        admin.upsertProvider(noBaseUrl, "admin");
        assertNull(av(service.listProviders(USER)).getRest());
    }

    @Test
    void avRulesResolveDefaultAgenciesLikeTheDesignExample() {
        @SuppressWarnings("unchecked")
        List<MobileAclRuleResponse> rules = (List<MobileAclRuleResponse>) service.aclRules("av", USER).block();

        assertEquals(1, rules.size());
        MobileAclRuleResponse rule = rules.get(0);
        assertEquals("av.mobile.default", rule.getName());
        assertEquals(99, rule.getSubscribeLimit());
        assertEquals(10, rule.getPublishRateLimit());
        assertEquals(new GeohashTopicSpec(), rule.getGeohash());
        assertEquals(List.of("PSM/unsigned/J2735/DDOT/@", "BSM/unsigned/J2735/DDOT/@"), rule.getPublish());
        assertEquals(List.of(
                "PSM/unsigned/J2735/DDOT|Raven/@",
                "BSM/unsigned/J2735/DDOT|Raven/@",
                "SDSM/unsigned/J2735/DDOT|Raven/@",
                "SPAT/unsigned/J2735/DDOT|Raven/@",
                "MAP/unsigned/J2735/DDOT|Raven/@",
                "TIM/unsigned/J2735/@"), rule.getSubscribe());
    }

    @Test
    void adminOverridesApplyImmediately() {
        admin.setVariable("av", "publishAgency", List.of("Raven"), "admin");
        @SuppressWarnings("unchecked")
        List<MobileAclRuleResponse> rules = (List<MobileAclRuleResponse>) service.aclRules("av", USER).block();
        assertEquals("PSM/unsigned/J2735/Raven/@", rules.get(0).getPublish().get(0));
    }

    @Test
    void nmiRulesAreServedAsStored() {
        @SuppressWarnings("unchecked")
        List<MobileAclRuleResponse> rules = (List<MobileAclRuleResponse>) service.aclRules("nmi", USER).block();
        assertEquals(List.of("v1/g32/@/20|32"), rules.get(0).getPublish());
        assertEquals(List.of("v1/g32/@/31|19|18|41"), rules.get(0).getSubscribe());
        assertEquals(36, rules.get(0).getSubscribeLimit());
    }

    @Test
    void roleScopedRulesOnlyReachThoseRoles() {
        AclRuleRequest depositorOnly = new AclRuleRequest();
        depositorOnly.setName("av.depositor");
        depositorOnly.setRoles(List.of("DEPOSITOR"));
        depositorOnly.setPublish(List.of("TIM/unsigned/J2735/@"));
        admin.upsertRule("av", depositorOnly, "admin");

        assertEquals(1, ((List<?>) service.aclRules("av", USER).block()).size());
        assertEquals(2, ((List<?>) service.aclRules("av", DEPOSITOR).block()).size());
    }

    @Test
    void ruleThatCanNoLongerBeResolvedIs503NotAPartialAnswer() {
        topicProperties.getTopicVariables().get("av").remove("subscribeAgency");
        ProviderMisconfiguredException error = assertThrows(ProviderMisconfiguredException.class,
                () -> service.aclRules("av", USER));
        assertEquals(503, error.getStatusCode().value());
        assertTrue(error.getReason().contains("av.mobile.default"));
    }

    @Test
    void ruleThatNoLongerFitsItsLimitAfterAnEnvironmentChangeIs503() {
        topicProperties.getTopicVariables().get("av").put("subscribeAgency", List.of("DDOT", "Raven", "VDOT"));
        assertThrows(ProviderMisconfiguredException.class, () -> service.aclRules("av", USER));
    }

    @Test
    void onlyEnabledEtxConnectionProvidersHaveRegistration() {
        assertEquals("etx", service.requireEtxProvider("etx").getProviderKey());
        assertThrows(ProviderNotFoundException.class, () -> service.requireEtxProvider("nmi"));
        assertThrows(ProviderNotFoundException.class, () -> service.requireEtxProvider("av"));
        assertThrows(ProviderNotFoundException.class, () -> service.requireEtxProvider("missing"));
        admin.setEnabled("etx", false, "admin");
        assertThrows(ProviderNotFoundException.class, () -> service.requireEtxProvider("etx"));
    }

    @Test
    void etxRulesComeFromThingspace() {
        List<Map<String, Object>> etxRules = List.of(Map.of("name", "etx.rule"));
        when(registrationApi.getDeviceRoles()).thenReturn(Mono.just(etxRules));
        assertEquals(etxRules, service.aclRules("etx", USER).block());
    }

    // ------------------------------------------------------------------ helpers

    private void seedLikeMigration010() {
        ProviderRequest etx = new ProviderRequest();
        etx.setKey("etx");
        etx.setDisplayName("ETX");
        etx.setType("ETX");
        etx.setPriority(0);
        etx.setConnectionSource(ConnectionSource.ETX_CONNECTION);
        etx.setMqttAuthType(MqttAuthType.ETX_CERT);
        etx.setPayloadFormat("GEO_ROUTED_PROTO_UNSIGNED_UPER");
        admin.upsertProvider(etx, "migration-010");

        ProviderRequest nmi = new ProviderRequest();
        nmi.setKey("nmi");
        nmi.setDisplayName("OmniTrust National Mobility Interchange");
        nmi.setType("NMI");
        nmi.setPriority(10);
        nmi.setMqttHost("mqtt.us.mobilityinterchange.com");
        nmi.setMqttProtocol("tcp");
        nmi.setMqttPort(1883);
        nmi.setPayloadFormat("IEEE1609_2_SIGNED_UPER");
        admin.upsertProvider(nmi, "migration-010");
        AclRuleRequest nmiRule = new AclRuleRequest();
        nmiRule.setName("nmi.mobile.default");
        nmiRule.setSubscribeLimit(36);
        nmiRule.setPublishRateLimit(10);
        nmiRule.setPublish(List.of("v1/g32/@/20|32"));
        nmiRule.setSubscribe(List.of("v1/g32/@/31|19|18|41"));
        admin.upsertRule("nmi", nmiRule, "migration-010");

        admin.upsertProvider(avRequest(), "migration-010");
        AclRuleRequest avRule = new AclRuleRequest();
        avRule.setName("av.mobile.default");
        avRule.setSubscribeLimit(99);
        avRule.setPublishRateLimit(10);
        avRule.setPublish(List.of("PSM/unsigned/J2735/{publishAgency}/@", "BSM/unsigned/J2735/{publishAgency}/@"));
        avRule.setSubscribe(List.of(
                "PSM/unsigned/J2735/{subscribeAgency}/@",
                "BSM/unsigned/J2735/{subscribeAgency}/@",
                "SDSM/unsigned/J2735/{subscribeAgency}/@",
                "SPAT/unsigned/J2735/{subscribeAgency}/@",
                "MAP/unsigned/J2735/{subscribeAgency}/@",
                "TIM/unsigned/J2735/@"));
        admin.upsertRule("av", avRule, "migration-010");
    }

    private static ProviderRequest avRequest() {
        ProviderRequest av = new ProviderRequest();
        av.setKey("av");
        av.setDisplayName("AV");
        av.setType("AV");
        av.setPriority(20);
        av.setMqttHost("v2x.aitoms.net");
        av.setMqttProtocol("tcp");
        av.setMqttPort(1883);
        av.setMqttAuthType(MqttAuthType.USERNAME_PASSWORD);
        av.setPayloadFormat("UNSIGNED_UPER");
        av.setRestBaseUrl("https://av.example.com/api");
        return av;
    }

    private static MobileProviderResponse av(List<MobileProviderResponse> providers) {
        return providers.stream().filter(provider -> provider.getKey().equals("av")).findFirst().orElseThrow();
    }

    private static CredentialRequest mqtt(String username, String password) {
        CredentialRequest request = new CredentialRequest();
        request.setMqttUsername(username);
        request.setMqttPassword(password);
        return request;
    }

    private static RestEndpointRequest endpoint(String name, String path, List<String> methods, List<String> roles) {
        RestEndpointRequest request = new RestEndpointRequest();
        request.setName(name);
        request.setPath(path);
        request.setAllowedMethods(methods);
        request.setRoles(roles);
        return request;
    }
}
