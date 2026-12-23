package usdot.v2x.app.api.provider;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;
import usdot.v2x.app.api.models.provider.ConnectionSource;

/**
 * Validates provider ACL topic templates.
 * <p>
 * Templates use ETX ACL syntax plus a geohash token:
 * <ul>
 * <li>{@code @} (configurable) - a whole level that expands to the
 * {@code /}-delimited geohash path</li>
 * <li>{@code |} - alternatives within one level, expanded by the app into one
 * topic per alternative</li>
 * <li>{@code +} / {@code *} - single-level wildcards ({@code *} is the ETX form)</li>
 * <li>{@code #} - multi-level wildcard, last level only</li>
 * <li>{@code {name}} - a whole level replaced server-side by a per-provider
 * topic variable (for example {@code {subscribeAgency}} becomes {@code DDOT|Raven}) before
 * the rules are returned to the app; see {@link TopicTemplateResolver}</li>
 * </ul>
 * {@code {senderId}} is reserved: it is allowed only in publish templates, and the
 * publisher replaces it with its own ID (for example an intersection ID).
 * Publish templates may not contain wildcards. All methods throw
 * {@link IllegalArgumentException}, which the global exception handler maps to
 * HTTP 400.
 */
public final class TopicTemplateValidator {

    /**
     * Reserved placeholder for the publisher's own ID. The API leaves it in the
     * topic and the publisher replaces it, so it can't be a topic variable.
     */
    public static final String SENDER_ID = "senderId";

    private static final Set<String> ETX_CLIENT_LEVELS = Set.of("${clientType}", "${clientSubtype}");

    static final int MAX_LEVELS = 12;
    static final int MAX_GRID_RADIUS = 2;

    private static final String LEVEL_SEPARATOR = "/";
    private static final String ALTERNATIVE_SEPARATOR = "|";
    private static final String SINGLE_LEVEL_WILDCARD = "+";
    private static final String ETX_SINGLE_LEVEL_WILDCARD = "*";
    private static final String MULTI_LEVEL_WILDCARD = "#";
    private static final Set<String> WILDCARDS = Set.of(SINGLE_LEVEL_WILDCARD, ETX_SINGLE_LEVEL_WILDCARD,
            MULTI_LEVEL_WILDCARD);
    private static final String PLACEHOLDER_OPEN = "{";
    private static final String PLACEHOLDER_CLOSE = "}";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z][A-Za-z0-9_]*)}");
    private static final Set<String> RESERVED_SYMBOLS = Set.of(LEVEL_SEPARATOR, ALTERNATIVE_SEPARATOR,
            SINGLE_LEVEL_WILDCARD, ETX_SINGLE_LEVEL_WILDCARD, MULTI_LEVEL_WILDCARD, PLACEHOLDER_OPEN,
            PLACEHOLDER_CLOSE);

    private TopicTemplateValidator() {
    }

    /**
     * Validates a complete ACL rule.
     *
     * @param publish        publish topic templates (may be empty)
     * @param subscribe      subscribe topic templates (may be empty)
     * @param spec           geohash expansion rules
     * @param subscribeLimit maximum number of MQTT subscriptions the app may open,
     *                       or {@code null} for no limit
     */
    public static void validateRule(Collection<String> publish, Collection<String> subscribe,
            GeohashTopicSpec spec, Integer subscribeLimit) {
        validateSpec(spec);
        List<String> errors = new ArrayList<>();
        if (publish != null) {
            for (String topic : publish) {
                collectErrors(topic, spec, true, ConnectionSource.STATIC, errors);
            }
        }
        if (subscribe != null) {
            for (String topic : subscribe) {
                collectErrors(topic, spec, false, ConnectionSource.STATIC, errors);
            }
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }

        if (subscribeLimit != null && subscribe != null) {
            requireWithinLimit(subscribeLimit, expandedSubscriptionCount(subscribe, spec));
        }
    }

    private static void requireWithinLimit(int subscribeLimit, int required) {
        if (subscribeLimit < required) {
            throw new IllegalArgumentException("subscribeLimit " + subscribeLimit
                    + " is lower than the " + required + " subscriptions the subscribe topics expand to");
        }
    }

    /**
     * Validates a complete ACL rule whose templates use topic variables. The
     * templates are checked as written, then resolved with {@code variables}
     * so that the subscribe limit is compared against the subscriptions the
     * app actually opens (a variable with several values adds {@code |}
     * alternatives).
     *
     * @param variables topic variable values, keyed by variable name
     * @throws IllegalArgumentException if the rule is invalid, including when
     *                                  a template uses a variable with no values
     */
    public static void validateRule(Collection<String> publish, Collection<String> subscribe,
            GeohashTopicSpec spec, Integer subscribeLimit, Map<String, List<String>> variables) {
        validateRule(publish, subscribe, spec, null);
        List<String> resolvedSubscribe;
        try {
            if (publish != null) {
                TopicTemplateResolver.resolve(publish, variables, spec);
            }
            resolvedSubscribe = subscribe == null ? List.of() : TopicTemplateResolver.resolve(subscribe, variables, spec);
        } catch (TopicTemplateResolver.UnresolvedTopicVariableException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        if (subscribeLimit != null) {
            requireWithinLimit(subscribeLimit, expandedSubscriptionCount(resolvedSubscribe, spec));
        }
    }

    /**
     * Validates the geohash expansion rules.
     */
    public static void validateSpec(GeohashTopicSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("geohash spec is required");
        }
        String symbol = spec.getSymbol();
        if (symbol == null || symbol.isBlank() || RESERVED_SYMBOLS.stream().anyMatch(symbol::contains)) {
            throw new IllegalArgumentException("geohash symbol must be non-blank and must not contain / | + * # { }");
        }
        Integer levels = spec.getLevels();
        if (levels == null || levels < 1 || levels > MAX_LEVELS) {
            throw new IllegalArgumentException("geohash levels must be between 1 and " + MAX_LEVELS);
        }
        requirePrecision("publishPrecision", spec.getPublishPrecision(), levels);
        requirePrecision("subscribePrecision", spec.getSubscribePrecision(), levels);
        Integer radius = spec.getSubscribeGridRadius();
        if (radius == null || radius < 0 || radius > MAX_GRID_RADIUS) {
            throw new IllegalArgumentException("subscribeGridRadius must be between 0 and " + MAX_GRID_RADIUS);
        }
    }

    /**
     * Validates one publish topic template.
     */
    public static void validatePublishTopic(String topic, GeohashTopicSpec spec) {
        validatePublishTopic(topic, spec, ConnectionSource.STATIC);
    }

    public static void validatePublishTopic(String topic, GeohashTopicSpec spec, ConnectionSource source) {
        validateTopic(topic, spec, true, source);
    }

    /**
     * Validates one subscribe topic template.
     */
    public static void validateSubscribeTopic(String topic, GeohashTopicSpec spec) {
        validateTopic(topic, spec, false, ConnectionSource.STATIC);
    }

    /**
     * Counts the MQTT subscriptions the app opens for the given subscribe
     * templates: each template contributes the product of its {@code |}
     * alternatives, multiplied by the grid cell count when it contains the
     * geohash token.
     */
    public static int expandedSubscriptionCount(Collection<String> subscribe, GeohashTopicSpec spec) {
        int total = 0;
        for (String topic : subscribe) {
            int count = 1;
            boolean hasGeohash = false;
            for (String level : topic.split(LEVEL_SEPARATOR, -1)) {
                if (level.equals(spec.getSymbol())) {
                    hasGeohash = true;
                } else {
                    count *= level.split("\\" + ALTERNATIVE_SEPARATOR, -1).length;
                }
            }
            total += hasGeohash ? count * spec.subscribeCellCount() : count;
        }
        return total;
    }

    private static void validateTopic(String topic, GeohashTopicSpec spec, boolean publish,
            ConnectionSource source) {
        validateSpec(spec);
        List<String> errors = new ArrayList<>();
        collectErrors(topic, spec, publish, source, errors);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    private static void collectErrors(String topic, GeohashTopicSpec spec, boolean publish,
            ConnectionSource source, List<String> errors) {
        String kind = publish ? "publish" : "subscribe";
        if (topic == null || topic.isBlank()) {
            errors.add(kind + " topic must not be blank");
            return;
        }
        String prefix = kind + " topic '" + topic + "': ";
        if (!topic.equals(topic.strip())) {
            errors.add(prefix + "must not have leading or trailing whitespace");
        }

        String symbol = spec.getSymbol();
        String[] levels = topic.split(LEVEL_SEPARATOR, -1);
        int geohashLevels = 0;
        for (int i = 0; i < levels.length; i++) {
            String level = levels[i];
            boolean last = i == levels.length - 1;

            if (level.isEmpty()) {
                errors.add(prefix + "must not contain empty levels or leading/trailing '/'");
                continue;
            }
            if (level.equals(symbol)) {
                geohashLevels++;
                continue;
            }
            if (publish && source == ConnectionSource.ETX_CONNECTION && ETX_CLIENT_LEVELS.contains(level)) {
                continue;
            }
            if (isPlaceholder(level)) {
                if (!publish && SENDER_ID.equals(placeholderName(level))) {
                    errors.add(prefix + "{" + SENDER_ID + "} is only allowed in publish topics");
                }
                continue;
            }
            if (level.contains(PLACEHOLDER_OPEN) || level.contains(PLACEHOLDER_CLOSE)) {
                errors.add(prefix + "placeholders must be written as {name} and occupy a whole level"
                        + " (only ETX_CONNECTION publish topics also allow ${clientType} and ${clientSubtype})");
                continue;
            }
            if (level.contains(symbol)) {
                errors.add(prefix + "'" + symbol + "' must occupy a whole level");
                continue;
            }
            if (WILDCARDS.contains(level)) {
                if (publish) {
                    errors.add(prefix + "publish topics must not contain wildcards");
                } else if (MULTI_LEVEL_WILDCARD.equals(level) && !last) {
                    errors.add(prefix + "'#' is only allowed as the last level");
                }
                continue;
            }
            for (String alternative : level.split("\\" + ALTERNATIVE_SEPARATOR, -1)) {
                if (alternative.isEmpty()) {
                    errors.add(prefix + "'|' alternatives must not be empty");
                } else if (WILDCARDS.stream().anyMatch(alternative::contains)) {
                    errors.add(prefix + "wildcards must occupy a whole level");
                }
            }
        }
        if (geohashLevels > 1) {
            errors.add(prefix + "'" + symbol + "' may appear at most once");
        }
    }

    /**
     * @return true when the level is a whole-level topic variable such as {@code {subscribeAgency}}
     */
    static boolean isPlaceholder(String level) {
        return PLACEHOLDER.matcher(level).matches();
    }

    /**
     * @return the variable name of a placeholder level, e.g. {@code subscribeAgency} for {@code {subscribeAgency}}
     */
    static String placeholderName(String level) {
        return level.substring(1, level.length() - 1);
    }

    /**
     * Validates a topic variable value: it must be usable as one literal topic
     * level, so it may not contain separators, wildcards, alternatives, braces
     * or the geohash symbol.
     */
    public static void validateVariableValue(String name, String value, GeohashTopicSpec spec) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException("topic variable '" + name + "' must be a non-blank value without surrounding whitespace");
        }
        if (RESERVED_SYMBOLS.stream().anyMatch(value::contains)
                || (spec != null && spec.getSymbol() != null && value.contains(spec.getSymbol()))) {
            throw new IllegalArgumentException("topic variable '" + name + "' value '" + value
                    + "' must be a single literal topic level (no / | + * # { } or geohash symbol)");
        }
    }

    private static void requirePrecision(String name, Integer precision, int levels) {
        if (precision == null || precision < 1 || precision > levels) {
            throw new IllegalArgumentException(name + " must be between 1 and levels (" + levels + ")");
        }
    }
}
