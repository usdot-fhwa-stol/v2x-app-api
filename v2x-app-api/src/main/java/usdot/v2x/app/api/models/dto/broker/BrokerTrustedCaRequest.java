package usdot.v2x.app.api.models.dto.broker;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Admin request to create or replace a trusted client CA.
 */
@Data
@Schema(description = "Create or replace a CA trusted to issue broker client certificates. Used when the broker "
        + "runs with MQTT_BROKER_TLS_CN_AUTH=true: a certificate it issued logs in as the user named by its common name.")
public class BrokerTrustedCaRequest {

    @Schema(description = "CA name: letters, digits, '_', '.' or '-'", example = "fleet-ca", requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;

    @Schema(description = "The CA certificate in PEM format", requiredMode = Schema.RequiredMode.REQUIRED)
    private String certificatePem;

    @Schema(description = "Whether certificates the CA issued are accepted", defaultValue = "true")
    private Boolean enabled;

    @Schema(description = "What the CA is for")
    private String description;
}
