package usdot.v2x.app.api.provider;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;

/**
 * Replaces whole-level topic variables such as {@code {subscribeAgency}} in
 * provider ACL topic templates with their configured values, server-side,
 * before rules are returned to the mobile app. The geohash token ({@code @}),
 * {@code {senderId}} and wildcards are left for the client to expand.
 * ETX levels {@code ${clientType}} and {@code ${clientSubtype}} do not match
 * the whole-level {@code {name}} syntax and pass through literally.
 * <p>
 * A variable holds one or more values. Several values are joined with
 * {@code |}, so the app expands them as ordinary ETX alternatives:
 * {@code MAP/unsigned/J2735/{subscribeAgency}/+} with
 * {@code subscribeAgency=[DDOT, Raven]} resolves to
 * {@code MAP/unsigned/J2735/DDOT|Raven/+}.
 */
public final class TopicTemplateResolver {

    private static final String LEVEL_SEPARATOR = "/";
    private static final String ALTERNATIVE_SEPARATOR = "|";

    private TopicTemplateResolver() {
    }

    /**
     * Resolves every template in order.
     *
     * @throws UnresolvedTopicVariableException if a template uses a variable
     *                                          that has no values
     * @throws IllegalArgumentException         if a value is not a valid literal
     *                                          topic level, or values repeat
     */
    public static List<String> resolve(Collection<String> templates, Map<String, List<String>> variables,
            GeohashTopicSpec spec) {
        List<String> resolved = new ArrayList<>(templates.size());
        for (String template : templates) {
            resolved.add(resolve(template, variables, spec));
        }
        return resolved;
    }

    /**
     * Resolves one template.
     *
     * @see #resolve(Collection, Map, GeohashTopicSpec)
     */
    public static String resolve(String template, Map<String, List<String>> variables, GeohashTopicSpec spec) {
        if (template == null || !template.contains("{")) {
            return template;
        }
        String[] levels = template.split(LEVEL_SEPARATOR, -1);
        for (int i = 0; i < levels.length; i++) {
            if (TopicTemplateValidator.isPlaceholder(levels[i])) {
                String name = TopicTemplateValidator.placeholderName(levels[i]);
                if (TopicTemplateValidator.SENDER_ID.equals(name)) {
                    continue;
                }
                List<String> values = variables == null ? null : variables.get(name);
                if (values == null || values.isEmpty()) {
                    throw new UnresolvedTopicVariableException(name, template);
                }
                validateValues(name, values, spec);
                levels[i] = String.join(ALTERNATIVE_SEPARATOR, values);
            }
        }
        return String.join(LEVEL_SEPARATOR, levels);
    }

    /**
     * Validates a variable's values: at least one, each a valid literal topic
     * level, and no duplicates.
     *
     * @throws IllegalArgumentException if the values are invalid
     */
    public static void validateValues(String name, List<String> values, GeohashTopicSpec spec) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("topic variable '" + name + "' must have at least one value");
        }
        Set<String> seen = new HashSet<>();
        for (String value : values) {
            TopicTemplateValidator.validateVariableValue(name, value, spec);
            if (!seen.add(value)) {
                throw new IllegalArgumentException("topic variable '" + name + "' lists '" + value + "' more than once");
            }
        }
    }

    /**
     * @return the distinct variable names used by the templates, in order of
     *         first use
     */
    public static Set<String> placeholderNames(Collection<String> templates) {
        Set<String> names = new LinkedHashSet<>();
        for (String template : templates) {
            if (template == null) {
                continue;
            }
            for (String level : template.split(LEVEL_SEPARATOR, -1)) {
                if (TopicTemplateValidator.isPlaceholder(level)) {
                    names.add(TopicTemplateValidator.placeholderName(level));
                }
            }
        }
        return names;
    }

    /**
     * Thrown when a topic template references a variable with no configured
     * value. This is a server configuration problem, not a client error.
     */
    public static class UnresolvedTopicVariableException extends IllegalStateException {

        private final String variable;

        public UnresolvedTopicVariableException(String variable, String template) {
            super("Topic variable '{" + variable + "}' used in '" + template + "' has no configured value");
            this.variable = variable;
        }

        public String getVariable() {
            return variable;
        }
    }
}
