package usdot.v2x.app.api.provider.admin;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import usdot.v2x.app.api.models.dto.provider.AclRuleRequest;
import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;
import usdot.v2x.app.api.models.dto.provider.MessageTopicRequest;
import usdot.v2x.app.api.models.dto.provider.MessageTopicResponse;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.dto.provider.TopicVariableResponse;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.J2735MessageId;
import usdot.v2x.app.api.models.provider.MessageTopicDirection;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderAclRule;
import usdot.v2x.app.api.models.provider.MqttProviderMessageTopic;
import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;
import usdot.v2x.app.api.models.provider.MqttProviderTopicVariable;
import usdot.v2x.app.api.models.provider.MqttVersion;
import usdot.v2x.app.api.models.provider.PayloadEncoding;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.MessageTopicCoverage.ResolvedRule;
import usdot.v2x.app.api.provider.MessageTopicCoverage;
import usdot.v2x.app.api.provider.ProviderConfigurationConflictException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicTemplateResolver;
import usdot.v2x.app.api.provider.TopicTemplateValidator;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.repositories.provider.J2735MessageIdRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderMessageTopicRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderTopicVariableRepository;

/**
 * Admin operations on MQTT providers and their ACL rules, topic variables,
 * message topics and REST proxy endpoints. Validation failures throw
 * {@link IllegalArgumentException} (HTTP 400); missing records throw
 * {@link ProviderNotFoundException} (404); changes that would break an
 * existing ACL rule or message topic throw
 * {@link ProviderConfigurationConflictException} (409).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderAdminService {

    static final Pattern PROVIDER_KEY = Pattern.compile("^[a-z0-9-]{1,64}$");
    static final Pattern PROVIDER_TYPE = Pattern.compile("^[A-Z][A-Z0-9_]{0,31}$");
    static final Pattern VARIABLE_NAME = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");
    static final Pattern ENDPOINT_NAME = Pattern.compile("^[a-z0-9-]{1,64}$");
    static final Set<String> MQTT_PROTOCOLS = Set.of("tcp", "ssl", "ws", "wss");
    static final List<String> HTTP_METHODS = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
    private static final int MAX_TOPIC_LENGTH = 1024;
    private static final int MAX_SYMBOL_LENGTH = 8;
    private static final int MAX_QOS = 2;

    private final MqttProviderRepository providerRepository;
    private final MqttProviderAclRuleRepository aclRuleRepository;
    private final MqttProviderTopicVariableRepository topicVariableRepository;
    private final MqttProviderRestEndpointRepository restEndpointRepository;
    private final MqttProviderMessageTopicRepository messageTopicRepository;
    private final J2735MessageIdRepository j2735MessageIdRepository;
    private final TopicVariableService topicVariableService;

    // ---------------------------------------------------------------- providers

    public List<MqttProvider> listProviders() {
        return providerRepository.findAllByIsActiveTrueOrderByProviderKeyAsc();
    }

    /**
     * @throws ProviderNotFoundException if no active provider has the key
     */
    public MqttProvider getProvider(String key) {
        return providerRepository.findByProviderKeyAndIsActiveTrue(key)
                .orElseThrow(() -> new ProviderNotFoundException("Provider '" + key + "' not found"));
    }

    /**
     * Creates a provider, or replaces an existing one (reactivating it if it was
     * deleted). Omitted optional fields take their defaults. An
     * {@code ETX_CONNECTION} provider can't be {@link MqttVersion#V5} (400),
     * and a provider can't leave V5 while a message topic uses retain or a
     * message expiry (409).
     */
    @Transactional
    public MqttProvider upsertProvider(ProviderRequest request, String username) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String key = strip(request.getKey());
        if (key == null || !PROVIDER_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("key must be 1-64 lower-case letters, digits or '-'");
        }
        MqttProvider provider = providerRepository.findByProviderKey(key).orElseGet(() -> {
            MqttProvider created = new MqttProvider();
            created.setProviderKey(key);
            created.setCreatedBy(username);
            return created;
        });

        String displayName = strip(request.getDisplayName());
        if (displayName == null || displayName.length() > 255) {
            throw new IllegalArgumentException("displayName is required (at most 255 characters)");
        }
        String type = strip(request.getType());
        if (type == null || !PROVIDER_TYPE.matcher(type).matches()) {
            throw new IllegalArgumentException("type must be 1-32 upper-case letters, digits or '_', starting with a letter");
        }
        PayloadFormat payloadFormat = request.getPayloadFormat();
        if (payloadFormat == null) {
            throw new IllegalArgumentException("payloadFormat is required: one of " + List.of(PayloadFormat.values()));
        }

        if (provider.getConnectionSource() == ConnectionSource.ETX_CONNECTION
                && request.getConnectionSource() != ConnectionSource.ETX_CONNECTION
                && messageTopicRepository.findAllByProviderIdOrderByDirectionAscMessageCodeAsc(provider.getId()).stream()
                        .anyMatch(topic -> topic.getTopic().contains("${"))) {
            throw new ProviderConfigurationConflictException(
                    "Remove ETX client placeholders from message topics before changing the connection source");
        }

        provider.setDisplayName(displayName);
        provider.setProviderType(type);
        provider.setEnabled(request.getEnabled() == null || request.getEnabled());
        provider.setConnectionSource(
                request.getConnectionSource() == null ? ConnectionSource.STATIC : request.getConnectionSource());
        provider.setMqttHost(strip(request.getMqttHost()));
        provider.setMqttProtocol(normalizeProtocol(request.getMqttProtocol()));
        provider.setMqttPort(requirePort(request.getMqttPort()));
        provider.setTlsEnabled(request.getTlsEnabled() != null && request.getTlsEnabled());
        provider.setMqttAuthType(
                request.getMqttAuthType() == null ? MqttAuthType.NONE : request.getMqttAuthType());
        MqttVersion mqttVersion = request.getMqttVersion() == null ? MqttVersion.V3_1_1 : request.getMqttVersion();
        if (provider.getConnectionSource() == ConnectionSource.ETX_CONNECTION && mqttVersion == MqttVersion.V5) {
            throw new IllegalArgumentException("ETX_CONNECTION providers must use mqttVersion V3_1_1");
        }
        requireNoMqttV5Topics(provider, mqttVersion);
        provider.setMqttVersion(mqttVersion);
        provider.setPayloadFormat(payloadFormat);
        provider.setRestBaseUrl(normalizeRestBaseUrl(request.getRestBaseUrl()));
        provider.setRestAuthType(request.getRestAuthType());
        provider.setIsActive(true);
        provider.setUpdatedBy(username);
        requireConnection(provider);

        MqttProvider saved = providerRepository.save(provider);
        log.info("Provider '{}' saved by {}", key, username);
        return saved;
    }

    /**
     * Enables or disables a provider. Takes effect for the app immediately.
     */
    @Transactional
    public MqttProvider setEnabled(String key, boolean enabled, String username) {
        MqttProvider provider = getProvider(key);
        provider.setEnabled(enabled);
        provider.setUpdatedBy(username);
        requireConnection(provider);
        MqttProvider saved = providerRepository.save(provider);
        log.info("Provider '{}' {} by {}", key, enabled ? "enabled" : "disabled", username);
        return saved;
    }

    /**
     * Soft-deletes a provider. Its rules, variables, endpoints and credentials
     * are kept and come back if the provider is recreated.
     */
    @Transactional
    public void deleteProvider(String key, String username) {
        MqttProvider provider = getProvider(key);
        provider.setIsActive(false);
        provider.setUpdatedBy(username);
        providerRepository.save(provider);
        log.info("Provider '{}' deleted by {}", key, username);
    }

    // ---------------------------------------------------------------- ACL rules

    public List<MqttProviderAclRule> listRules(String key) {
        return aclRuleRepository.findAllByProviderIdAndIsActiveTrueOrderByNameAsc(getProvider(key).getId());
    }

    /**
     * Creates or replaces an ACL rule after validating its templates, geohash
     * settings and subscribe limit against the provider's effective topic
     * variables. Rejected if a message topic would no longer be allowed by any
     * rule.
     */
    @Transactional
    public MqttProviderAclRule upsertRule(String key, AclRuleRequest request, String username) {
        MqttProvider provider = getProvider(key);
        if (provider.getConnectionSource() == ConnectionSource.ETX_CONNECTION) {
            throw new IllegalArgumentException("Provider '" + key + "' gets its ACL rules from ETX; rules can't be added");
        }
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String name = strip(request.getName());
        if (name == null || name.length() > 255) {
            throw new IllegalArgumentException("name is required (at most 255 characters)");
        }
        requirePositive("subscribeLimit", request.getSubscribeLimit());
        requirePositive("publishRateLimit", request.getPublishRateLimit());
        GeohashTopicSpec spec = normalizeSpec(request.getGeohash());
        List<String> publish = topics("publish", request.getPublish());
        List<String> subscribe = topics("subscribe", request.getSubscribe());
        Set<ProviderRole> roles = roles(request.getRoles());

        Map<String, List<String>> variables = topicVariableService.effectiveVariables(provider);
        TopicTemplateValidator.validateRule(publish, subscribe, spec, request.getSubscribeLimit(), variables);
        List<ResolvedRule> candidate = resolvedRules(provider, variables, name);
        candidate.add(ResolvedRule.of(name, publish, subscribe, spec, variables));
        requireMessageTopicsCovered(provider, variables, candidate, "Saving ACL rule '" + name + "'");

        MqttProviderAclRule rule = aclRuleRepository.findByProviderIdAndName(provider.getId(), name)
                .orElseGet(() -> {
                    MqttProviderAclRule created = new MqttProviderAclRule();
                    created.setProviderId(provider.getId());
                    created.setName(name);
                    created.setCreatedBy(username);
                    return created;
                });
        rule.setSubscribeLimit(request.getSubscribeLimit());
        rule.setPublishRateLimit(request.getPublishRateLimit());
        rule.applyGeohashSpec(spec);
        rule.setRoles(ProviderRole.toCsv(roles));
        rule.getPublishTopics().clear();
        rule.getPublishTopics().addAll(publish);
        rule.getSubscribeTopics().clear();
        rule.getSubscribeTopics().addAll(subscribe);
        rule.setIsActive(true);
        rule.setUpdatedBy(username);
        MqttProviderAclRule saved = aclRuleRepository.save(rule);
        log.info("ACL rule '{}' for provider '{}' saved by {}", name, key, username);
        return saved;
    }

    /**
     * Soft-deletes an ACL rule. Rejected if a message topic would no longer be
     * allowed by any rule.
     */
    @Transactional
    public void deleteRule(String key, String name, String username) {
        MqttProvider provider = getProvider(key);
        MqttProviderAclRule rule = aclRuleRepository.findByProviderIdAndName(provider.getId(), name)
                .filter(MqttProviderAclRule::getIsActive)
                .orElseThrow(() -> new ProviderNotFoundException(
                        "ACL rule '" + name + "' not found for provider '" + key + "'"));
        Map<String, List<String>> variables = topicVariableService.effectiveVariables(provider);
        requireMessageTopicsCovered(provider, variables, resolvedRules(provider, variables, name),
                "Deleting ACL rule '" + name + "'");
        rule.setIsActive(false);
        rule.setUpdatedBy(username);
        aclRuleRepository.save(rule);
        log.info("ACL rule '{}' for provider '{}' deleted by {}", name, key, username);
    }

    // ---------------------------------------------------------- topic variables

    public List<TopicVariableResponse> listVariables(String key) {
        return topicVariableService.describe(getProvider(key));
    }

    /**
     * @throws ProviderNotFoundException if the variable has neither a default
     *                                   nor an override
     */
    public TopicVariableResponse getVariable(String key, String name) {
        return listVariables(key).stream()
                .filter(variable -> variable.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new ProviderNotFoundException(
                        "Topic variable '" + name + "' not found for provider '" + key + "'"));
    }

    /**
     * Sets an admin override for a variable, replacing its environment default.
     * Rejected if any active rule or message topic would become invalid with
     * the new values (for example a publish topic resolving to alternatives).
     */
    @Transactional
    public TopicVariableResponse setVariable(String key, String name, List<String> values, String username) {
        MqttProvider provider = getProvider(key);
        if (name == null || !VARIABLE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "variable name must start with a letter and contain only letters, digits or '_' (at most 64)");
        }
        if (TopicTemplateValidator.SENDER_ID.equals(name)) {
            throw new IllegalArgumentException("variable name '" + name + "' is reserved: publishers replace it with their own ID");
        }
        List<String> normalized = values == null ? List.of() : new ArrayList<>(values);
        TopicTemplateResolver.validateValues(name, normalized, null);
        for (String value : normalized) {
            if (value.length() > 255) {
                throw new IllegalArgumentException("topic variable '" + name + "' values must be at most 255 characters");
            }
        }

        Map<String, List<String>> candidate = new LinkedHashMap<>(topicVariableService.effectiveVariables(provider));
        candidate.put(name, List.copyOf(normalized));
        requireRulesValid(provider, candidate, "Setting {" + name + "} to " + normalized);

        topicVariableRepository.deleteVariable(provider.getId(), name);
        List<MqttProviderTopicVariable> rows = new ArrayList<>();
        for (int i = 0; i < normalized.size(); i++) {
            rows.add(new MqttProviderTopicVariable(provider.getId(), name, i, normalized.get(i)));
        }
        topicVariableRepository.saveAll(rows);
        log.info("Topic variable '{}' for provider '{}' set to {} by {}", name, key, normalized, username);
        return getVariable(key, name);
    }

    /**
     * Deletes an admin override so the environment default applies again.
     * Rejected if any active rule or message topic would become invalid
     * without it.
     */
    @Transactional
    public void deleteVariable(String key, String name, String username) {
        MqttProvider provider = getProvider(key);
        if (!topicVariableService.overrides(provider).containsKey(name)) {
            throw new ProviderNotFoundException(
                    "Topic variable '" + name + "' has no override for provider '" + key + "'");
        }
        Map<String, List<String>> candidate = new LinkedHashMap<>(topicVariableService.effectiveVariables(provider));
        List<String> fallback = topicVariableService.defaults(provider).get(name);
        if (fallback == null || fallback.isEmpty()) {
            candidate.remove(name);
        } else {
            candidate.put(name, fallback);
        }
        requireRulesValid(provider, candidate, "Removing the {" + name + "} override");

        topicVariableRepository.deleteVariable(provider.getId(), name);
        log.info("Topic variable '{}' override for provider '{}' deleted by {}", name, key, username);
    }

    // ----------------------------------------------------------- message topics

    /**
     * @return the provider's message topics, publish first, then by message
     *         type
     */
    public List<MessageTopicResponse> listMessageTopics(String key) {
        MqttProvider provider = getProvider(key);
        Map<String, J2735MessageId> messageIds = new LinkedHashMap<>();
        j2735MessageIdRepository.findAll().forEach(id -> messageIds.put(id.getCode(), id));
        return messageTopicRepository.findAllByProviderIdOrderByDirectionAscMessageCodeAsc(provider.getId()).stream()
                .map(topic -> MessageTopicResponse.from(topic, provider, messageIds.get(topic.getMessageCode())))
                .toList();
    }

    /**
     * @throws IllegalArgumentException  if the direction is invalid
     * @throws ProviderNotFoundException if the provider has no topic for the
     *                                   message type and direction
     */
    public MessageTopicResponse getMessageTopic(String key, String direction, String messageType) {
        MqttProvider provider = getProvider(key);
        MqttProviderMessageTopic topic = findMessageTopic(provider, MessageTopicDirection.parse(direction),
                messageType);
        return MessageTopicResponse.from(topic, provider,
                j2735MessageIdRepository.findById(topic.getMessageCode()).orElse(null));
    }

    /**
     * Creates or replaces the topic for one message type and direction. The
     * template must resolve with the provider's topic variables, a publish
     * topic must resolve to a single topic, and, except for ETX (whose ACL
     * rules come from Thingspace), the topic must be allowed by at least one
     * active ACL rule. QoS, retain and message expiry are checked by
     * {@link #validatePublishSettings}.
     */
    @Transactional
    public MessageTopicResponse upsertMessageTopic(String key, String direction, String messageType,
            MessageTopicRequest request, String username) {
        MqttProvider provider = getProvider(key);
        MessageTopicDirection parsedDirection = MessageTopicDirection.parse(direction);
        String code = normalizeMessageType(messageType);
        J2735MessageId messageId = j2735MessageIdRepository.findById(code)
                .orElseThrow(() -> new IllegalArgumentException("unknown J2735 message type '" + messageType
                        + "'; use a code from j2735_message_ids such as MAP, SPAT, BSM, TIM or PSM"));
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String template = strip(request.getTopic());
        if (template == null || template.length() > MAX_TOPIC_LENGTH) {
            throw new IllegalArgumentException("topic is required (at most " + MAX_TOPIC_LENGTH + " characters)");
        }
        if (parsedDirection == MessageTopicDirection.PUBLISH) {
            TopicTemplateValidator.validatePublishTopic(template, new GeohashTopicSpec(), provider.getConnectionSource());
        } else {
            TopicTemplateValidator.validateSubscribeTopic(template, new GeohashTopicSpec());
        }
        PayloadFormat payloadFormat = request.getPayloadFormat();
        PayloadEncoding encoding = request.getPayloadEncoding() == null ? PayloadEncoding.BINARY
                : request.getPayloadEncoding();
        int qos = request.getQos() == null ? 0 : request.getQos();
        boolean retain = Boolean.TRUE.equals(request.getRetain());
        Integer messageExpirySeconds = request.getMessageExpirySeconds();
        validatePublishSettings(provider, parsedDirection, qos, retain, messageExpirySeconds);

        MqttProviderMessageTopic candidate = new MqttProviderMessageTopic();
        candidate.setDirection(parsedDirection);
        candidate.setMessageCode(code);
        candidate.setTopic(template);
        Map<String, List<String>> variables = topicVariableService.effectiveVariables(provider);
        List<String> problems = MessageTopicCoverage.problems(List.of(candidate), variables,
                resolvedRules(provider, variables, null), checksCoverage(provider));
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }

        MqttProviderMessageTopic topic = messageTopicRepository
                .findByProviderIdAndDirectionAndMessageCode(provider.getId(), parsedDirection, code)
                .orElseGet(() -> {
                    MqttProviderMessageTopic created = new MqttProviderMessageTopic();
                    created.setProviderId(provider.getId());
                    created.setDirection(parsedDirection);
                    created.setMessageCode(code);
                    created.setCreatedBy(username);
                    return created;
                });
        topic.setTopic(template);
        topic.setPayloadFormat(payloadFormat);
        topic.setPayloadEncoding(encoding);
        topic.setQos(qos);
        topic.setRetain(retain);
        topic.setMessageExpirySeconds(messageExpirySeconds);
        topic.setUpdatedBy(username);
        MqttProviderMessageTopic saved = messageTopicRepository.saveAndFlush(topic);
        log.info("Message topic {} {} for provider '{}' saved by {} ({}, qos {}, retain {}, expiry {})",
                parsedDirection, code, key, username, encoding, qos, retain, messageExpirySeconds);
        return MessageTopicResponse.from(saved, provider, messageId);
    }

    @Transactional
    public void deleteMessageTopic(String key, String direction, String messageType, String username) {
        MqttProvider provider = getProvider(key);
        MessageTopicDirection parsedDirection = MessageTopicDirection.parse(direction);
        MqttProviderMessageTopic topic = findMessageTopic(provider, parsedDirection, messageType);
        messageTopicRepository.delete(topic);
        log.info("Message topic {} {} for provider '{}' deleted by {}", parsedDirection, topic.getMessageCode(), key,
                username);
    }

    private MqttProviderMessageTopic findMessageTopic(MqttProvider provider, MessageTopicDirection direction,
            String messageType) {
        String code = normalizeMessageType(messageType);
        return messageTopicRepository.findByProviderIdAndDirectionAndMessageCode(provider.getId(), direction, code)
                .orElseThrow(() -> new ProviderNotFoundException("No " + direction + " topic for message type '"
                        + code + "' on provider '" + provider.getProviderKey() + "'"));
    }

    private static String normalizeMessageType(String messageType) {
        String code = strip(messageType);
        return code == null ? "" : code.toUpperCase(Locale.ROOT);
    }

    // ----------------------------------------------------------- REST endpoints

    public List<MqttProviderRestEndpoint> listRestEndpoints(String key) {
        return restEndpointRepository.findAllByProviderIdOrderByNameAsc(getProvider(key).getId());
    }

    /**
     * Creates or replaces a REST proxy allowlist entry.
     */
    @Transactional
    public MqttProviderRestEndpoint upsertRestEndpoint(String key, RestEndpointRequest request, String username) {
        MqttProvider provider = getProvider(key);
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String name = strip(request.getName());
        if (name == null || !ENDPOINT_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("name must be 1-64 lower-case letters, digits or '-'");
        }
        String path = normalizeEndpointPath(request.getPath());
        String methods = methods(request.getAllowedMethods());
        Set<ProviderRole> roles = roles(request.getRoles());

        MqttProviderRestEndpoint endpoint = restEndpointRepository.findByProviderIdAndName(provider.getId(), name)
                .orElseGet(() -> {
                    MqttProviderRestEndpoint created = new MqttProviderRestEndpoint();
                    created.setProviderId(provider.getId());
                    created.setName(name);
                    return created;
                });
        endpoint.setPath(path);
        endpoint.setAllowedMethods(methods);
        endpoint.setRoles(ProviderRole.toCsv(roles));
        MqttProviderRestEndpoint saved = restEndpointRepository.save(endpoint);
        log.info("REST endpoint '{}' for provider '{}' saved by {}", name, key, username);
        return saved;
    }

    @Transactional
    public void deleteRestEndpoint(String key, String name, String username) {
        MqttProvider provider = getProvider(key);
        MqttProviderRestEndpoint endpoint = restEndpointRepository.findByProviderIdAndName(provider.getId(), name)
                .orElseThrow(() -> new ProviderNotFoundException(
                        "REST endpoint '" + name + "' not found for provider '" + key + "'"));
        restEndpointRepository.delete(endpoint);
        log.info("REST endpoint '{}' for provider '{}' deleted by {}", name, key, username);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Checks a message topic's QoS, retain flag and message expiry. Retain
     * and expiry are MQTT 5 settings for publish topics: they need a
     * {@link MqttVersion#V5} provider, which an {@code ETX_CONNECTION}
     * provider never is, and a retained topic must also expire so a stale
     * message can't stay on the broker forever.
     *
     * @throws IllegalArgumentException if a setting is out of range or not
     *                                  allowed for the provider or direction
     */
    static void validatePublishSettings(MqttProvider provider, MessageTopicDirection direction, int qos,
            boolean retain, Integer messageExpirySeconds) {
        if (qos < 0 || qos > MAX_QOS) {
            throw new IllegalArgumentException("qos must be 0, 1 or 2");
        }
        if (messageExpirySeconds != null && messageExpirySeconds <= 0) {
            throw new IllegalArgumentException("messageExpirySeconds must be above 0; omit it for no expiry");
        }
        if (!retain && messageExpirySeconds == null) {
            return;
        }
        String setting = retain ? "retain" : "messageExpirySeconds";
        if (direction != MessageTopicDirection.PUBLISH) {
            throw new IllegalArgumentException(setting + " applies to PUBLISH topics only");
        }
        if (provider.getConnectionSource() == ConnectionSource.ETX_CONNECTION) {
            throw new IllegalArgumentException(
                    "ETX_CONNECTION providers use MQTT 3.1.1 and can't have " + setting + " topics");
        }
        if (provider.getMqttVersion() != MqttVersion.V5) {
            throw new IllegalArgumentException(setting + " requires an MQTT 5 provider; provider '"
                    + provider.getProviderKey() + "' has mqttVersion " + provider.getMqttVersion());
        }
        if (retain && messageExpirySeconds == null) {
            throw new IllegalArgumentException("a retained topic needs messageExpirySeconds");
        }
    }

    /**
     * Checks that a provider keeps MQTT 5 while any of its message topics
     * uses retain or a message expiry.
     *
     * @param provider   the provider, before the change; a new provider has
     *                   no topics
     * @param newVersion the version it is being set to
     * @throws ProviderConfigurationConflictException if it would leave such
     *                                                topics on a 3.1.1
     *                                                provider
     */
    private void requireNoMqttV5Topics(MqttProvider provider, MqttVersion newVersion) {
        if (newVersion == MqttVersion.V5 || provider.getId() == null) {
            return;
        }
        List<String> problems = messageTopicRepository
                .findAllByProviderIdOrderByDirectionAscMessageCodeAsc(provider.getId()).stream()
                .filter(MqttProviderMessageTopic::requiresMqttV5)
                .map(topic -> topic.getDirection() + " " + topic.getMessageCode()
                        + (Boolean.TRUE.equals(topic.getRetain()) ? " (retain)" : " (messageExpirySeconds)"))
                .toList();
        if (!problems.isEmpty()) {
            throw new ProviderConfigurationConflictException("Setting mqttVersion to " + newVersion
                    + " would break message topics that need MQTT 5: " + String.join("; ", problems)
                    + ". Clear their retain and messageExpirySeconds first");
        }
    }

    /**
     * Checks the active rules and message topics against candidate variable
     * values.
     *
     * @throws ProviderConfigurationConflictException if any would break
     */
    private void requireRulesValid(MqttProvider provider, Map<String, List<String>> variables, String change) {
        List<String> problems = new ArrayList<>();
        for (MqttProviderAclRule rule : aclRuleRepository
                .findAllByProviderIdAndIsActiveTrueOrderByNameAsc(provider.getId())) {
            try {
                TopicTemplateValidator.validateRule(rule.getPublishTopics(), rule.getSubscribeTopics(),
                        rule.geohashSpec(), rule.getSubscribeLimit(), variables);
            } catch (IllegalArgumentException e) {
                problems.add("rule '" + rule.getName() + "': " + e.getMessage());
            }
        }
        problems.addAll(MessageTopicCoverage.problems(
                messageTopicRepository.findAllByProviderIdOrderByDirectionAscMessageCodeAsc(provider.getId()),
                variables, resolvedRules(provider, variables, null), checksCoverage(provider)));
        if (!problems.isEmpty()) {
            throw new ProviderConfigurationConflictException(change + " would break " + String.join("; ", problems));
        }
    }

    /**
     * Checks the provider's message topics against a candidate set of rules.
     *
     * @throws ProviderConfigurationConflictException if a topic would no
     *                                                longer be allowed
     */
    private void requireMessageTopicsCovered(MqttProvider provider, Map<String, List<String>> variables,
            List<ResolvedRule> rules, String change) {
        List<String> problems = MessageTopicCoverage.problems(
                messageTopicRepository.findAllByProviderIdOrderByDirectionAscMessageCodeAsc(provider.getId()),
                variables, rules, checksCoverage(provider));
        if (!problems.isEmpty()) {
            throw new ProviderConfigurationConflictException(change + " would break " + String.join("; ", problems));
        }
    }

    /**
     * @param excludedName a rule to leave out, or {@code null}
     * @return the provider's active rules resolved with {@code variables};
     *         rules that can't be resolved are left out (they are reported
     *         separately)
     */
    private List<ResolvedRule> resolvedRules(MqttProvider provider, Map<String, List<String>> variables,
            String excludedName) {
        List<ResolvedRule> rules = new ArrayList<>();
        for (MqttProviderAclRule rule : aclRuleRepository
                .findAllByProviderIdAndIsActiveTrueOrderByNameAsc(provider.getId())) {
            if (rule.getName().equals(excludedName)) {
                continue;
            }
            try {
                rules.add(ResolvedRule.of(rule, variables));
            } catch (IllegalArgumentException e) {
                log.debug("Rule '{}' skipped for message topic checks: {}", rule.getName(), e.getMessage());
            }
        }
        return rules;
    }

    /**
     * @return false for ETX, whose ACL rules come from Thingspace and aren't
     *         stored here
     */
    private static boolean checksCoverage(MqttProvider provider) {
        return provider.getConnectionSource() != ConnectionSource.ETX_CONNECTION;
    }

    private static void requireConnection(MqttProvider provider) {
        if (provider.getConnectionSource() == ConnectionSource.STATIC && Boolean.TRUE.equals(provider.getEnabled())
                && (provider.getMqttHost() == null || provider.getMqttProtocol() == null
                        || provider.getMqttPort() == null)) {
            throw new IllegalArgumentException(
                    "an enabled STATIC provider needs mqttHost, mqttProtocol and mqttPort");
        }
    }

    private static String normalizeProtocol(String protocol) {
        String value = strip(protocol);
        if (value == null) {
            return null;
        }
        value = value.toLowerCase(Locale.ROOT);
        if (!MQTT_PROTOCOLS.contains(value)) {
            throw new IllegalArgumentException("mqttProtocol must be one of tcp, ssl, ws or wss");
        }
        return value;
    }

    private static Integer requirePort(Integer port) {
        if (port != null && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("mqttPort must be between 1 and 65535");
        }
        return port;
    }

    public static String normalizeRestBaseUrl(String url) {
        return normalizeHttpUrl("restBaseUrl", url);
    }

    /**
     * Validates an absolute http(s) URL with a host and no user info, query or
     * fragment, and strips trailing slashes.
     *
     * @return the normalized URL, or {@code null} when blank
     */
    public static String normalizeHttpUrl(String field, String url) {
        String value = strip(url);
        if (value == null) {
            return null;
        }
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            // e's message quotes the URL, which may contain a password
            throw new IllegalArgumentException(field + " is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException(field + " must be an http or https URL");
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || value.length() > 1024) {
            throw new IllegalArgumentException(
                    field + " must have a host and no user info, query or fragment (at most 1024 characters)");
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    static String normalizeEndpointPath(String path) {
        String value = strip(path);
        if (value == null || !value.startsWith("/") || value.length() > 1024) {
            throw new IllegalArgumentException("path must start with '/' (at most 1024 characters)");
        }
        if (value.contains("?") || value.contains("#") || value.contains("\\") || value.contains("//")
                || value.contains("%") || value.chars().anyMatch(c -> c <= ' ' || c == 0x7f)) {
            throw new IllegalArgumentException(
                    "path must be a plain path: no query, fragment, '\\', '//', '%' or whitespace");
        }
        for (String segment : value.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("path must not contain '.' or '..' segments");
            }
        }
        return value;
    }

    private static String methods(List<String> methods) {
        if (methods == null || methods.isEmpty()) {
            return "GET";
        }
        Set<String> requested = new LinkedHashSet<>();
        for (String method : methods) {
            String value = strip(method);
            if (value == null || !HTTP_METHODS.contains(value.toUpperCase(Locale.ROOT))) {
                throw new IllegalArgumentException("allowedMethods may only contain " + HTTP_METHODS);
            }
            requested.add(value.toUpperCase(Locale.ROOT));
        }
        List<String> ordered = new ArrayList<>(HTTP_METHODS);
        ordered.retainAll(requested);
        return String.join(",", ordered);
    }

    private static Set<ProviderRole> roles(List<String> names) {
        Set<ProviderRole> roles = EnumSet.noneOf(ProviderRole.class);
        if (names != null) {
            for (String name : names) {
                roles.add(ProviderRole.parse(name));
            }
        }
        return roles;
    }

    private static List<String> topics(String field, List<String> topics) {
        List<String> result = new ArrayList<>();
        if (topics == null) {
            return result;
        }
        for (String topic : topics) {
            if (topic == null || topic.isBlank() || topic.length() > MAX_TOPIC_LENGTH) {
                throw new IllegalArgumentException(field + " topics must be non-blank (at most "
                        + MAX_TOPIC_LENGTH + " characters)");
            }
            result.add(topic);
        }
        return result;
    }

    private static GeohashTopicSpec normalizeSpec(GeohashTopicSpec requested) {
        GeohashTopicSpec spec = new GeohashTopicSpec();
        if (requested != null) {
            if (requested.getSymbol() != null) {
                spec.setSymbol(requested.getSymbol());
            }
            if (requested.getLevels() != null) {
                spec.setLevels(requested.getLevels());
            }
            if (requested.getPublishPrecision() != null) {
                spec.setPublishPrecision(requested.getPublishPrecision());
            }
            if (requested.getSubscribePrecision() != null) {
                spec.setSubscribePrecision(requested.getSubscribePrecision());
            }
            if (requested.getSubscribeGridRadius() != null) {
                spec.setSubscribeGridRadius(requested.getSubscribeGridRadius());
            }
        }
        if (spec.getSymbol().isEmpty() || spec.getSymbol().length() > MAX_SYMBOL_LENGTH) {
            throw new IllegalArgumentException("geohash symbol must be 1-" + MAX_SYMBOL_LENGTH + " characters");
        }
        return spec;
    }

    private static void requirePositive(String field, Integer value) {
        if (value != null && value < 1) {
            throw new IllegalArgumentException(field + " must be at least 1 when set");
        }
    }

    private static String strip(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }
}
