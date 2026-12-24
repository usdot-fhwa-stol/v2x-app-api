package usdot.v2x.app.api.models.dto.provider;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.MqttVersion;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.models.provider.RestAuthType;

/**
 * Admin request to create or replace a provider. Omitted optional fields take
 * their defaults.
 */
@Data
@Schema(description = "Create or replace an MQTT provider")
public class ProviderRequest {

    @Schema(description = "Unique key: lower-case letters, digits and '-'", example = "av", requiredMode = Schema.RequiredMode.REQUIRED)
    private String key;

    @Schema(description = "Name shown in the app", example = "AV", requiredMode = Schema.RequiredMode.REQUIRED)
    private String displayName;

    @Schema(description = "Provider type: upper-case letters, digits and '_'", example = "AV", requiredMode = Schema.RequiredMode.REQUIRED)
    private String type;

    @Schema(description = "Whether the app should use the provider", defaultValue = "true")
    private Boolean enabled;

    @Schema(description = "Where the app gets connection details", defaultValue = "STATIC")
    private ConnectionSource connectionSource;

    @Schema(description = "MQTT host; required for an enabled STATIC provider", example = "v2x.aitoms.net")
    private String mqttHost;

    @Schema(description = "MQTT protocol: tcp, ssl, ws or wss; required for an enabled STATIC provider", example = "tcp")
    private String mqttProtocol;

    @Schema(description = "MQTT port; required for an enabled STATIC provider", example = "1883")
    private Integer mqttPort;

    @Schema(description = "Whether the MQTT connection uses TLS", defaultValue = "false")
    private Boolean tlsEnabled;

    @Schema(description = "MQTT authentication: NONE (anonymous), USERNAME_PASSWORD, CLIENT_CERT or KEYCLOAK_JWT (V2X-MB)", defaultValue = "NONE", example = "USERNAME_PASSWORD")
    private MqttAuthType mqttAuthType;

    @Schema(description = "MQTT version the server-side publisher uses: V3_1_1 or V5. V5 is required for retained "
            + "message topics and message expiry; ETX_CONNECTION providers must be V3_1_1", defaultValue = "V3_1_1", example = "V5")
    private MqttVersion mqttVersion;

    @Schema(description = "How messages are packaged: UNSIGNED_UPER (AV), IEEE1609_2_SIGNED_UPER (NMI) or GEO_ROUTED_PROTO_UNSIGNED_UPER (ETX)", example = "UNSIGNED_UPER", requiredMode = Schema.RequiredMode.REQUIRED)
    private PayloadFormat payloadFormat;

    @Schema(description = "Upstream REST base URL for the proxy (http or https, no query); never returned to the app", example = "https://api.example.com/v1")
    private String restBaseUrl;

    @Schema(description = "How the proxy authenticates upstream; omit for none", example = "BASIC")
    private RestAuthType restAuthType;
}
