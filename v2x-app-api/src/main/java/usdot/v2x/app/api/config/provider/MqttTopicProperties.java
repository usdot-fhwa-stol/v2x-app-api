package usdot.v2x.app.api.config.provider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * Default values for {@code {name}} placeholders in provider ACL topic
 * templates, keyed by provider key then placeholder name. Each placeholder holds
 * an ordered list of values (for AV, agency names such as {@code DDOT}), not
 * topics. Comma-separated strings bind to a list:
 *
 * <pre>
 * mqtt:
 *   topic-variables:
 *     av:
 *       "[publishAgency]": ${AV_PUBLISH_AGENCIES:DDOT}
 *       "[subscribeAgency]": ${AV_SUBSCRIBE_AGENCIES:DDOT,Raven}
 * </pre>
 *
 * Spring binds this once at startup from {@code application.yml}, which reads
 * the environment variables. It is not changed at runtime: per-provider values
 * set through the v3 admin API are stored in {@code mqtt_provider_topic_variables}
 * and take precedence over these defaults.
 * <p>
 * Placeholder names are camelCase, so they are written in bracket notation to
 * keep their case when bound.
 */
@Data
@Component
@ConfigurationProperties(prefix = "mqtt")
public class MqttTopicProperties {

    private Map<String, Map<String, List<String>>> topicVariables = new LinkedHashMap<>();

    /**
     * @return a copy of the configured variables for the provider, or an empty map
     */
    public Map<String, List<String>> getTopicVariables(String providerKey) {
        Map<String, List<String>> variables = topicVariables.get(providerKey);
        if (variables == null) {
            return Map.of();
        }
        Map<String, List<String>> copy = new LinkedHashMap<>();
        variables.forEach((name, values) -> copy.put(name, values == null ? List.of() : List.copyOf(values)));
        return copy;
    }
}
