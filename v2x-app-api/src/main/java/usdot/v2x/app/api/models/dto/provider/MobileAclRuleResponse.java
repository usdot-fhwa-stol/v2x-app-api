package usdot.v2x.app.api.models.dto.provider;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * An ACL rule as served to the app, in the ETX format plus geohash settings,
 * with every {@code {name}} variable already resolved.
 * <p>
 * The admin counterpart is {@link AclRuleResponse}, which shows the stored
 * templates (unresolved), the role scoping and audit fields. They are separate
 * classes rather than a subclass because the shared fields hold different
 * values: here the topics are resolved for the caller, there they are the
 * templates an admin edits.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "ACL rule for the mobile app, variables resolved")
public class MobileAclRuleResponse {

    @Schema(example = "av.mobile.default")
    private String name;
    @Schema(example = "99")
    private Integer subscribeLimit;
    @Schema(example = "10")
    private Integer publishRateLimit;
    private GeohashTopicSpec geohash;
    @Schema(example = "[\"PSM/unsigned/J2735/DDOT/@\"]")
    private List<String> publish;
    @Schema(example = "[\"MAP/unsigned/J2735/DDOT|Raven/+\"]")
    private List<String> subscribe;
}
