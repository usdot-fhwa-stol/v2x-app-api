package usdot.v2x.app.api.provider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;
import usdot.v2x.app.api.models.provider.MessageTopicDirection;
import usdot.v2x.app.api.models.provider.MqttProviderAclRule;
import usdot.v2x.app.api.models.provider.MqttProviderMessageTopic;

/**
 * Resolves message topics and checks them against a provider's ACL rules, so
 * the app is never told to use a topic the broker would reject. Shared by the
 * admin API (rejecting bad changes) and the mobile API (serving only covered
 * topics).
 */
public final class MessageTopicCoverage {

    private static final String ALTERNATIVE_SEPARATOR = "|";

    private MessageTopicCoverage() {
    }

    /**
     * An ACL rule's topics with every variable resolved.
     *
     * @param name          rule name, for messages
     * @param publish       resolved publish topics
     * @param subscribe     resolved subscribe topics
     * @param geohashSymbol the rule's geohash token
     */
    public record ResolvedRule(String name, List<String> publish, List<String> subscribe, String geohashSymbol) {

        /**
         * Resolves a stored rule.
         *
         * @throws IllegalArgumentException if the rule can't be resolved with
         *                                  {@code variables}
         */
        public static ResolvedRule of(MqttProviderAclRule rule, Map<String, List<String>> variables) {
            return of(rule.getName(), rule.getPublishTopics(), rule.getSubscribeTopics(), rule.geohashSpec(),
                    variables);
        }

        /**
         * Resolves a rule's templates.
         *
         * @throws IllegalArgumentException if a template can't be resolved with
         *                                  {@code variables}
         */
        public static ResolvedRule of(String name, List<String> publish, List<String> subscribe,
                GeohashTopicSpec spec, Map<String, List<String>> variables) {
            try {
                return new ResolvedRule(name, TopicTemplateResolver.resolve(publish, variables, spec),
                        TopicTemplateResolver.resolve(subscribe, variables, spec), spec.getSymbol());
            } catch (TopicTemplateResolver.UnresolvedTopicVariableException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
        }

        List<String> topics(MessageTopicDirection direction) {
            return direction == MessageTopicDirection.PUBLISH ? publish : subscribe;
        }
    }

    /**
     * Resolves a message topic's template. A publish topic must resolve to a
     * single topic, so a variable with several values is rejected there.
     *
     * @throws IllegalArgumentException if a variable has no value, or a publish
     *                                  topic resolves to alternatives
     */
    public static String resolve(MqttProviderMessageTopic topic, Map<String, List<String>> variables) {
        String resolved;
        try {
            resolved = TopicTemplateResolver.resolve(topic.getTopic(), variables, new GeohashTopicSpec());
        } catch (TopicTemplateResolver.UnresolvedTopicVariableException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        if (topic.getDirection() == MessageTopicDirection.PUBLISH && resolved.contains(ALTERNATIVE_SEPARATOR)) {
            throw new IllegalArgumentException("publish topic '" + topic.getTopic() + "' resolves to '" + resolved
                    + "'; a publish topic must be a single topic, so its variables may have only one value");
        }
        return resolved;
    }

    /**
     * @return true when at least one rule allows the resolved topic in the
     *         topic's direction
     */
    public static boolean covered(MessageTopicDirection direction, String resolvedTopic, List<ResolvedRule> rules) {
        return coveringRule(direction, resolvedTopic, rules).isPresent();
    }

    /**
     * @return the first rule that allows the resolved topic in the topic's
     *         direction
     */
    public static Optional<ResolvedRule> coveringRule(MessageTopicDirection direction, String resolvedTopic,
            List<ResolvedRule> rules) {
        for (ResolvedRule rule : rules) {
            for (String aclTopic : rule.topics(direction)) {
                if (TopicPatternMatcher.covers(aclTopic, resolvedTopic, rule.geohashSymbol())) {
                    return Optional.of(rule);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Checks message topics against rules.
     *
     * @param checkCoverage false to only check that the topics resolve (ETX,
     *                      whose rules aren't stored here)
     * @return one message per topic that can't be resolved or isn't allowed by
     *         any rule; empty when all are fine
     */
    public static List<String> problems(List<MqttProviderMessageTopic> topics, Map<String, List<String>> variables,
            List<ResolvedRule> rules, boolean checkCoverage) {
        List<String> problems = new ArrayList<>();
        for (MqttProviderMessageTopic topic : topics) {
            String label = "message topic " + topic.getDirection() + " " + topic.getMessageCode();
            try {
                String resolved = resolve(topic, variables);
                if (checkCoverage && !covered(topic.getDirection(), resolved, rules)) {
                    problems.add(label + ": '" + resolved + "' is not allowed by any active ACL rule");
                }
            } catch (IllegalArgumentException e) {
                problems.add(label + ": " + e.getMessage());
            }
        }
        return problems;
    }
}
