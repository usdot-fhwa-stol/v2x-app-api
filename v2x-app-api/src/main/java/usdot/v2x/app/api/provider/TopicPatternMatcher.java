package usdot.v2x.app.api.provider;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Checks whether an ACL topic pattern allows a topic, both written in the
 * ACL template syntax with variables already resolved (see
 * {@link TopicTemplateValidator}).
 * <p>
 * Levels are compared one by one:
 * <ul>
 * <li>ACL {@code #} allows the rest of the topic, including none of it;</li>
 * <li>ACL {@code +} or {@code *} allows any one level, except the geohash
 * token (which stands for several levels) and {@code #};</li>
 * <li>the geohash token only matches the geohash token;</li>
 * <li>otherwise every {@code |} alternative of the topic's level must be one
 * of the ACL level's alternatives.</li>
 * </ul>
 * A topic wildcard is only allowed by an ACL wildcard of at least the same
 * reach.
 */
public final class TopicPatternMatcher {

    private static final String LEVEL_SEPARATOR = "/";
    private static final String ALTERNATIVE_SEPARATOR = "\\|";
    private static final String MULTI_LEVEL_WILDCARD = "#";
    private static final Set<String> SINGLE_LEVEL_WILDCARDS = Set.of("+", "*");

    private TopicPatternMatcher() {
    }

    /**
     * @param aclTopic      resolved ACL topic pattern
     * @param topic         resolved topic to check
     * @param geohashSymbol the rule's geohash token, e.g. {@code @}
     * @return true when every topic the app derives from {@code topic} is
     *         allowed by {@code aclTopic}
     */
    public static boolean covers(String aclTopic, String topic, String geohashSymbol) {
        if (aclTopic == null || topic == null) {
            return false;
        }
        String[] acl = aclTopic.split(LEVEL_SEPARATOR, -1);
        String[] levels = topic.split(LEVEL_SEPARATOR, -1);
        for (int i = 0; i < acl.length; i++) {
            if (MULTI_LEVEL_WILDCARD.equals(acl[i])) {
                return true;
            }
            if (i >= levels.length || !levelCovers(acl[i], levels[i], geohashSymbol)) {
                return false;
            }
        }
        return acl.length == levels.length;
    }

    private static boolean levelCovers(String acl, String level, String geohashSymbol) {
        if (acl.equals(geohashSymbol) || level.equals(geohashSymbol)) {
            return acl.equals(level);
        }
        if (MULTI_LEVEL_WILDCARD.equals(level)) {
            return false;
        }
        if (SINGLE_LEVEL_WILDCARDS.contains(acl)) {
            return true;
        }
        if (SINGLE_LEVEL_WILDCARDS.contains(level)) {
            return false;
        }
        Set<String> allowed = new HashSet<>(Arrays.asList(acl.split(ALTERNATIVE_SEPARATOR, -1)));
        return allowed.containsAll(Arrays.asList(level.split(ALTERNATIVE_SEPARATOR, -1)));
    }
}
