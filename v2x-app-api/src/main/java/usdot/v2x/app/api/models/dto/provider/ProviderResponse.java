package usdot.v2x.app.api.models.dto.provider;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttVersion;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.models.provider.RestAuthType;

/**
 * Admin view of a provider.
 */
@Data
@Schema(description = "MQTT provider (admin view)")
public class ProviderResponse {

    private String key;
    private String displayName;
    private String type;
    private Boolean enabled;
    private ConnectionSource connectionSource;
    private String mqttHost;
    private String mqttProtocol;
    private Integer mqttPort;
    private Boolean tlsEnabled;
    private MqttAuthType mqttAuthType;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "MQTT version the server-side publisher uses", example = "V5")
    private MqttVersion mqttVersion;
    private PayloadFormat payloadFormat;
    private String restBaseUrl;
    private RestAuthType restAuthType;
    private Instant createdAt;
    private Instant updatedAt;
    private String createdBy;
    private String updatedBy;

    public static ProviderResponse from(MqttProvider provider) {
        ProviderResponse response = new ProviderResponse();
        response.setKey(provider.getProviderKey());
        response.setDisplayName(provider.getDisplayName());
        response.setType(provider.getProviderType());
        response.setEnabled(provider.getEnabled());
        response.setConnectionSource(provider.getConnectionSource());
        response.setMqttHost(provider.getMqttHost());
        response.setMqttProtocol(provider.getMqttProtocol());
        response.setMqttPort(provider.getMqttPort());
        response.setTlsEnabled(provider.getTlsEnabled());
        response.setMqttAuthType(provider.getMqttAuthType());
        response.setMqttVersion(provider.getMqttVersion());
        response.setPayloadFormat(provider.getPayloadFormat());
        response.setRestBaseUrl(provider.getRestBaseUrl());
        response.setRestAuthType(provider.getRestAuthType());
        response.setCreatedAt(provider.getCreatedAt());
        response.setUpdatedAt(provider.getUpdatedAt());
        response.setCreatedBy(provider.getCreatedBy());
        response.setUpdatedBy(provider.getUpdatedBy());
        return response;
    }
}
