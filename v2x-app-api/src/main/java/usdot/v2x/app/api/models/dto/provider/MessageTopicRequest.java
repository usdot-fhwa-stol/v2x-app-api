package usdot.v2x.app.api.models.dto.provider;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.PayloadEncoding;
import usdot.v2x.app.api.models.provider.PayloadFormat;

/**
 * Admin request to create or replace the topic for one message type and
 * direction.
 */
@Data
@Schema(description = "Create or replace the topic for one message type and direction")
public class MessageTopicRequest {

    @Schema(description = "Topic template, same syntax as ACL topics: '@' for the geohash, {name} for a topic variable. "
            + "Publish topics must resolve to a single topic (no '|' or wildcards). Must be allowed by an ACL rule "
            + "of the provider (not checked for ETX). Publishers replace {senderId} with their own ID. "
            + "Only ETX_CONNECTION publish topics may also use ${clientType} and ${clientSubtype} as whole levels. "
            + "The API preserves these for the client to replace with its registered type and subtype.", example = "MAP/unsigned/J2735/{subscribeAgency}/+", requiredMode = Schema.RequiredMode.REQUIRED)
    private String topic;

    @Schema(description = "Payload format for this message (UNSIGNED_UPER, IEEE1609_2_SIGNED_UPER or GEO_ROUTED_PROTO_UNSIGNED_UPER); omit to use the provider's", example = "UNSIGNED_UPER")
    private PayloadFormat payloadFormat;

    @Schema(description = "BINARY: the encoded bytes as-is; HEX: the bytes as a hex string", example = "HEX", defaultValue = "BINARY")
    private PayloadEncoding payloadEncoding;

    @Schema(description = "MQTT QoS: 0, 1 or 2", defaultValue = "0", example = "1")
    private Integer qos;

    @Schema(description = "PUBLISH only: send as an MQTT retained message, so a new subscriber gets the latest "
            + "message on the topic at once. Requires a V5 provider and messageExpirySeconds; not allowed for "
            + "ETX_CONNECTION providers", defaultValue = "false", example = "true")
    private Boolean retain;

    @Schema(description = "PUBLISH only: MQTT 5 message expiry in seconds (above 0); omit for none. Requires a V5 "
            + "provider", example = "86400")
    private Integer messageExpirySeconds;
}
