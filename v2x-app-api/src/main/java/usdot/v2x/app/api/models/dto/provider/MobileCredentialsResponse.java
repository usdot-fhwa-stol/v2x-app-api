package usdot.v2x.app.api.models.dto.provider;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * MQTT credentials for the caller's role. REST credentials never appear here.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "MQTT credentials for the caller's role")
public class MobileCredentialsResponse {

    @Schema(example = "av")
    private String provider;

    @Schema(description = "Role whose credential set was selected", example = "DEPOSITOR")
    private String credentialRole;

    private Mqtt mqtt;

    private Instant updatedAt;

    /** MQTT username and password. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Mqtt {
        private String username;
        @ToString.Exclude
        private String password;
    }
}
