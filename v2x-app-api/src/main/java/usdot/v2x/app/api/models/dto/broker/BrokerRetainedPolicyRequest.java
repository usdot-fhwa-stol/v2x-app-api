package usdot.v2x.app.api.models.dto.broker;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Admin request to create or replace a retained message expiry policy.
 */
@Data
@Schema(description = "Create or replace a retained message policy, by topic filter. Retained messages on matching "
        + "topics are deleted ttlSeconds after they were published; when several filters match a topic, the most "
        + "specific one applies. A change also applies to retained messages already stored.")
public class BrokerRetainedPolicyRequest {

    @Schema(description = "MQTT topic filter", example = "TIM/unsigned/J2735/#", requiredMode = Schema.RequiredMode.REQUIRED)
    private String topicFilter;

    @Schema(description = "Seconds after publishing that a retained message is deleted (1 to 315360000, i.e. 10 years)", example = "3600", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long ttlSeconds;

    @Schema(description = "What the policy is for")
    private String description;
}
