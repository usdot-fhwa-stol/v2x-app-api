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
    @Schema(example = "MAP/unsigned/J2735/{subscribeAgency}/@")
    private String topic;
    @Schema(description = "Stored payload format; null means the provider's")
    private PayloadFormat payloadFormat;
    @Schema(description = "Payload format the app uses", example = "UNSIGNED_UPER")
    private PayloadFormat effectivePayloadFormat;
    private PayloadEncoding payloadEncoding;
    private Instant createdAt;
    private String createdBy;
    private Instant updatedAt;
    private String updatedBy;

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
        response.setCreatedAt(topic.getCreatedAt());
        response.setCreatedBy(topic.getCreatedBy());
        response.setUpdatedAt(topic.getUpdatedAt());
        response.setUpdatedBy(topic.getUpdatedBy());
        return response;
    }
}
