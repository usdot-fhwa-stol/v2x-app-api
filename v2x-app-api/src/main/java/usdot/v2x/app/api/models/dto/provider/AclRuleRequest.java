package usdot.v2x.app.api.models.dto.provider;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Admin request to create or replace a provider ACL rule.
 */
@Data
@Schema(description = "Create or replace a provider ACL rule")
public class AclRuleRequest {

    @Schema(description = "Rule name, unique per provider", example = "av.mobile.default", requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;

    @Schema(description = "Maximum MQTT subscriptions the app may open, counted after expansion; omit for no limit", example = "99")
    private Integer subscribeLimit;

    @Schema(description = "Maximum publishes per second; omit for no limit", example = "10")
    private Integer publishRateLimit;

    @Schema(description = "Geohash expansion settings for the '@' token; omitted fields take their defaults")
    private GeohashTopicSpec geohash;

    @Schema(description = "Roles the rule applies to (USER, DEPOSITOR, ADMIN); omit or leave empty for every role")
    private List<String> roles;

    @Schema(description = "Publish topic templates, in order", example = "[\"PSM/unsigned/J2735/{publishAgency}/@\"]")
    private List<String> publish;

    @Schema(description = "Subscribe topic templates, in order", example = "[\"MAP/unsigned/J2735/{subscribeAgency}/@\"]")
    private List<String> subscribe;
}
