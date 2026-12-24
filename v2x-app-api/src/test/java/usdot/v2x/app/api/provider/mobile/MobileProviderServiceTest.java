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
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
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
import usdot.v2x.app.api.models.dto.provider.MessageTopicRequest;
import usdot.v2x.app.api.models.dto.provider.MobileAclRuleResponse;
import usdot.v2x.app.api.models.dto.provider.MobileMessageTopicsResponse;
import usdot.v2x.app.api.models.dto.provider.MobileProviderResponse;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.MqttVersion;
import usdot.v2x.app.api.models.provider.PayloadEncoding;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.ProviderMisconfiguredException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.provider.admin.ProviderAdminService;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialAudit;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialService;
import usdot.v2x.app.api.repositories.provider.J2735MessageIdRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderCredentialRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderMessageTopicRepository;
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
    @Autowired
    private MqttProviderMessageTopicRepository messageTopicRepository;
    @Autowired
    private J2735MessageIdRepository j2735MessageIdRepository;
    @Autowired
    private TestEntityManager entityManager;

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
                restEndpointRepository, messageTopicRepository, j2735MessageIdRepository, variables);
        CryptoProperties crypto = new CryptoProperties();
        crypto.setEncryptionKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
        credentials = new ProviderCredentialService(credentialRepository, providerRepository, admin,
                new AesGcmEncryptor(crypto), mock(ProviderCredentialAudit.class));
        registrationApi = mock(RegistrationApi.class);
        service = new MobileProviderService(providerRepository, aclRuleRepository, restEndpointRepository,
                messageTopicRepository, j2735MessageIdRepository, variables, credentials, registrationApi,
                new EtxProperties());
        seedLikeMigration010();
    }

    @Test
    void listsEnabledProvidersInKeyOrderLikeTheDesignExample() throws Exception {
        JsonNode providers = new ObjectMapper().valueToTree(service.listProviders(USER, false));

        assertEquals(3, providers.size());
        assertEquals(new ObjectMapper().readTree("""
                {"key":"etx","type":"ETX","displayName":"ETX","enabled":true,
                 "mqtt":{"connectionSource":"ETX_CONNECTION","authType":"CLIENT_CERT"},
                 "payloadFormat":"GEO_ROUTED_PROTO_UNSIGNED_UPER","aclRulesPath":"/prd/v3/providers/etx/acl-rules",
                 "messageTopicsPath":"/prd/v3/providers/etx/message-topics",
                 "registrationPath":"/prd/v3/providers/etx/registration","connectionPath":"/prd/v3/providers/etx/connection"}
                """), providers.get(1));
        assertEquals(new ObjectMapper().readTree("""
                {"key":"nmi","type":"NMI","displayName":"OmniTrust National Mobility Interchange","enabled":true,
                 "mqtt":{"connectionSource":"STATIC","host":"mqtt.us.mobilityinterchange.com",
                 "protocol":"tcp","port":1883,"tls":false,"authType":"NONE"},
                 "payloadFormat":"IEEE1609_2_SIGNED_UPER","aclRulesPath":"/prd/v3/providers/nmi/acl-rules",
                 "messageTopicsPath":"/prd/v3/providers/nmi/message-topics"}
                """), providers.get(2));
        assertEquals("av", providers.get(0).get("key").asText());
    }

    @Test
    void disabledAndDeletedProvidersAreHidden() {
        admin.setEnabled("av", false, "admin");
        admin.deleteProvider("nmi", "admin");
        assertEquals(List.of("etx"), service.listProviders(USER, false).stream().map(MobileProviderResponse::getKey).toList());
        assertThrows(ProviderNotFoundException.class, () -> service.aclRules("av", USER));
        assertThrows(ProviderNotFoundException.class, () -> service.aclRules("nmi", USER));
    }

    @Test
    void credentialsPathAndRestEndpointsDependOnTheCallersRole() {
        credentials.set("av", "DEPOSITOR", mqtt("av-dep", "secret"), "admin");
        admin.upsertRestEndpoint("av", endpoint("tim", "/tims", List.of("GET"), List.of()), "admin");
        admin.upsertRestEndpoint("av", endpoint("deposit", "/deposits", List.of("POST"), List.of("DEPOSITOR")),
                "admin");

        MobileProviderResponse depositorView = av(service.listProviders(DEPOSITOR, false));
        assertEquals("/prd/v3/providers/av/credentials", depositorView.getCredentialsPath());
        assertEquals(List.of("deposit", "tim"), List.copyOf(depositorView.getRest().getEndpoints().keySet()));
        assertEquals("/prd/v3/providers/av/rest/deposit", depositorView.getRest().getEndpoints().get("deposit").getPath());
        assertEquals(List.of("POST"), depositorView.getRest().getEndpoints().get("deposit").getMethods());

        MobileProviderResponse userView = av(service.listProviders(USER, false));
        assertNull(userView.getCredentialsPath());
        assertEquals(List.of("tim"), List.copyOf(userView.getRest().getEndpoints().keySet()));
    }

    @Test
    void tokenPathIsOnlyForKeycloakJwtProvidersAndCallersWithABrokerRole() {
        // Left over from before the switch: never offered for KEYCLOAK_JWT.
        credentials.set("av", "USER", mqtt("av-user", "secret"), "admin");
        assertNull(av(service.listProviders(USER, true)).getTokenPath());

        ProviderRequest keycloakJwt = avRequest();
        keycloakJwt.setMqttAuthType(MqttAuthType.KEYCLOAK_JWT);
        admin.upsertProvider(keycloakJwt, "admin");

        MobileProviderResponse withRole = av(service.listProviders(USER, true));
        assertEquals("/prd/v3/broker/token", withRole.getTokenPath());
        assertNull(withRole.getCredentialsPath());
        MobileProviderResponse withoutRole = av(service.listProviders(USER, false));
        assertNull(withoutRole.getTokenPath());
        assertNull(withoutRole.getCredentialsPath());
    }

    @Test
    void restEndpointsAreHiddenWithoutABaseUrl() {
        admin.upsertRestEndpoint("av", endpoint("tim", "/tims", List.of("GET"), List.of()), "admin");
        ProviderRequest noBaseUrl = avRequest();
        noBaseUrl.setRestBaseUrl(null);
        admin.upsertProvider(noBaseUrl, "admin");
        assertNull(av(service.listProviders(USER, false)).getRest());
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
                "PSM/unsigned/J2735/DDOT|Raven/+",
                "BSM/unsigned/J2735/DDOT|Raven/+",
                "SDSM/unsigned/J2735/DDOT|Raven/+",
                "SPAT/unsigned/J2735/DDOT|Raven/+",
                "MAP/unsigned/J2735/DDOT|Raven/+",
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
        // 5 agency topics ending in + plus TIM's 9 cells: 19 agencies is 5 x 19 + 9 = 104 > 99.
        List<String> agencies = IntStream.rangeClosed(1, 19).mapToObj(i -> "AGENCY" + i).toList();
        topicProperties.getTopicVariables().get("av").put("subscribeAgency", agencies);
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

    // ----------------------------------------------------------- message topics

    @Test
    void avMessageTopicsResolveAgenciesAndCarryTheEncodingLikeTheDesignExample() throws Exception {
        MessageTopicRequest hex = messageTopic("MAP/unsigned/J2735/{subscribeAgency}/+");
        hex.setPayloadEncoding(PayloadEncoding.HEX);
        admin.upsertMessageTopic("av", "SUBSCRIBE", "MAP", hex, "admin");

        JsonNode topics = new ObjectMapper().valueToTree(service.messageTopics("av", USER));

        assertEquals(new ObjectMapper().readTree("""
                {"provider":"av",
                 "publish":[
                  {"messageType":"BSM","messageId":20,"topic":"BSM/unsigned/J2735/DDOT/@",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY",
                   "geohash":{"symbol":"@","levels":7,"publishPrecision":7,"subscribePrecision":7,"subscribeGridRadius":1}},
                  {"messageType":"PSM","messageId":32,"topic":"PSM/unsigned/J2735/DDOT/@",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY",
                   "geohash":{"symbol":"@","levels":7,"publishPrecision":7,"subscribePrecision":7,"subscribeGridRadius":1}}],
                 "subscribe":[
                  {"messageType":"BSM","messageId":20,"topic":"BSM/unsigned/J2735/DDOT|Raven/+",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY"},
                  {"messageType":"MAP","messageId":18,"topic":"MAP/unsigned/J2735/DDOT|Raven/+",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"HEX"},
                  {"messageType":"PSM","messageId":32,"topic":"PSM/unsigned/J2735/DDOT|Raven/+",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY"},
                  {"messageType":"SDSM","messageId":41,"topic":"SDSM/unsigned/J2735/DDOT|Raven/+",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY"},
                  {"messageType":"SPAT","messageId":19,"topic":"SPAT/unsigned/J2735/DDOT|Raven/+",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY"},
                  {"messageType":"TIM","messageId":31,"topic":"TIM/unsigned/J2735/@",
                   "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY",
                   "geohash":{"symbol":"@","levels":7,"publishPrecision":7,"subscribePrecision":7,"subscribeGridRadius":1}}]}
                """), topics);
        assertEquals("/prd/v3/providers/av/message-topics", av(service.listProviders(USER, false)).getMessageTopicsPath());
    }

    @Test
    void nmiMessageTopicsNameOneMessageIdEach() {
        MobileMessageTopicsResponse topics = service.messageTopics("nmi", USER);
        assertEquals(List.of("BSM v1/g32/@/20", "PSM v1/g32/@/32"), topics.getPublish().stream()
                .map(topic -> topic.getMessageType() + " " + topic.getTopic()).toList());
        assertEquals(List.of("MAP v1/g32/@/18", "SDSM v1/g32/@/41", "SPAT v1/g32/@/19", "TIM v1/g32/@/31"),
                topics.getSubscribe().stream().map(topic -> topic.getMessageType() + " " + topic.getTopic()).toList());
        assertTrue(topics.getSubscribe().stream()
                .allMatch(topic -> topic.getPayloadFormat() == PayloadFormat.IEEE1609_2_SIGNED_UPER));
    }

    @Test
    void messageTopicsFromRoleScopedRulesOnlyReachThoseRoles() {
        AclRuleRequest depositorOnly = new AclRuleRequest();
        depositorOnly.setName("av.depositor");
        depositorOnly.setRoles(List.of("DEPOSITOR"));
        depositorOnly.setPublish(List.of("TIM/unsigned/J2735/@"));
        admin.upsertRule("av", depositorOnly, "admin");
        admin.upsertMessageTopic("av", "PUBLISH", "TIM", messageTopic("TIM/unsigned/J2735/@"), "admin");

        assertEquals(List.of("BSM", "PSM"), publishedTypes(service.messageTopics("av", USER)));
        assertEquals(List.of("BSM", "PSM", "TIM"), publishedTypes(service.messageTopics("av", DEPOSITOR)));
    }

    @Test
    void depositorTopicsKeepSenderIdAndCarryTheirOwnRulesGeohash() {
        GeohashTopicSpec geohash = new GeohashTopicSpec("@", 6, 6, 6, 1);
        AclRuleRequest depositorOnly = new AclRuleRequest();
        depositorOnly.setName("av.depositor");
        depositorOnly.setRoles(List.of("DEPOSITOR"));
        depositorOnly.setGeohash(geohash);
        depositorOnly.setPublish(List.of("MAP/unsigned/J2735/{publishAgency}/{senderId}", "TIM/unsigned/J2735/@"));
        admin.upsertRule("av", depositorOnly, "admin");
        admin.upsertMessageTopic("av", "PUBLISH", "MAP",
                messageTopic("MAP/unsigned/J2735/{publishAgency}/{senderId}"), "admin");
        admin.upsertMessageTopic("av", "PUBLISH", "TIM", messageTopic("TIM/unsigned/J2735/@"), "admin");

        Map<String, MobileMessageTopicsResponse.MessageTopic> publish = new LinkedHashMap<>();
        service.messageTopics("av", DEPOSITOR).getPublish().forEach(topic -> publish.put(topic.getMessageType(), topic));

        assertEquals("MAP/unsigned/J2735/DDOT/{senderId}", publish.get("MAP").getTopic());
        assertNull(publish.get("MAP").getGeohash());
        assertEquals(geohash, publish.get("TIM").getGeohash());
        assertEquals(new GeohashTopicSpec(), publish.get("BSM").getGeohash());
    }

    @Test
    void senderIdIsReserved() {
        assertThrows(IllegalArgumentException.class,
                () -> admin.setVariable("av", "senderId", List.of("2062"), "admin"));
        assertThrows(IllegalArgumentException.class, () -> admin.upsertMessageTopic("av", "SUBSCRIBE", "MAP",
                messageTopic("MAP/unsigned/J2735/{subscribeAgency}/{senderId}"), "admin"));
    }

    @Test
    void publishTopicThatBecomesAmbiguousAfterAnEnvironmentChangeIs503() {
        topicProperties.getTopicVariables().get("av").put("publishAgency", List.of("DDOT", "Raven"));
        ProviderMisconfiguredException error = assertThrows(ProviderMisconfiguredException.class,
                () -> service.messageTopics("av", USER));
        assertTrue(error.getReason().contains("PUBLISH BSM"), error.getReason());
    }

    @Test
    void etxClientPlaceholdersSurviveAdminUpdatesAndMobileReads() {
        String publish = "vzimp/1/GeoRelevance/${clientType}/${clientSubtype}/Public/j2735_gr/";
        String subscribe = "vzimp/1/GeoRelevance/+/+/Public/j2735/";
        List<String> codes = List.of("BSM", "MAP", "PSM", "SDSM", "SPAT", "TIM");
        for (String code : codes) {
            admin.upsertMessageTopic("etx", "SUBSCRIBE", code, messageTopic(subscribe + code + "/#"), "admin");
        }
        for (String code : List.of("BSM", "PSM")) {
            admin.upsertMessageTopic("etx", "PUBLISH", code, messageTopic(publish + code), "admin");
        }
        admin.setVariable("etx", "clientType", List.of("serverValue"), "admin");
        entityManager.flush();
        entityManager.clear();
        for (String code : List.of("BSM", "PSM")) {
            assertEquals(publish + code, admin.getMessageTopic("etx", "PUBLISH", code).getTopic());
        }
        MobileMessageTopicsResponse topics = service.messageTopics("etx", USER);
        assertEquals(List.of(publish + "BSM", publish + "PSM"),
                topics.getPublish().stream().map(topic -> topic.getTopic()).toList());
        assertEquals(codes.stream().map(code -> subscribe + code + "/#").toList(),
                topics.getSubscribe().stream().map(topic -> topic.getTopic()).toList());
    }

    @Test
    void etxMessageTopicsAreServedAsStoredAndDisabledProvidersAre404() {
        assertTrue(service.messageTopics("etx", USER).getPublish().isEmpty());
        admin.upsertMessageTopic("etx", "SUBSCRIBE", "TIM",
                messageTopic("vzimp/1/GeoRelevance/+/+/Public/j2735/TIM/#"), "admin");
        MobileMessageTopicsResponse etx = service.messageTopics("etx", USER);
        assertEquals(PayloadFormat.GEO_ROUTED_PROTO_UNSIGNED_UPER, etx.getSubscribe().get(0).getPayloadFormat());

        admin.setEnabled("av", false, "admin");
        assertThrows(ProviderNotFoundException.class, () -> service.messageTopics("av", USER));
        assertThrows(ProviderNotFoundException.class, () -> service.messageTopics("missing", USER));
    }

    @Test
    void v5ProviderAndRetainedTimTopicCarryTheirPublishSettings() throws Exception {
        ProviderRequest v5 = avRequest();
        v5.setMqttVersion(MqttVersion.V5);
        admin.upsertProvider(v5, "admin");
        AclRuleRequest depositorOnly = new AclRuleRequest();
        depositorOnly.setName("av.depositor");
        depositorOnly.setRoles(List.of("DEPOSITOR"));
        depositorOnly.setPublish(List.of("TIM/unsigned/J2735/@"));
        admin.upsertRule("av", depositorOnly, "admin");
        MessageTopicRequest retained = messageTopic("TIM/unsigned/J2735/@");
        retained.setQos(1);
        retained.setRetain(true);
        retained.setMessageExpirySeconds(86400);
        admin.upsertMessageTopic("av", "PUBLISH", "TIM", retained, "admin");

        JsonNode provider = new ObjectMapper().valueToTree(av(service.listProviders(DEPOSITOR, false)));
        assertEquals("V5", provider.get("mqtt").get("version").asText());

        JsonNode publish = new ObjectMapper().valueToTree(service.messageTopics("av", DEPOSITOR)).get("publish");
        assertEquals(new ObjectMapper().readTree("""
                {"messageType":"TIM","messageId":31,"topic":"TIM/unsigned/J2735/@",
                 "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY",
                 "geohash":{"symbol":"@","levels":7,"publishPrecision":7,"subscribePrecision":7,"subscribeGridRadius":1},
                 "qos":1,"retain":true,"messageExpirySeconds":86400}
                """), publish.get(2));
        // Topics with default settings still omit them.
        assertEquals(new ObjectMapper().readTree("""
                {"messageType":"BSM","messageId":20,"topic":"BSM/unsigned/J2735/DDOT/@",
                 "payloadFormat":"UNSIGNED_UPER","payloadEncoding":"BINARY",
                 "geohash":{"symbol":"@","levels":7,"publishPrecision":7,"subscribePrecision":7,"subscribeGridRadius":1}}
                """), publish.get(0));
    }

    @Test
    void defaultPublishSettingsAndVersionAreOmitted() {
        JsonNode providers = new ObjectMapper().valueToTree(service.listProviders(USER, false));
        for (JsonNode provider : providers) {
            assertTrue(provider.get("mqtt").get("version") == null, provider.toString());
        }
        MessageTopicRequest qos0 = messageTopic("MAP/unsigned/J2735/{subscribeAgency}/+");
        qos0.setQos(0);
        qos0.setRetain(false);
        admin.upsertMessageTopic("av", "SUBSCRIBE", "MAP", qos0, "admin");
        JsonNode topics = new ObjectMapper().valueToTree(service.messageTopics("av", USER));
        for (String direction : List.of("publish", "subscribe")) {
            for (JsonNode topic : topics.get(direction)) {
                assertNull(topic.get("qos"), topic.toString());
                assertNull(topic.get("retain"), topic.toString());
                assertNull(topic.get("messageExpirySeconds"), topic.toString());
            }
        }
    }

    @Test
    void avTimTopicsMoveToOneTopicPerPacketInTheRunbookOrder() throws Exception {
        AclRuleRequest mobile = new AclRuleRequest();
        mobile.setName("av.mobile.default");
        mobile.setSubscribeLimit(99);
        mobile.setPublishRateLimit(10);
        mobile.setPublish(List.of("PSM/unsigned/J2735/{publishAgency}/@", "BSM/unsigned/J2735/{publishAgency}/@"));
        List<String> others = List.of(
                "PSM/unsigned/J2735/{subscribeAgency}/+",
                "BSM/unsigned/J2735/{subscribeAgency}/+",
                "SDSM/unsigned/J2735/{subscribeAgency}/+",
                "SPAT/unsigned/J2735/{subscribeAgency}/+",
                "MAP/unsigned/J2735/{subscribeAgency}/+");
        List<String> both = new java.util.ArrayList<>(others);
        both.add("TIM/unsigned/J2735/@");
        both.add("TIM/unsigned/J2735/@/+");
        List<String> perPacket = new java.util.ArrayList<>(others);
        perPacket.add("TIM/unsigned/J2735/@/+");

        // Dropping the old TIM topic first would strand the seeded message topic.
        mobile.setSubscribe(perPacket);
        assertThrows(usdot.v2x.app.api.provider.ProviderConfigurationConflictException.class,
                () -> admin.upsertRule("av", mobile, "admin"));

        // 1. Allow both, 2. move the message topic, 3. drop the old one.
        mobile.setSubscribe(both);
        admin.upsertRule("av", mobile, "admin");
        admin.upsertMessageTopic("av", "SUBSCRIBE", "TIM", messageTopic("TIM/unsigned/J2735/@/+"), "admin");
        mobile.setSubscribe(perPacket);
        admin.upsertRule("av", mobile, "admin");

        // The depositor publishes each TIM on its own packetId level, retained.
        ProviderRequest v5 = avRequest();
        v5.setMqttVersion(MqttVersion.V5);
        admin.upsertProvider(v5, "admin");
        AclRuleRequest depositor = new AclRuleRequest();
        depositor.setName("av.depositor");
        depositor.setRoles(List.of("DEPOSITOR"));
        depositor.setPublish(List.of("TIM/unsigned/J2735/@/packetId"));
        admin.upsertRule("av", depositor, "admin");
        MessageTopicRequest retained = messageTopic("TIM/unsigned/J2735/@/packetId");
        retained.setQos(1);
        retained.setRetain(true);
        retained.setMessageExpirySeconds(3600);
        admin.upsertMessageTopic("av", "PUBLISH", "TIM", retained, "admin");

        MobileMessageTopicsResponse user = service.messageTopics("av", USER);
        assertEquals("TIM/unsigned/J2735/@/+", user.getSubscribe().stream()
                .filter(topic -> topic.getMessageType().equals("TIM")).findFirst().orElseThrow().getTopic());
        MobileMessageTopicsResponse depositorTopics = service.messageTopics("av", DEPOSITOR);
        MobileMessageTopicsResponse.MessageTopic tim = depositorTopics.getPublish().stream()
                .filter(topic -> topic.getMessageType().equals("TIM")).findFirst().orElseThrow();
        assertEquals("TIM/unsigned/J2735/@/packetId", tim.getTopic());
        assertTrue(tim.getRetain());
        assertTrue(new ObjectMapper().valueToTree(service.aclRules("av", USER).block()).toString()
                .contains("TIM/unsigned/J2735/@/+"));
    }

    // ------------------------------------------------------------------ helpers

    private static List<String> publishedTypes(MobileMessageTopicsResponse topics) {
        return topics.getPublish().stream().map(MobileMessageTopicsResponse.MessageTopic::getMessageType).toList();
    }

    private static MessageTopicRequest messageTopic(String topic) {
        MessageTopicRequest request = new MessageTopicRequest();
        request.setTopic(topic);
        return request;
    }

    private void seedMessageIds() {
        Object[][] ids = { { "MAP", 18, "mapData" }, { "SPAT", 19, "signalPhaseAndTimingMessage" },
                { "BSM", 20, "basicSafetyMessage" }, { "TIM", 31, "travelerInformation" },
                { "PSM", 32, "personalSafetyMessage" }, { "SDSM", 41, "sensorDataSharingMessage" } };
        for (Object[] id : ids) {
            entityManager.getEntityManager()
                    .createNativeQuery("INSERT INTO j2735_message_ids (code, message_id, asn1_name) VALUES (?, ?, ?)")
                    .setParameter(1, id[0]).setParameter(2, id[1]).setParameter(3, id[2])
                    .executeUpdate();
        }
    }

    private void seedLikeMigration010() {
        seedMessageIds();
        ProviderRequest etx = new ProviderRequest();
        etx.setKey("etx");
        etx.setDisplayName("ETX");
        etx.setType("ETX");
        etx.setConnectionSource(ConnectionSource.ETX_CONNECTION);
        etx.setMqttAuthType(MqttAuthType.CLIENT_CERT);
        etx.setPayloadFormat(PayloadFormat.GEO_ROUTED_PROTO_UNSIGNED_UPER);
        admin.upsertProvider(etx, "migration-010");

        ProviderRequest nmi = new ProviderRequest();
        nmi.setKey("nmi");
        nmi.setDisplayName("OmniTrust National Mobility Interchange");
        nmi.setType("NMI");
        nmi.setMqttHost("mqtt.us.mobilityinterchange.com");
        nmi.setMqttProtocol("tcp");
        nmi.setMqttPort(1883);
        nmi.setPayloadFormat(PayloadFormat.IEEE1609_2_SIGNED_UPER);
        admin.upsertProvider(nmi, "migration-010");
        AclRuleRequest nmiRule = new AclRuleRequest();
        nmiRule.setName("nmi.mobile.default");
        nmiRule.setSubscribeLimit(36);
        nmiRule.setPublishRateLimit(10);
        nmiRule.setPublish(List.of("v1/g32/@/20|32"));
        nmiRule.setSubscribe(List.of("v1/g32/@/31|19|18|41"));
        admin.upsertRule("nmi", nmiRule, "migration-010");
        for (String[] topic : new String[][] { { "PUBLISH", "BSM", "20" }, { "PUBLISH", "PSM", "32" },
                { "SUBSCRIBE", "TIM", "31" }, { "SUBSCRIBE", "SPAT", "19" }, { "SUBSCRIBE", "MAP", "18" },
                { "SUBSCRIBE", "SDSM", "41" } }) {
            admin.upsertMessageTopic("nmi", topic[0], topic[1], messageTopic("v1/g32/@/" + topic[2]), "migration-010");
        }

        admin.upsertProvider(avRequest(), "migration-010");
        AclRuleRequest avRule = new AclRuleRequest();
        avRule.setName("av.mobile.default");
        avRule.setSubscribeLimit(99);
        avRule.setPublishRateLimit(10);
        avRule.setPublish(List.of("PSM/unsigned/J2735/{publishAgency}/@", "BSM/unsigned/J2735/{publishAgency}/@"));
        avRule.setSubscribe(List.of(
                "PSM/unsigned/J2735/{subscribeAgency}/+",
                "BSM/unsigned/J2735/{subscribeAgency}/+",
                "SDSM/unsigned/J2735/{subscribeAgency}/+",
                "SPAT/unsigned/J2735/{subscribeAgency}/+",
                "MAP/unsigned/J2735/{subscribeAgency}/+",
                "TIM/unsigned/J2735/@"));
        admin.upsertRule("av", avRule, "migration-010");
        for (String type : List.of("PSM", "BSM")) {
            admin.upsertMessageTopic("av", "PUBLISH", type,
                    messageTopic(type + "/unsigned/J2735/{publishAgency}/@"), "migration-010");
        }
        for (String type : List.of("PSM", "BSM", "SDSM", "SPAT", "MAP")) {
            admin.upsertMessageTopic("av", "SUBSCRIBE", type,
                    messageTopic(type + "/unsigned/J2735/{subscribeAgency}/+"), "migration-010");
        }
        admin.upsertMessageTopic("av", "SUBSCRIBE", "TIM", messageTopic("TIM/unsigned/J2735/@"), "migration-010");
    }

    private static ProviderRequest avRequest() {
        ProviderRequest av = new ProviderRequest();
        av.setKey("av");
        av.setDisplayName("AV");
        av.setType("AV");
        av.setMqttHost("v2x.aitoms.net");
        av.setMqttProtocol("tcp");
        av.setMqttPort(1883);
        av.setMqttAuthType(MqttAuthType.USERNAME_PASSWORD);
        av.setPayloadFormat(PayloadFormat.UNSIGNED_UPER);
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
