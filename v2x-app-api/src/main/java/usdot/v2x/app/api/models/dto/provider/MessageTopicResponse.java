package usdot.v2x.app.api.models.dto.provider;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.J2735MessageId;
import usdot.v2x.app.api.models.provider.MessageTopicDirection;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderMessageTopic;
import usdot.v2x.app.api.models.provider.PayloadEncoding;
import usdot.v2x.app.api.models.provider.PayloadFormat;

/**
 * Admin view of a message topic: the stored template, unresolved.
 */
@Data
@JsonInclude(JsonInclude.Include.ALWAYS)
@Schema(description = "Topic for one message type and direction (admin view, template unresolved)")
public class MessageTopicResponse {

    private MessageTopicDirection direction;
    @Schema(example = "MAP")
    private String messageType;
    @Schema(description = "J2735 DSRCmsgID", example = "18")
    private Integer messageId;
    @Schema(description = "Stored template. Publish topics preserve {senderId} and, for ETX_CONNECTION only, "
            + "${clientType} and ${clientSubtype}.", example = "MAP/unsigned/J2735/{subscribeAgency}/+")
    private String topic;
    @Schema(description = "Stored payload format; null means the provider's")
    private PayloadFormat payloadFormat;
    @Schema(description = "Payload format the app uses", example = "UNSIGNED_UPER")
    private PayloadFormat effectivePayloadFormat;
    private PayloadEncoding payloadEncoding;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "MQTT QoS: 0, 1 or 2", example = "1")
    private Integer qos;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "PUBLISH only: sent as an MQTT retained message", example = "true")
    private Boolean retain;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "PUBLISH only: MQTT 5 message expiry in seconds; omitted when there is none", example = "86400")
    private Integer messageExpirySeconds;
    private Instant createdAt;
    private String createdBy;
    private Instant updatedAt;
    private String updatedBy;

    /**
     * Builds the admin view of a stored message topic.
     *
     * @param topic     the stored topic
     * @param provider  its provider, for the effective payload format
     * @param messageId the topic's J2735 message ID, or {@code null} if unknown
     * @return the response
     */
    public static MessageTopicResponse from(MqttProviderMessageTopic topic, MqttProvider provider,
            J2735MessageId messageId) {
        MessageTopicResponse response = new MessageTopicResponse();
        response.setDirection(topic.getDirection());
        response.setMessageType(topic.getMessageCode());
        response.setMessageId(messageId == null ? null : messageId.getMessageId());
        response.setTopic(topic.getTopic());
        response.setPayloadFormat(topic.getPayloadFormat());
        response.setEffectivePayloadFormat(topic.effectivePayloadFormat(provider));
        response.setPayloadEncoding(topic.getPayloadEncoding());
        response.setQos(topic.getQos());
        response.setRetain(topic.getRetain());
        response.setMessageExpirySeconds(topic.getMessageExpirySeconds());
        response.setCreatedAt(topic.getCreatedAt());
        response.setCreatedBy(topic.getCreatedBy());
        response.setUpdatedAt(topic.getUpdatedAt());
        response.setUpdatedBy(topic.getUpdatedBy());
        return response;
    }
}
