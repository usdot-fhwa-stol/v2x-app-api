package usdot.v2x.app.api.provider.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import usdot.v2x.app.api.config.provider.MqttTopicProperties;
import usdot.v2x.app.api.models.dto.provider.AclRuleRequest;
import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.dto.provider.TopicVariableResponse;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderAclRule;
import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;
import usdot.v2x.app.api.provider.ProviderConfigurationConflictException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderTopicVariableRepository;

@DataJpaTest
@ActiveProfiles("test")
class ProviderAdminServiceTest {

    private static final List<String> AV_PUBLISH = List.of(
            "PSM/unsigned/J2735/{publishAgency}/@",
            "BSM/unsigned/J2735/{publishAgency}/@");
    private static final List<String> AV_SUBSCRIBE = List.of(
            "PSM/unsigned/J2735/{subscribeAgency}/@",
            "BSM/unsigned/J2735/{subscribeAgency}/@",
            "SDSM/unsigned/J2735/{subscribeAgency}/@",
            "SPAT/unsigned/J2735/{subscribeAgency}/@",
            "MAP/unsigned/J2735/{subscribeAgency}/@",
            "TIM/unsigned/J2735/@");

    @Autowired
    private TestEntityManager entityManager;
    @Autowired
    private MqttProviderRepository providerRepository;
    @Autowired
    private MqttProviderAclRuleRepository aclRuleRepository;
    @Autowired
    private MqttProviderTopicVariableRepository topicVariableRepository;
    @Autowired
    private MqttProviderRestEndpointRepository restEndpointRepository;

    private ProviderAdminService service;

    @BeforeEach
    void setUp() {
        MqttTopicProperties properties = new MqttTopicProperties();
        Map<String, List<String>> av = new LinkedHashMap<>();
        av.put("publishAgency", List.of("DDOT"));
        av.put("subscribeAgency", List.of("DDOT", "Raven"));
        properties.getTopicVariables().put("av", av);
        TopicVariableService variables = new TopicVariableService(properties, topicVariableRepository);
        service = new ProviderAdminService(providerRepository, aclRuleRepository, topicVariableRepository,
                restEndpointRepository, variables);
    }

    // ---------------------------------------------------------------- providers

    @Test
    void createsProviderWithDefaults() {
        ProviderRequest request = avRequest();
        request.setPriority(null);
        request.setEnabled(null);
        request.setConnectionSource(null);
        request.setTlsEnabled(null);
        request.setMqttProtocol("TCP");
        request.setRestBaseUrl("https://api.example.com/v1/");

        MqttProvider saved = service.upsertProvider(request, "admin");

        assertEquals(100, saved.getPriority());
        assertTrue(saved.getEnabled());
        assertEquals(ConnectionSource.STATIC, saved.getConnectionSource());
        assertFalse(saved.getTlsEnabled());
        assertEquals("tcp", saved.getMqttProtocol());
        assertEquals("https://api.example.com/v1", saved.getRestBaseUrl());
        assertEquals("admin", saved.getCreatedBy());
    }

    @Test
    void rejectsInvalidProviders() {
        ProviderRequest badKey = avRequest();
        badKey.setKey("AV");
        assertThrows(IllegalArgumentException.class, () -> service.upsertProvider(badKey, "admin"));

        ProviderRequest noHost = avRequest();
        noHost.setMqttHost(null);
        assertThrows(IllegalArgumentException.class, () -> service.upsertProvider(noHost, "admin"));

        ProviderRequest badProtocol = avRequest();
        badProtocol.setMqttProtocol("http");
        assertThrows(IllegalArgumentException.class, () -> service.upsertProvider(badProtocol, "admin"));

        for (String url : List.of("ftp://api.example.com", "https://api.example.com/v1?x=1",
                "https://user:pw@api.example.com", "not a url")) {
            ProviderRequest badUrl = avRequest();
            badUrl.setRestBaseUrl(url);
            assertThrows(IllegalArgumentException.class, () -> service.upsertProvider(badUrl, "admin"), url);
        }
    }

    @Test
    void disabledStaticProviderMayOmitConnectionButCannotBeEnabledWithoutIt() {
        ProviderRequest request = avRequest();
        request.setEnabled(false);
        request.setMqttHost(null);
        service.upsertProvider(request, "admin");

        assertThrows(IllegalArgumentException.class, () -> service.setEnabled("av", true, "admin"));
    }

    @Test
    void deleteSoftDeletesAndUpsertReactivates() {
        service.upsertProvider(avRequest(), "admin");
        service.deleteProvider("av", "admin");

        assertTrue(service.listProviders().isEmpty());
        assertThrows(ProviderNotFoundException.class, () -> service.getProvider("av"));
        assertFalse(providerRepository.findByProviderKey("av").orElseThrow().getIsActive());

        service.upsertProvider(avRequest(), "admin2");
        MqttProvider reactivated = service.getProvider("av");
        assertTrue(reactivated.getIsActive());
        assertEquals("admin2", reactivated.getUpdatedBy());
        assertEquals(1, providerRepository.count());
    }

    @Test
    void enableAndDisable() {
        service.upsertProvider(avRequest(), "admin");
        assertFalse(service.setEnabled("av", false, "admin").getEnabled());
        assertTrue(service.setEnabled("av", true, "admin").getEnabled());
        assertThrows(ProviderNotFoundException.class, () -> service.setEnabled("missing", true, "admin"));
    }

    // ---------------------------------------------------------------- ACL rules

    @Test
    void avDefaultRuleFitsLimitOf99AndRoundTripsInOrder() {
        service.upsertProvider(avRequest(), "admin");
        AclRuleRequest request = avRule(99);
        request.setRoles(List.of("depositor", "USER"));

        service.upsertRule("av", request, "admin");
        entityManager.flush();
        entityManager.clear();

        MqttProviderAclRule rule = service.listRules("av").get(0);
        assertEquals(AV_PUBLISH, rule.getPublishTopics());
        assertEquals(AV_SUBSCRIBE, rule.getSubscribeTopics());
        assertEquals("USER,DEPOSITOR", rule.getRoles());
        assertEquals(new GeohashTopicSpec(), rule.geohashSpec());
    }

    @Test
    void ruleOverItsLimitWithResolvedVariablesIsRejected() {
        service.upsertProvider(avRequest(), "admin");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.upsertRule("av", avRule(98), "admin"));
        assertTrue(error.getMessage().contains("99"), error.getMessage());
    }

    @Test
    void ruleUsingUnknownVariableIsRejected() {
        service.upsertProvider(avRequest(), "admin");
        AclRuleRequest request = avRule(null);
        request.setSubscribe(List.of("MAP/unsigned/J2735/{region}/@"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertRule("av", request, "admin"));
    }

    @Test
    void ruleWithInvalidGeohashSettingsIsRejected() {
        service.upsertProvider(avRequest(), "admin");
        AclRuleRequest request = avRule(null);
        GeohashTopicSpec spec = new GeohashTopicSpec();
        spec.setSubscribeGridRadius(3);
        request.setGeohash(spec);
        assertThrows(IllegalArgumentException.class, () -> service.upsertRule("av", request, "admin"));
    }

    @Test
    void etxConnectionProviderTakesNoRules() {
        ProviderRequest etx = avRequest();
        etx.setKey("etx");
        etx.setConnectionSource(ConnectionSource.ETX_CONNECTION);
        etx.setMqttHost(null);
        service.upsertProvider(etx, "admin");

        assertThrows(IllegalArgumentException.class, () -> service.upsertRule("etx", avRule(null), "admin"));
    }

    @Test
    void deleteRuleSoftDeletesAndUpsertReactivates() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", avRule(99), "admin");
        service.deleteRule("av", "av.mobile.default", "admin");
        assertTrue(service.listRules("av").isEmpty());
        assertThrows(ProviderNotFoundException.class, () -> service.deleteRule("av", "av.mobile.default", "admin"));

        service.upsertRule("av", avRule(99), "admin");
        assertEquals(1, service.listRules("av").size());
        assertEquals(1, aclRuleRepository.count());
    }

    // ---------------------------------------------------------- topic variables

    @Test
    void listsEnvironmentDefaults() {
        service.upsertProvider(avRequest(), "admin");
        List<TopicVariableResponse> variables = service.listVariables("av");
        assertEquals(List.of(
                new TopicVariableResponse("publishAgency", List.of("DDOT"), TopicVariableResponse.Source.DEFAULT,
                        List.of("DDOT")),
                new TopicVariableResponse("subscribeAgency", List.of("DDOT", "Raven"),
                        TopicVariableResponse.Source.DEFAULT, List.of("DDOT", "Raven"))),
                variables);
    }

    @Test
    void overrideReplacesDefaultAndDeleteRevertsIt() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", avRule(99), "admin");

        TopicVariableResponse set = service.setVariable("av", "subscribeAgency", List.of("Raven"), "admin");
        assertEquals(List.of("Raven"), set.getValues());
        assertEquals(TopicVariableResponse.Source.OVERRIDE, set.getSource());
        assertEquals(List.of("DDOT", "Raven"), set.getDefaultValues());

        service.setVariable("av", "subscribeAgency", List.of("DDOT", "Raven"), "admin");
        assertEquals(List.of("DDOT", "Raven"), service.getVariable("av", "subscribeAgency").getValues());
        assertEquals(2, topicVariableRepository.count());

        service.deleteVariable("av", "subscribeAgency", "admin");
        assertEquals(TopicVariableResponse.Source.DEFAULT, service.getVariable("av", "subscribeAgency").getSource());
        assertThrows(ProviderNotFoundException.class,
                () -> service.deleteVariable("av", "subscribeAgency", "admin"));
    }

    @Test
    void variableChangeThatPushesRulePastLimitIsRejected() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", avRule(99), "admin");

        ProviderConfigurationConflictException error = assertThrows(ProviderConfigurationConflictException.class,
                () -> service.setVariable("av", "subscribeAgency", List.of("DDOT", "Raven", "VDOT"), "admin"));
        assertTrue(error.getReason().contains("av.mobile.default"), error.getReason());
        assertEquals(0, topicVariableRepository.count());
    }

    @Test
    void invalidVariableValuesAreRejected() {
        service.upsertProvider(avRequest(), "admin");
        assertThrows(IllegalArgumentException.class,
                () -> service.setVariable("av", "subscribeAgency", List.of(), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.setVariable("av", "subscribeAgency", List.of("DDOT", "DDOT"), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.setVariable("av", "subscribeAgency", List.of("DDOT/Raven"), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.setVariable("av", "1bad", List.of("DDOT"), "admin"));
    }

    @Test
    void overrideWithoutDefaultCannotBeRemovedWhileARuleUsesIt() {
        ProviderRequest nmi = avRequest();
        nmi.setKey("nmi");
        service.upsertProvider(nmi, "admin");
        service.setVariable("nmi", "region", List.of("east"), "admin");
        AclRuleRequest rule = avRule(null);
        rule.setPublish(List.of());
        rule.setSubscribe(List.of("v1/{region}/@/31"));
        service.upsertRule("nmi", rule, "admin");

        assertThrows(ProviderConfigurationConflictException.class,
                () -> service.deleteVariable("nmi", "region", "admin"));

        service.deleteRule("nmi", rule.getName(), "admin");
        service.deleteVariable("nmi", "region", "admin");
        assertThrows(ProviderNotFoundException.class, () -> service.getVariable("nmi", "region"));
    }

    // ----------------------------------------------------------- REST endpoints

    @Test
    void restEndpointUpsertNormalizesMethodsAndRoles() {
        service.upsertProvider(avRequest(), "admin");
        RestEndpointRequest request = new RestEndpointRequest();
        request.setName("tim");
        request.setPath("/tims");
        request.setAllowedMethods(List.of("post", "GET"));
        request.setRoles(List.of("ADMIN", "depositor"));

        MqttProviderRestEndpoint saved = service.upsertRestEndpoint("av", request, "admin");
        assertEquals("GET,POST", saved.getAllowedMethods());
        assertEquals("DEPOSITOR,ADMIN", saved.getRoles());

        request.setAllowedMethods(null);
        request.setRoles(null);
        MqttProviderRestEndpoint replaced = service.upsertRestEndpoint("av", request, "admin");
        assertEquals("GET", replaced.getAllowedMethods());
        assertNull(replaced.getRoles());
        assertEquals(1, service.listRestEndpoints("av").size());

        service.deleteRestEndpoint("av", "tim", "admin");
        assertTrue(service.listRestEndpoints("av").isEmpty());
        assertThrows(ProviderNotFoundException.class, () -> service.deleteRestEndpoint("av", "tim", "admin"));
    }

    @Test
    void restEndpointRejectsUnsafePathsMethodsAndRoles() {
        service.upsertProvider(avRequest(), "admin");
        for (String path : List.of("tims", "/a/../b", "/a/./b", "/a?b=1", "/a#b", "//evil.example.com/x",
                "/a%2e%2e", "/a b", "/a\\b")) {
            RestEndpointRequest request = endpoint(path);
            assertThrows(IllegalArgumentException.class, () -> service.upsertRestEndpoint("av", request, "admin"),
                    path);
        }
        RestEndpointRequest badMethod = endpoint("/tims");
        badMethod.setAllowedMethods(List.of("TRACE"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertRestEndpoint("av", badMethod, "admin"));

        RestEndpointRequest badRole = endpoint("/tims");
        badRole.setRoles(List.of("OWNER"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertRestEndpoint("av", badRole, "admin"));

        RestEndpointRequest badName = endpoint("/tims");
        badName.setName("TIM");
        assertThrows(IllegalArgumentException.class, () -> service.upsertRestEndpoint("av", badName, "admin"));
    }

    // ------------------------------------------------------------------ helpers

    private static RestEndpointRequest endpoint(String path) {
        RestEndpointRequest request = new RestEndpointRequest();
        request.setName("tim");
        request.setPath(path);
        return request;
    }

    private static ProviderRequest avRequest() {
        ProviderRequest request = new ProviderRequest();
        request.setKey("av");
        request.setDisplayName("AV");
        request.setType("AV");
        request.setPriority(20);
        request.setEnabled(true);
        request.setConnectionSource(ConnectionSource.STATIC);
        request.setMqttHost("v2x.aitoms.net");
        request.setMqttProtocol("tcp");
        request.setMqttPort(1883);
        request.setPayloadFormat("UNSIGNED_UPER");
        return request;
    }

    private static AclRuleRequest avRule(Integer subscribeLimit) {
        AclRuleRequest request = new AclRuleRequest();
        request.setName("av.mobile.default");
        request.setSubscribeLimit(subscribeLimit);
        request.setPublishRateLimit(10);
        request.setPublish(AV_PUBLISH);
        request.setSubscribe(AV_SUBSCRIBE);
        return request;
    }
}
