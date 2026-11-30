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
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.dto.provider.TopicVariableResponse;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderAclRule;
import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;
import usdot.v2x.app.api.models.provider.MqttProviderTopicVariable;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.ProviderConfigurationConflictException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicTemplateResolver;
import usdot.v2x.app.api.provider.TopicTemplateValidator;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderTopicVariableRepository;

/**
 * Admin operations on MQTT providers and their ACL rules, topic variables and
 * REST proxy endpoints. Validation failures throw
 * {@link IllegalArgumentException} (HTTP 400); missing records throw
 * {@link ProviderNotFoundException} (404); changes that would break an
 * existing ACL rule throw {@link ProviderConfigurationConflictException} (409).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderAdminService {

    static final Pattern PROVIDER_KEY = Pattern.compile("^[a-z0-9-]{1,64}$");
    static final Pattern PROVIDER_TYPE = Pattern.compile("^[A-Z][A-Z0-9_]{0,31}$");
    static final Pattern PAYLOAD_FORMAT = Pattern.compile("^[A-Za-z0-9_]{1,64}$");
    static final Pattern VARIABLE_NAME = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");
    static final Pattern ENDPOINT_NAME = Pattern.compile("^[a-z0-9-]{1,64}$");
    static final Set<String> MQTT_PROTOCOLS = Set.of("tcp", "ssl", "ws", "wss");
    static final List<String> HTTP_METHODS = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
    private static final int MAX_TOPIC_LENGTH = 1024;
    private static final int MAX_SYMBOL_LENGTH = 8;

    private final MqttProviderRepository providerRepository;
    private final MqttProviderAclRuleRepository aclRuleRepository;
    private final MqttProviderTopicVariableRepository topicVariableRepository;
    private final MqttProviderRestEndpointRepository restEndpointRepository;
    private final TopicVariableService topicVariableService;

    // ---------------------------------------------------------------- providers

    public List<MqttProvider> listProviders() {
        return providerRepository.findAllByIsActiveTrueOrderByPriorityAscProviderKeyAsc();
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
     * deleted). Omitted optional fields take their defaults.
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
        String payloadFormat = strip(request.getPayloadFormat());
        if (payloadFormat == null || !PAYLOAD_FORMAT.matcher(payloadFormat).matches()) {
            throw new IllegalArgumentException("payloadFormat must be 1-64 letters, digits or '_'");
        }

        provider.setDisplayName(displayName);
        provider.setProviderType(type);
        provider.setPriority(request.getPriority() == null ? 100 : request.getPriority());
        provider.setEnabled(request.getEnabled() == null || request.getEnabled());
        provider.setConnectionSource(
                request.getConnectionSource() == null ? ConnectionSource.STATIC : request.getConnectionSource());
        provider.setMqttHost(strip(request.getMqttHost()));
        provider.setMqttProtocol(normalizeProtocol(request.getMqttProtocol()));
        provider.setMqttPort(requirePort(request.getMqttPort()));
        provider.setTlsEnabled(request.getTlsEnabled() != null && request.getTlsEnabled());
        provider.setMqttAuthType(request.getMqttAuthType());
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
     * variables.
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

        TopicTemplateValidator.validateRule(publish, subscribe, spec, request.getSubscribeLimit(),
                topicVariableService.effectiveVariables(provider));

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
     * Soft-deletes an ACL rule.
     */
    @Transactional
    public void deleteRule(String key, String name, String username) {
        MqttProvider provider = getProvider(key);
        MqttProviderAclRule rule = aclRuleRepository.findByProviderIdAndName(provider.getId(), name)
                .filter(MqttProviderAclRule::getIsActive)
                .orElseThrow(() -> new ProviderNotFoundException(
                        "ACL rule '" + name + "' not found for provider '" + key + "'"));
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
     * Rejected if any active rule would become invalid with the new values.
     */
    @Transactional
    public TopicVariableResponse setVariable(String key, String name, List<String> values, String username) {
        MqttProvider provider = getProvider(key);
        if (name == null || !VARIABLE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "variable name must start with a letter and contain only letters, digits or '_' (at most 64)");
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
     * Rejected if any active rule would become invalid without it.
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
        if (!problems.isEmpty()) {
            throw new ProviderConfigurationConflictException(change + " would break " + String.join("; ", problems));
        }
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
            throw new IllegalArgumentException(field + " is not a valid URL", e);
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
