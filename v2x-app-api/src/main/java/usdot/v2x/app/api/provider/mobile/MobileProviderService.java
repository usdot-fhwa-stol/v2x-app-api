package usdot.v2x.app.api.provider.mobile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.broker.BrokerTokenService;
import usdot.v2x.app.api.config.etx.EtxProperties;
import usdot.v2x.app.api.etx.registration.EtxAclRules;
import usdot.v2x.app.api.etx.registration.RegistrationApi;
import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;
import usdot.v2x.app.api.models.dto.provider.MobileAclRuleResponse;
import usdot.v2x.app.api.models.dto.provider.MobileMessageTopicsResponse;
import usdot.v2x.app.api.models.dto.provider.MobileProviderResponse;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.J2735MessageId;
import usdot.v2x.app.api.models.provider.MessageTopicDirection;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderAclRule;
import usdot.v2x.app.api.models.provider.MqttProviderMessageTopic;
import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.MessageTopicCoverage;
import usdot.v2x.app.api.provider.MessageTopicCoverage.ResolvedRule;
import usdot.v2x.app.api.provider.ProviderMisconfiguredException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicTemplateResolver;
import usdot.v2x.app.api.provider.TopicTemplateValidator;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialService;
import usdot.v2x.app.api.repositories.provider.J2735MessageIdRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderMessageTopicRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;

/**
 * Builds the provider list, ACL rules and message topics served to the mobile
 * app. Only
 * enabled providers are visible. ETX ACL rules come from Thingspace through
 * the same code as {@code GET /prd/v2/acl-rules}; other providers' rules come
 * from the database, filtered by the caller's roles, with topic variables
 * resolved.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MobileProviderService {

    static final String BASE_PATH = "/prd/v3/providers/";

    private final MqttProviderRepository providerRepository;
    private final MqttProviderAclRuleRepository aclRuleRepository;
    private final MqttProviderRestEndpointRepository restEndpointRepository;
    private final MqttProviderMessageTopicRepository messageTopicRepository;
    private final J2735MessageIdRepository j2735MessageIdRepository;
    private final TopicVariableService topicVariableService;
    private final ProviderCredentialService credentialService;
    private final RegistrationApi registrationApi;
    private final EtxProperties etxProperties;

    /**
     * @param hasBrokerRole whether the caller can get a V2X-MB token
     * @return enabled providers in key order, as the caller sees them
     */
    public List<MobileProviderResponse> listProviders(Set<ProviderRole> callerRoles, boolean hasBrokerRole) {
        List<MobileProviderResponse> providers = new ArrayList<>();
        for (MqttProvider provider : providerRepository
                .findAllByIsActiveTrueAndEnabledTrueOrderByProviderKeyAsc()) {
            providers.add(toResponse(provider, callerRoles, hasBrokerRole));
        }
        return providers;
    }

    /**
     * @return the ACL rules for an enabled provider: ETX's rules from
     *         Thingspace, or the stored rules that apply to the caller with
     *         variables resolved
     * @throws ProviderNotFoundException      if the provider is missing or
     *                                        disabled
     * @throws ProviderMisconfiguredException if a stored rule can't be
     *                                        resolved or no longer fits its
     *                                        limit
     */
    public Mono<Object> aclRules(String key, Set<ProviderRole> callerRoles) {
        MqttProvider provider = requireEnabledProvider(key);
        if (provider.getConnectionSource() == ConnectionSource.ETX_CONNECTION) {
            return EtxAclRules.fetch(registrationApi, etxProperties);
        }
        return Mono.just(storedRules(provider, callerRoles));
    }

    /**
     * @return the enabled provider with the key, if its devices register and
     *         connect through ETX ({@code ETX_CONNECTION})
     * @throws ProviderNotFoundException if the provider is missing, disabled,
     *                                   or not an ETX-connection provider
     */
    public MqttProvider requireEtxProvider(String key) {
        return providerRepository.findByProviderKeyAndIsActiveTrue(key)
                .filter(found -> Boolean.TRUE.equals(found.getEnabled())
                        && found.getConnectionSource() == ConnectionSource.ETX_CONNECTION)
                .orElseThrow(() -> new ProviderNotFoundException(
                        "Provider '" + key + "' has no ETX registration or connection"));
    }

    /**
     * Builds the topic, payload format and payload encoding for each message
     * type the caller may publish or subscribe to, with variables resolved.
     * For providers other than ETX, only topics allowed by the caller's ACL
     * rules are returned, so the app never gets a topic the broker would
     * reject. ETX topics are returned as stored, because its rules come from
     * Thingspace.
     *
     * @throws ProviderNotFoundException      if the provider is missing or
     *                                        disabled
     * @throws ProviderMisconfiguredException if a rule or message topic can't
     *                                        be resolved
     */
    public MobileMessageTopicsResponse messageTopics(String key, Set<ProviderRole> callerRoles) {
        MqttProvider provider = requireEnabledProvider(key);
        boolean etx = provider.getConnectionSource() == ConnectionSource.ETX_CONNECTION;
        List<ResolvedRule> rules = new ArrayList<>();
        Map<String, GeohashTopicSpec> geohashByRule = new LinkedHashMap<>();
        if (!etx) {
            for (MobileAclRuleResponse rule : storedRules(provider, callerRoles)) {
                rules.add(new ResolvedRule(rule.getName(), rule.getPublish(), rule.getSubscribe(),
                        rule.getGeohash().getSymbol()));
                geohashByRule.put(rule.getName(), rule.getGeohash());
            }
        }
        Map<String, List<String>> variables = topicVariableService.effectiveVariables(provider);
        Map<String, J2735MessageId> messageIds = new LinkedHashMap<>();
        j2735MessageIdRepository.findAll().forEach(id -> messageIds.put(id.getCode(), id));

        MobileMessageTopicsResponse response = new MobileMessageTopicsResponse();
        response.setProvider(key);
        for (MqttProviderMessageTopic topic : messageTopicRepository
                .findAllByProviderIdOrderByDirectionAscMessageCodeAsc(provider.getId())) {
            final String resolved;
            try {
                resolved = MessageTopicCoverage.resolve(topic, variables);
            } catch (IllegalArgumentException e) {
                log.error("Message topic {} {} for provider '{}' can't be served: {}", topic.getDirection(),
                        topic.getMessageCode(), key, e.getMessage());
                throw new ProviderMisconfiguredException("Message topics for provider '" + key
                        + "' are misconfigured; an administrator must fix " + topic.getDirection() + " "
                        + topic.getMessageCode(), e);
            }
            Optional<ResolvedRule> rule = MessageTopicCoverage.coveringRule(topic.getDirection(), resolved, rules);
            if (!etx && rule.isEmpty()) {
                log.debug("Message topic {} {} for provider '{}' is not allowed for roles {}", topic.getDirection(),
                        topic.getMessageCode(), key, callerRoles);
                continue;
            }
            MobileMessageTopicsResponse.MessageTopic entry = new MobileMessageTopicsResponse.MessageTopic();
            entry.setMessageType(topic.getMessageCode());
            J2735MessageId messageId = messageIds.get(topic.getMessageCode());
            entry.setMessageId(messageId == null ? null : messageId.getMessageId());
            entry.setTopic(resolved);
            entry.setPayloadFormat(topic.effectivePayloadFormat(provider));
            entry.setPayloadEncoding(topic.getPayloadEncoding());
            entry.applyPublishSettings(topic);
            rule.filter(covering -> Arrays.asList(resolved.split("/")).contains(covering.geohashSymbol()))
                    .ifPresent(covering -> entry.setGeohash(geohashByRule.get(covering.name())));
            (topic.getDirection() == MessageTopicDirection.PUBLISH ? response.getPublish() : response.getSubscribe())
                    .add(entry);
        }
        return response;
    }

    private MqttProvider requireEnabledProvider(String key) {
        return providerRepository.findByProviderKeyAndIsActiveTrue(key)
                .filter(found -> Boolean.TRUE.equals(found.getEnabled()))
                .orElseThrow(() -> new ProviderNotFoundException("Provider '" + key + "' not found"));
    }

    /**
     * Builds the ACL rules for a provider whose rules are stored in this API
     * (every provider except ETX). For each active rule the caller's role may
     * use, the topic templates are checked against the provider's current
     * topic variables, then returned with every {@code {name}} variable
     * replaced (e.g. {@code {subscribeAgency}} becomes {@code DDOT|Raven}). The
     * geohash token {@code @} is left for the app to expand.
     *
     * @param provider    an enabled provider that is not ETX
     * @param callerRoles the caller's roles, used to skip role-scoped rules
     * @return the rules the caller may use, in name order
     * @throws ProviderMisconfiguredException if a rule can no longer be
     *                                        resolved or no longer fits its
     *                                        subscribe limit, e.g. after an
     *                                        environment default changed
     */
    List<MobileAclRuleResponse> storedRules(MqttProvider provider, Set<ProviderRole> callerRoles) {
        Map<String, List<String>> variables = topicVariableService.effectiveVariables(provider);
        List<MobileAclRuleResponse> rules = new ArrayList<>();
        for (MqttProviderAclRule rule : aclRuleRepository
                .findAllByProviderIdAndIsActiveTrueOrderByNameAsc(provider.getId())) {
            if (!ProviderRole.permits(ProviderRole.parseCsv(rule.getRoles()), callerRoles)) {
                continue;
            }
            GeohashTopicSpec spec = rule.geohashSpec();
            try {
                TopicTemplateValidator.validateRule(rule.getPublishTopics(), rule.getSubscribeTopics(), spec,
                        rule.getSubscribeLimit(), variables);
                rules.add(new MobileAclRuleResponse(rule.getName(), rule.getSubscribeLimit(),
                        rule.getPublishRateLimit(), spec,
                        TopicTemplateResolver.resolve(rule.getPublishTopics(), variables, spec),
                        TopicTemplateResolver.resolve(rule.getSubscribeTopics(), variables, spec)));
            } catch (IllegalArgumentException | IllegalStateException e) {
                log.error("ACL rule '{}' for provider '{}' can't be served: {}", rule.getName(),
                        provider.getProviderKey(), e.getMessage());
                throw new ProviderMisconfiguredException("ACL rules for provider '" + provider.getProviderKey()
                        + "' are misconfigured; an administrator must fix rule '" + rule.getName() + "'", e);
            }
        }
        return rules;
    }

    /**
     * Converts a provider to the entry shown in {@code GET /prd/v3/providers}.
     * <ul>
     * <li>Host, protocol, port and TLS are included only for {@code STATIC}
     * providers; an {@code ETX_CONNECTION} provider's MQTT URL comes from its
     * connection endpoint.</li>
     * <li>REST proxy endpoints are listed only when the provider has a REST base
     * URL, and only those the caller's role may use. Upstream URLs are never
     * included.</li>
     * <li>{@code credentialsPath} is set only when MQTT credentials exist for
     * the caller's role, so the app knows whether to fetch them.</li>
     * <li>{@code tokenPath} replaces it for {@code KEYCLOAK_JWT} providers, and is
     * set only when the caller can get a token.</li>
     * <li>{@code registrationPath} and {@code connectionPath} are set only for
     * {@code ETX_CONNECTION} providers, whose devices get a client certificate
     * by registering and the MQTT URL by connecting.</li>
     * </ul>
     */
    private MobileProviderResponse toResponse(MqttProvider provider, Set<ProviderRole> callerRoles,
            boolean hasBrokerRole) {
        String key = provider.getProviderKey();
        MobileProviderResponse response = new MobileProviderResponse();
        response.setKey(key);
        response.setType(provider.getProviderType());
        response.setDisplayName(provider.getDisplayName());
        response.setEnabled(provider.getEnabled());
        response.setPayloadFormat(provider.getPayloadFormat());
        response.setAclRulesPath(BASE_PATH + key + "/acl-rules");
        response.setMessageTopicsPath(BASE_PATH + key + "/message-topics");

        MobileProviderResponse.Mqtt mqtt = new MobileProviderResponse.Mqtt();
        mqtt.setConnectionSource(provider.getConnectionSource());
        if (provider.getConnectionSource() == ConnectionSource.STATIC) {
            mqtt.setHost(provider.getMqttHost());
            mqtt.setProtocol(provider.getMqttProtocol());
            mqtt.setPort(provider.getMqttPort());
            mqtt.setTls(provider.getTlsEnabled());
        }
        mqtt.setAuthType(provider.getMqttAuthType());
        mqtt.applyVersion(provider.getMqttVersion());
        response.setMqtt(mqtt);
        if (provider.getConnectionSource() == ConnectionSource.ETX_CONNECTION) {
            response.setRegistrationPath(BASE_PATH + key + "/registration");
            response.setConnectionPath(BASE_PATH + key + "/connection");
        }

        Map<String, MobileProviderResponse.Endpoint> endpoints = new LinkedHashMap<>();
        if (provider.getRestBaseUrl() != null) {
            for (MqttProviderRestEndpoint endpoint : restEndpointRepository
                    .findAllByProviderIdOrderByNameAsc(provider.getId())) {
                if (ProviderRole.permits(ProviderRole.parseCsv(endpoint.getRoles()), callerRoles)) {
                    MobileProviderResponse.Endpoint entry = new MobileProviderResponse.Endpoint();
                    entry.setPath(BASE_PATH + key + "/rest/" + endpoint.getName());
                    entry.setMethods(Arrays.asList(endpoint.getAllowedMethods().split(",")));
                    endpoints.put(endpoint.getName(), entry);
                }
            }
        }
        if (!endpoints.isEmpty()) {
            MobileProviderResponse.Rest rest = new MobileProviderResponse.Rest();
            rest.setEndpoints(endpoints);
            response.setRest(rest);
        }

        if (provider.getMqttAuthType() == MqttAuthType.KEYCLOAK_JWT) {
            response.setTokenPath(hasBrokerRole ? BrokerTokenService.TOKEN_PATH : null);
        } else if (credentialService.hasMqttCredentials(provider, callerRoles)) {
            response.setCredentialsPath(BASE_PATH + key + "/credentials");
        }
        return response;
    }
}
