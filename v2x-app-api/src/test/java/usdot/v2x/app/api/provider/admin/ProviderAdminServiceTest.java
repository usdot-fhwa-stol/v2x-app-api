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
import usdot.v2x.app.api.models.dto.provider.MessageTopicRequest;
import usdot.v2x.app.api.models.dto.provider.MessageTopicResponse;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.dto.provider.TopicVariableResponse;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderAclRule;
import usdot.v2x.app.api.models.provider.MessageTopicDirection;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;
import usdot.v2x.app.api.models.provider.MqttVersion;
import usdot.v2x.app.api.models.provider.PayloadEncoding;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.provider.ProviderConfigurationConflictException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.repositories.provider.J2735MessageIdRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderMessageTopicRepository;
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
    @Autowired
    private MqttProviderMessageTopicRepository messageTopicRepository;
    @Autowired
    private J2735MessageIdRepository j2735MessageIdRepository;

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
                restEndpointRepository, messageTopicRepository, j2735MessageIdRepository, variables);
        seedMessageIds(entityManager);
    }

    /** Inserts the J2735 ids the tests use; migration 010 seeds all of them. */
    static void seedMessageIds(TestEntityManager entityManager) {
        Object[][] ids = { { "MAP", 18, "mapData" }, { "SPAT", 19, "signalPhaseAndTimingMessage" },
                { "BSM", 20, "basicSafetyMessage" }, { "RTCM", 28, "rtcmCorrections" },
                { "TIM", 31, "travelerInformation" }, { "PSM", 32, "personalSafetyMessage" },
                { "SDSM", 41, "sensorDataSharingMessage" } };
        for (Object[] id : ids) {
            entityManager.getEntityManager()
                    .createNativeQuery("INSERT INTO j2735_message_ids (code, message_id, asn1_name) VALUES (?, ?, ?)")
                    .setParameter(1, id[0]).setParameter(2, id[1]).setParameter(3, id[2])
                    .executeUpdate();
        }
    }

    // ---------------------------------------------------------------- providers

    @Test
    void createsProviderWithDefaults() {
        ProviderRequest request = avRequest();
        request.setEnabled(null);
        request.setConnectionSource(null);
        request.setTlsEnabled(null);
        request.setMqttProtocol("TCP");
        request.setRestBaseUrl("https://api.example.com/v1/");

        MqttProvider saved = service.upsertProvider(request, "admin");

        assertTrue(saved.getEnabled());
        assertEquals(ConnectionSource.STATIC, saved.getConnectionSource());
        assertFalse(saved.getTlsEnabled());
        assertEquals("tcp", saved.getMqttProtocol());
        assertEquals("https://api.example.com/v1", saved.getRestBaseUrl());
        assertEquals(MqttAuthType.NONE, saved.getMqttAuthType());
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

    // ----------------------------------------------------------- message topics

    @Test
    void messageTopicRoundTripsWithEncodingAndInheritedFormat() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", avRule(99), "admin");

        MessageTopicResponse saved = service.upsertMessageTopic("av", "subscribe", "map",
                messageTopic("MAP/unsigned/J2735/{subscribeAgency}/@", PayloadEncoding.HEX), "admin");
        service.upsertMessageTopic("av", "PUBLISH", "PSM",
                messageTopic("PSM/unsigned/J2735/{publishAgency}/@", null), "admin");

        assertEquals(MessageTopicDirection.SUBSCRIBE, saved.getDirection());
        assertEquals("MAP", saved.getMessageType());
        assertEquals(18, saved.getMessageId());
        assertEquals(PayloadEncoding.HEX, saved.getPayloadEncoding());
        assertNull(saved.getPayloadFormat());
        assertEquals(PayloadFormat.UNSIGNED_UPER, saved.getEffectivePayloadFormat());
        assertEquals("admin", saved.getCreatedBy());

        List<MessageTopicResponse> listed = service.listMessageTopics("av");
        assertEquals(List.of("PUBLISH PSM BINARY", "SUBSCRIBE MAP HEX"), listed.stream()
                .map(t -> t.getDirection() + " " + t.getMessageType() + " " + t.getPayloadEncoding()).toList());
        assertEquals("PSM/unsigned/J2735/{publishAgency}/@", listed.get(0).getTopic());

        MessageTopicRequest replace = messageTopic("MAP/unsigned/J2735/{subscribeAgency}/@", null);
        replace.setPayloadFormat(PayloadFormat.IEEE1609_2_SIGNED_UPER);
        MessageTopicResponse replaced = service.upsertMessageTopic("av", "SUBSCRIBE", "MAP", replace, "admin2");
        assertEquals(PayloadEncoding.BINARY, replaced.getPayloadEncoding());
        assertEquals(PayloadFormat.IEEE1609_2_SIGNED_UPER, replaced.getEffectivePayloadFormat());
        assertEquals("admin", replaced.getCreatedBy());
        assertEquals("admin2", replaced.getUpdatedBy());
        assertEquals(2, messageTopicRepository.count());
        assertEquals(PayloadFormat.IEEE1609_2_SIGNED_UPER, service.getMessageTopic("av", "SUBSCRIBE", "map").getPayloadFormat());
    }

    @Test
    void invalidMessageTopicsAreRejected() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", avRule(99), "admin");

        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "SUBSCRIBE", "XYZ",
                messageTopic("XYZ/unsigned/J2735/DDOT/@", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "BOTH", "MAP",
                messageTopic("MAP/unsigned/J2735/DDOT/@", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "SUBSCRIBE", "MAP",
                messageTopic(" ", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "PUBLISH", "PSM",
                messageTopic("PSM/unsigned/J2735/+/@", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "SUBSCRIBE", "MAP",
                messageTopic("MAP/unsigned/J2735/{region}/@", null), "admin"));

        IllegalArgumentException ambiguous = assertThrows(IllegalArgumentException.class,
                () -> service.upsertMessageTopic("av", "PUBLISH", "PSM",
                        messageTopic("PSM/unsigned/J2735/{subscribeAgency}/@", null), "admin"));
        assertTrue(ambiguous.getMessage().contains("single topic"), ambiguous.getMessage());

        IllegalArgumentException notAllowed = assertThrows(IllegalArgumentException.class,
                () -> service.upsertMessageTopic("av", "SUBSCRIBE", "RTCM",
                        messageTopic("RTCM/unsigned/J2735/{subscribeAgency}/@", null), "admin"));
        assertTrue(notAllowed.getMessage().contains("not allowed by any active ACL rule"), notAllowed.getMessage());

        // Subscribe topics may not ask for more than the rule allows (Raven is
        // not a publish agency).
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "PUBLISH", "PSM",
                messageTopic("PSM/unsigned/J2735/Raven/@", null), "admin"));
        assertEquals(0, messageTopicRepository.count());
    }

    @Test
    void messageTopicMustNameOneMessageOfAnAlternativeLevel() {
        ProviderRequest nmi = avRequest();
        nmi.setKey("nmi");
        service.upsertProvider(nmi, "admin");
        AclRuleRequest rule = avRule(36);
        rule.setName("nmi.mobile.default");
        rule.setPublish(List.of("v1/g32/@/20|32"));
        rule.setSubscribe(List.of("v1/g32/@/31|19|18|41"));
        service.upsertRule("nmi", rule, "admin");

        service.upsertMessageTopic("nmi", "PUBLISH", "PSM", messageTopic("v1/g32/@/32", null), "admin");
        service.upsertMessageTopic("nmi", "SUBSCRIBE", "TIM", messageTopic("v1/g32/@/31", null), "admin");
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("nmi", "PUBLISH", "BSM",
                messageTopic("v1/g32/@/20|32", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("nmi", "PUBLISH", "TIM",
                messageTopic("v1/g32/@/31", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("nmi", "SUBSCRIBE", "MAP",
                messageTopic("v1/g32/+/18", null), "admin"));
    }

    @Test
    void ruleChangesThatWouldStrandAMessageTopicAreRejected() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", avRule(99), "admin");
        service.upsertMessageTopic("av", "SUBSCRIBE", "MAP",
                messageTopic("MAP/unsigned/J2735/{subscribeAgency}/@", null), "admin");

        AclRuleRequest withoutMap = avRule(null);
        withoutMap.setSubscribe(AV_SUBSCRIBE.stream().filter(topic -> !topic.startsWith("MAP")).toList());
        ProviderConfigurationConflictException narrowed = assertThrows(ProviderConfigurationConflictException.class,
                () -> service.upsertRule("av", withoutMap, "admin"));
        assertTrue(narrowed.getMessage().contains("SUBSCRIBE MAP"), narrowed.getMessage());

        assertThrows(ProviderConfigurationConflictException.class,
                () -> service.deleteRule("av", "av.mobile.default", "admin"));

        // A second rule that also allows MAP makes the first one removable.
        AclRuleRequest mapOnly = avRule(null);
        mapOnly.setName("av.map");
        mapOnly.setPublish(List.of());
        mapOnly.setSubscribe(List.of("MAP/unsigned/J2735/+/@"));
        service.upsertRule("av", mapOnly, "admin");
        service.deleteRule("av", "av.mobile.default", "admin");

        service.deleteMessageTopic("av", "SUBSCRIBE", "MAP", "admin");
        service.deleteRule("av", "av.map", "admin");
        assertThrows(ProviderNotFoundException.class,
                () -> service.deleteMessageTopic("av", "SUBSCRIBE", "MAP", "admin"));
        assertThrows(ProviderNotFoundException.class, () -> service.getMessageTopic("av", "SUBSCRIBE", "MAP"));
    }

    @Test
    void variableChangeThatMakesAPublishTopicAmbiguousIsRejected() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", avRule(99), "admin");
        service.upsertMessageTopic("av", "PUBLISH", "PSM",
                messageTopic("PSM/unsigned/J2735/{publishAgency}/@", null), "admin");

        ProviderConfigurationConflictException error = assertThrows(ProviderConfigurationConflictException.class,
                () -> service.setVariable("av", "publishAgency", List.of("DDOT", "Raven"), "admin"));
        assertTrue(error.getMessage().contains("PUBLISH PSM"), error.getMessage());

        service.setVariable("av", "publishAgency", List.of("Raven"), "admin");
    }

    @Test
    void etxMessageTopicsAreOnlySyntaxChecked() {
        ProviderRequest etx = avRequest();
        etx.setKey("etx");
        etx.setConnectionSource(ConnectionSource.ETX_CONNECTION);
        etx.setMqttHost(null);
        etx.setPayloadFormat(PayloadFormat.GEO_ROUTED_PROTO_UNSIGNED_UPER);
        service.upsertProvider(etx, "admin");

        MessageTopicResponse saved = service.upsertMessageTopic("etx", "SUBSCRIBE", "TIM",
                messageTopic("vzimp/1/GeoRelevance/+/+/Public/j2735/TIM/#", null), "admin");
        assertEquals(PayloadFormat.GEO_ROUTED_PROTO_UNSIGNED_UPER, saved.getEffectivePayloadFormat());
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("etx", "PUBLISH", "BSM",
                messageTopic("vzimp/1/BSM|PSM/@", null), "admin"));
    }

    @Test
    void switchingToStaticRequiresRemovingEtxPlaceholders() {
        service.upsertProvider(etxRequest(), "admin");
        service.upsertMessageTopic("etx", "PUBLISH", "BSM", messageTopic("BSM/${clientType}", null), "admin");
        service.upsertProvider(etxRequest(), "admin");
        ProviderRequest changed = avRequest();
        changed.setKey("etx");
        assertThrows(ProviderConfigurationConflictException.class, () -> service.upsertProvider(changed, "admin"));
    }

    @Test
    void clientPlaceholdersAreRestrictedToEtxPublishTopics() {
        service.upsertProvider(etxRequest(), "admin");
        service.upsertProvider(avRequest(), "admin");
        for (String level : List.of("${clientType}", "${clientSubtype}")) {
            MessageTopicRequest request = messageTopic("BSM/" + level, null);
            assertThrows(IllegalArgumentException.class,
                    () -> service.upsertMessageTopic("etx", "SUBSCRIBE", "BSM", request, "admin"));
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> service.upsertMessageTopic("av", "PUBLISH", "BSM", request, "admin"));
            assertTrue(error.getMessage().contains("ETX_CONNECTION"), error.getMessage());
        }
        for (String level : List.of("${unknown}", "${senderId}", "prefix${clientType}", "${clientSubtype}|other")) {
            assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("etx", "PUBLISH", "BSM",
                    messageTopic("BSM/" + level, null), "admin"));
        }
    }

    // ------------------------------------------------- MQTT version and retain

    @Test
    void providerVersionDefaultsToV311() {
        assertEquals(MqttVersion.V3_1_1, service.upsertProvider(avRequest(), "admin").getMqttVersion());
        assertEquals(MqttVersion.V5, service.upsertProvider(avV5Request(), "admin").getMqttVersion());
    }

    @Test
    void etxProvidersCantBeV5() {
        ProviderRequest etx = etxRequest();
        etx.setMqttVersion(MqttVersion.V5);
        assertThrows(IllegalArgumentException.class, () -> service.upsertProvider(etx, "admin"));
        assertEquals(MqttVersion.V3_1_1, service.upsertProvider(etxRequest(), "admin").getMqttVersion());
    }

    @Test
    void savesRetainedTimPublishTopicOnV5Provider() {
        seedAvWithTimPublishRule();

        MessageTopicResponse saved = service.upsertMessageTopic("av", "PUBLISH", "TIM",
                retainedTim(1, true, 86400), "admin");

        assertEquals(1, saved.getQos());
        assertTrue(saved.getRetain());
        assertEquals(86400, saved.getMessageExpirySeconds());
        MessageTopicResponse read = service.getMessageTopic("av", "PUBLISH", "TIM");
        assertEquals(1, read.getQos());
        assertTrue(read.getRetain());
        assertEquals(86400, read.getMessageExpirySeconds());
    }

    @Test
    void messageTopicSettingsDefaultToQos0NoRetainNoExpiry() {
        seedAvWithTimPublishRule();
        MessageTopicResponse saved = service.upsertMessageTopic("av", "PUBLISH", "TIM",
                messageTopic("TIM/unsigned/J2735/@", null), "admin");
        assertEquals(0, saved.getQos());
        assertFalse(saved.getRetain());
        assertNull(saved.getMessageExpirySeconds());
    }

    @Test
    void invalidPublishSettingsAreRejected() {
        seedAvWithTimPublishRule();
        for (int qos : new int[] { -1, 3 }) {
            assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "PUBLISH", "TIM",
                    retainedTim(qos, false, null), "admin"));
        }
        for (int expiry : new int[] { 0, -5 }) {
            assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "PUBLISH", "TIM",
                    retainedTim(0, true, expiry), "admin"));
        }
        // A retained topic must expire.
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "PUBLISH", "TIM",
                retainedTim(1, true, null), "admin"));
        // Retain and expiry are publish settings.
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "SUBSCRIBE", "TIM",
                retainedTim(1, true, 60), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "SUBSCRIBE", "TIM",
                retainedTim(1, false, 60), "admin"));
        // QoS applies to subscriptions too.
        assertEquals(2, service.upsertMessageTopic("av", "SUBSCRIBE", "TIM", retainedTim(2, false, null), "admin")
                .getQos());
    }

    @Test
    void retainRequiresV5Provider() {
        service.upsertProvider(avRequest(), "admin");
        service.upsertRule("av", timPublishRule(), "admin");

        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "PUBLISH", "TIM",
                retainedTim(1, true, 3600), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("av", "PUBLISH", "TIM",
                retainedTim(1, false, 3600), "admin"));
        // QoS alone works on 3.1.1.
        assertEquals(1, service.upsertMessageTopic("av", "PUBLISH", "TIM", retainedTim(1, false, null), "admin")
                .getQos());
    }

    @Test
    void etxProvidersCantHaveRetainedTopics() {
        service.upsertProvider(etxRequest(), "admin");
        assertThrows(IllegalArgumentException.class, () -> service.upsertMessageTopic("etx", "PUBLISH", "TIM",
                retainedTim(1, true, 3600, "vzimp/1/TIM/@"), "admin"));
    }

    @Test
    void switchingToV311WithRetainedTopicsIsAConflict() {
        seedAvWithTimPublishRule();
        service.upsertMessageTopic("av", "PUBLISH", "TIM", retainedTim(1, true, 3600), "admin");

        ProviderConfigurationConflictException conflict = assertThrows(ProviderConfigurationConflictException.class,
                () -> service.upsertProvider(avRequest(), "admin"));
        assertTrue(conflict.getReason().contains("PUBLISH TIM"), conflict.getReason());
        assertEquals(MqttVersion.V5, service.getProvider("av").getMqttVersion());

        // Switching to ETX_CONNECTION forces 3.1.1, so it is a conflict too.
        ProviderRequest toEtx = avRequest();
        toEtx.setConnectionSource(ConnectionSource.ETX_CONNECTION);
        assertThrows(ProviderConfigurationConflictException.class, () -> service.upsertProvider(toEtx, "admin"));

        // Once the topic no longer needs MQTT 5, the switch is allowed.
        service.upsertMessageTopic("av", "PUBLISH", "TIM", retainedTim(1, false, null), "admin");
        assertEquals(MqttVersion.V3_1_1, service.upsertProvider(avRequest(), "admin").getMqttVersion());
    }

    private void seedAvWithTimPublishRule() {
        service.upsertProvider(avV5Request(), "admin");
        service.upsertRule("av", timPublishRule(), "admin");
    }

    private static AclRuleRequest timPublishRule() {
        AclRuleRequest request = new AclRuleRequest();
        request.setName("av.depositor");
        request.setPublish(List.of("TIM/unsigned/J2735/@"));
        request.setSubscribe(List.of("TIM/unsigned/J2735/@"));
        return request;
    }

    private static MessageTopicRequest retainedTim(int qos, boolean retain, Integer expirySeconds) {
        return retainedTim(qos, retain, expirySeconds, "TIM/unsigned/J2735/@");
    }

    private static MessageTopicRequest retainedTim(int qos, boolean retain, Integer expirySeconds, String topic) {
        MessageTopicRequest request = messageTopic(topic, null);
        request.setQos(qos);
        request.setRetain(retain);
        request.setMessageExpirySeconds(expirySeconds);
        return request;
    }

    private static ProviderRequest avV5Request() {
        ProviderRequest request = avRequest();
        request.setMqttVersion(MqttVersion.V5);
        return request;
    }

    private static ProviderRequest etxRequest() {
        ProviderRequest etx = avRequest();
        etx.setKey("etx");
        etx.setConnectionSource(ConnectionSource.ETX_CONNECTION);
        etx.setMqttHost(null);
        etx.setPayloadFormat(PayloadFormat.GEO_ROUTED_PROTO_UNSIGNED_UPER);
        return etx;
    }

    // ------------------------------------------------------------------ helpers

    private static MessageTopicRequest messageTopic(String topic, PayloadEncoding encoding) {
        MessageTopicRequest request = new MessageTopicRequest();
        request.setTopic(topic);
        request.setPayloadEncoding(encoding);
        return request;
    }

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
        request.setEnabled(true);
        request.setConnectionSource(ConnectionSource.STATIC);
        request.setMqttHost("v2x.aitoms.net");
        request.setMqttProtocol("tcp");
        request.setMqttPort(1883);
        request.setPayloadFormat(PayloadFormat.UNSIGNED_UPER);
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
