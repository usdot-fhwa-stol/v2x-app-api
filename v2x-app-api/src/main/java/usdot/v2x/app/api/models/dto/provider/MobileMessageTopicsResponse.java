package usdot.v2x.app.api.models.dto.provider;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.MqttProviderMessageTopic;
import usdot.v2x.app.api.models.provider.PayloadEncoding;
import usdot.v2x.app.api.models.provider.PayloadFormat;

/**
 * The topic, payload format and payload encoding for each message type the
 * caller may publish or subscribe to on a provider, with variables resolved.
 * <p>
 * The admin counterpart is {@link MessageTopicResponse}: one stored entry,
 * with its template unresolved, the stored payload format (null when
 * inherited) and audit fields. This view lists only the topics the caller's
 * ACL rules allow, grouped by direction.
 */
@Data
@Schema(description = "Topic and payload settings per message type, variables resolved")
public class MobileMessageTopicsResponse {

    @Schema(example = "av")
    private String provider;
    @Schema(description = "Where to publish each message type, sorted by message type")
    private List<MessageTopic> publish = new ArrayList<>();
    @Schema(description = "What to subscribe to for each message type, sorted by message type")
    private List<MessageTopic> subscribe = new ArrayList<>();

    /** One message type's topic. */
    @Data
    @Schema(description = "Topic for one message type")
    public static class MessageTopic {
        @Schema(description = "J2735 message type code", example = "MAP")
        private String messageType;
        @Schema(description = "J2735 DSRCmsgID", example = "18")
        private Integer messageId;
        @Schema(description = "Topic with variables resolved; the app replaces '@' with the geohash path and, "
                + "for subscriptions, expands '|' alternatives. In publish topics the publisher replaces "
                + "{senderId} with its own ID. ETX_CONNECTION publish topics also preserve ${clientType} and "
                + "${clientSubtype} for the client to replace with its registered type and subtype.", example = "MAP/unsigned/J2735/DDOT|Raven/+")
        private String topic;
        @Schema(example = "UNSIGNED_UPER")
        private PayloadFormat payloadFormat;
        @Schema(description = "BINARY: the encoded bytes as-is; HEX: the bytes as a hex string", example = "HEX")
        private PayloadEncoding payloadEncoding;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "How to expand '@', from the ACL rule that allows the topic; omitted for topics "
                + "without '@' and for ETX")
        private GeohashTopicSpec geohash;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "MQTT QoS 1 or 2; omitted for QoS 0", example = "1")
        private Integer qos;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Publish only: true to send as an MQTT retained message; omitted when false", example = "true")
        private Boolean retain;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Publish only: MQTT 5 message expiry in seconds; omitted when there is none", example = "86400")
        private Integer messageExpirySeconds;

        /**
         * Sets {@link #qos}, {@link #retain} and {@link #messageExpirySeconds}
         * from a stored topic, leaving each {@code null} (omitted) when it has
         * its default (QoS 0, not retained, no expiry), so clients that don't
         * know these fields see the same response as before.
         *
         * @param topic the stored topic
         */
        public void applyPublishSettings(MqttProviderMessageTopic topic) {
            Integer storedQos = topic.getQos();
            this.qos = storedQos == null || storedQos == 0 ? null : storedQos;
            this.retain = Boolean.TRUE.equals(topic.getRetain()) ? Boolean.TRUE : null;
            this.messageExpirySeconds = topic.getMessageExpirySeconds();
        }
    }
}
