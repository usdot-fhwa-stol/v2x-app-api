package usdot.v2x.app.api.models.provider;

import java.util.Locale;

/**
 * Whether the app publishes a message type to a topic or subscribes to it.
 */
public enum MessageTopicDirection {
    PUBLISH,
    SUBSCRIBE;

    /**
     * @return the direction named by {@code value}, ignoring case
     * @throws IllegalArgumentException if it names neither direction
     */
    public static MessageTopicDirection parse(String value) {
        if (value != null) {
            try {
                return valueOf(value.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                // fall through to the clearer message below
            }
        }
        throw new IllegalArgumentException("direction must be PUBLISH or SUBSCRIBE");
    }
}
