package usdot.v2x.app.api.broker;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates MQTT topic filters for broker ACL rules and retained message
 * policies, with the same rules the broker applies when it loads them.
 */
public final class BrokerTopicFilters {

    /** Longest topic filter, in characters (the column size). */
    public static final int MAX_LENGTH = 1024;

    /** Variables an ACL rule's topic filter may contain. */
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]*)}");

    private BrokerTopicFilters() {
    }

    /**
     * Checks a topic filter of an ACL rule. It may contain {@code ${username}} and
     * {@code ${clientid}}.
     *
     * @throws IllegalArgumentException when the filter is invalid
     */
    public static String validateAclFilter(String filter) {
        String f = validateCommon(filter, "topicFilter");
        Matcher m = VARIABLE.matcher(f);
        while (m.find()) {
            String name = m.group(1);
            if (!name.equals("username") && !name.equals("clientid")) {
                throw new IllegalArgumentException("topicFilter '" + f + "' uses unknown variable ${" + name
                        + "}; only ${username} and ${clientid} are supported");
            }
        }
        if (m.replaceAll("").contains("${")) {
            throw new IllegalArgumentException("topicFilter '" + f + "' has an unterminated '${'");
        }
        return f;
    }

    /**
     * Checks a topic filter of a retained message policy. Variables are not
     * allowed: retained messages don't belong to a client.
     *
     * @throws IllegalArgumentException when the filter is invalid
     */
    public static String validatePolicyFilter(String filter) {
        String f = validateCommon(filter, "topicFilter");
        if (f.contains("${")) {
            throw new IllegalArgumentException("topicFilter of a retained message policy can't use variables");
        }
        return f;
    }

    /**
     * Checks a topic filter used to list retained messages.
     *
     * @throws IllegalArgumentException when the filter is invalid
     */
    public static String validateQueryFilter(String filter) {
        return validateCommon(filter, "filter");
    }

    /**
     * Checks a topic name (no wildcards), e.g. of a retained message to delete.
     *
     * @throws IllegalArgumentException when the topic is invalid
     */
    public static String validateTopicName(String topic) {
        String t = validateCommon(topic, "topic");
        if (t.indexOf('+') >= 0 || t.indexOf('#') >= 0) {
            throw new IllegalArgumentException("topic '" + t + "' can't contain wildcards");
        }
        return t;
    }

    private static String validateCommon(String filter, String field) {
        if (filter == null || filter.isEmpty()) {
            throw new IllegalArgumentException(field + " is required");
        }
        if (filter.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(field + " is longer than " + MAX_LENGTH + " characters");
        }
        if (filter.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException(field + " can't contain NUL characters");
        }
        if (filter.toLowerCase(Locale.ROOT).startsWith("$share/")) {
            throw new IllegalArgumentException(field + " can't be a shared subscription ($share/...); "
                    + "rules apply to the filter after the group name");
        }
        String[] levels = filter.split("/", -1);
        for (int i = 0; i < levels.length; i++) {
            String level = levels[i];
            boolean hasWildcard = level.indexOf('+') >= 0 || level.indexOf('#') >= 0;
            if (hasWildcard && !level.equals("+") && !level.equals("#")) {
                throw new IllegalArgumentException(field + " '" + filter
                        + "': '+' and '#' must be a whole topic level");
            }
            if (level.equals("#") && i != levels.length - 1) {
                throw new IllegalArgumentException(field + " '" + filter + "': '#' must be the last topic level");
            }
        }
        return filter;
    }
}
