package usdot.v2x.app.api.provider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import usdot.v2x.app.api.config.provider.MqttTopicProperties;
import usdot.v2x.app.api.models.dto.provider.TopicVariableResponse;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderTopicVariable;
import usdot.v2x.app.api.repositories.provider.MqttProviderTopicVariableRepository;

/**
 * Works out the effective values of a provider's {@code {name}} topic
 * variables: an admin override stored in {@code mqtt_provider_topic_variables}
 * replaces the environment default ({@code mqtt.topic-variables}) for that
 * variable.
 */
@Service
@RequiredArgsConstructor
public class TopicVariableService {

    private final MqttTopicProperties topicProperties;
    private final MqttProviderTopicVariableRepository topicVariableRepository;

    /**
     * @return the effective values of every variable for the provider, keyed by
     *         name
     */
    public Map<String, List<String>> effectiveVariables(MqttProvider provider) {
        Map<String, List<String>> effective = new LinkedHashMap<>(defaults(provider));
        effective.putAll(overrides(provider));
        return effective;
    }

    /**
     * @return the environment defaults for the provider, keyed by name
     */
    public Map<String, List<String>> defaults(MqttProvider provider) {
        return topicProperties.getTopicVariables(provider.getProviderKey());
    }

    /**
     * @return the admin overrides for the provider, keyed by name, values in
     *         order
     */
    public Map<String, List<String>> overrides(MqttProvider provider) {
        Map<String, List<String>> overrides = new LinkedHashMap<>();
        for (MqttProviderTopicVariable row : topicVariableRepository
                .findAllByProviderIdOrderByNameAscValueOrderAsc(provider.getId())) {
            overrides.computeIfAbsent(row.getName(), name -> new ArrayList<>()).add(row.getValue());
        }
        return overrides;
    }

    /**
     * @return every variable with a default or an override, with its effective
     *         values and source
     */
    public List<TopicVariableResponse> describe(MqttProvider provider) {
        Map<String, List<String>> defaults = defaults(provider);
        Map<String, List<String>> overrides = overrides(provider);
        Map<String, TopicVariableResponse> described = new LinkedHashMap<>();
        defaults.forEach((name, values) -> described.put(name,
                new TopicVariableResponse(name, values, TopicVariableResponse.Source.DEFAULT, values)));
        overrides.forEach((name, values) -> described.put(name,
                new TopicVariableResponse(name, values, TopicVariableResponse.Source.OVERRIDE, defaults.get(name))));
        return new ArrayList<>(described.values());
    }
}
