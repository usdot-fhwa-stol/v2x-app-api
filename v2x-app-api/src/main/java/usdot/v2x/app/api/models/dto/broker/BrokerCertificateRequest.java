package usdot.v2x.app.api.models.dto.broker;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Admin request to pin a client certificate to a broker user.
 */
@Data
@Schema(description = "Pin a client certificate to a broker user")
public class BrokerCertificateRequest {

    @Schema(description = "The client certificate in PEM format (just the certificate, never the private key)", requiredMode = Schema.RequiredMode.REQUIRED)
    private String certificatePem;

    @Schema(description = "What the certificate is for, e.g. the device it is installed on")
    private String description;
}
