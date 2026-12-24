package usdot.v2x.app.api.models.dto.provider;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttAuthType;
import usdot.v2x.app.api.models.provider.MqttVersion;
import usdot.v2x.app.api.models.provider.PayloadFormat;

/**
 * A provider as listed to the mobile app: how to connect, the payload format,
 * the REST proxy endpoints the caller may use, and where to fetch ACL rules,
 * message topics and MQTT credentials or tokens. Contains no secrets and no upstream URLs.
 * <p>
 * The admin counterpart is {@link ProviderResponse}, which also has the REST
 * base URL and auth type, the connection fields for every provider, and audit
 * fields. This view nests connection settings under {@code mqtt}, leaves them
 * out for {@code ETX_CONNECTION} providers, and adds links the admin view
 * doesn't need.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "MQTT provider for the mobile app")
public class MobileProviderResponse {

    @Schema(example = "av")
    private String key;
    @Schema(example = "AV")
    private String type;
    @Schema(example = "AV")
    private String displayName;
    private Boolean enabled;
    private Mqtt mqtt;
    @Schema(description = "REST proxy endpoints the caller may use; omitted when there are none")
    private Rest rest;
    @Schema(example = "UNSIGNED_UPER")
    private PayloadFormat payloadFormat;
    @Schema(example = "/prd/v3/providers/av/acl-rules")
    private String aclRulesPath;
    @Schema(description = "Topic, payload format and payload encoding per message type", example = "/prd/v3/providers/av/message-topics")
    private String messageTopicsPath;
    @Schema(description = "Present only when MQTT credentials exist for the caller's role", example = "/prd/v3/providers/av/credentials")
    private String credentialsPath;
    @Schema(description = "KEYCLOAK_JWT providers only, and only when the caller's token has a v2x-mb role: POST here to get the MQTT username and password", example = "/prd/v3/broker/token")
    private String tokenPath;
    @Schema(description = "ETX_CONNECTION providers only: register a device to get its client certificate", example = "/prd/v3/providers/etx/registration")
    private String registrationPath;
    @Schema(description = "ETX_CONNECTION providers only: report location and network to get the MQTT URL", example = "/prd/v3/providers/etx/connection")
    private String connectionPath;

    /** MQTT connection settings. Host, protocol, port and TLS are only set for STATIC providers. */
    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Mqtt {
        private ConnectionSource connectionSource;
        private String host;
        private String protocol;
        private Integer port;
        private Boolean tls;
        @Schema(description = "Omitted for anonymous brokers")
        private MqttAuthType authType;
        @Schema(description = "MQTT version for server-side publishers; omitted for V3_1_1", example = "V5")
        private MqttVersion version;

        /**
         * Sets {@link #version}, leaving it {@code null} (omitted) for the
         * default, {@link MqttVersion#V3_1_1}, so clients that don't know the
         * field see the same response as before.
         *
         * @param mqttVersion the provider's stored version
         */
        public void applyVersion(MqttVersion mqttVersion) {
            this.version = mqttVersion == MqttVersion.V5 ? mqttVersion : null;
        }
    }

    /** REST proxy endpoints, keyed by name. */
    @Data
    public static class Rest {
        private Map<String, Endpoint> endpoints;
    }

    /** One REST proxy endpoint. */
    @Data
    public static class Endpoint {
        @Schema(example = "/prd/v3/providers/av/rest/tim")
        private String path;
        @Schema(example = "[\"GET\"]")
        private java.util.List<String> methods;
    }
}
