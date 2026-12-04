package usdot.v2x.app.api.models.dto.provider;

import java.time.Instant;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import usdot.v2x.app.api.models.provider.MqttProviderAclRule;
import usdot.v2x.app.api.models.provider.ProviderRole;

/**
 * Admin view of a provider ACL rule, with topic templates as stored
 * (variables unresolved).
 */
@Data
@Schema(description = "Provider ACL rule (admin view, templates unresolved)")
public class AclRuleResponse {

    private String name;
    private Integer subscribeLimit;
    private Integer publishRateLimit;
    private GeohashTopicSpec geohash;
    @Schema(description = "Roles the rule applies to; empty means every role")
    private List<String> roles;
    private List<String> publish;
    private List<String> subscribe;
    private Instant createdAt;
    private Instant updatedAt;
    private String createdBy;
    private String updatedBy;

    public static AclRuleResponse from(MqttProviderAclRule rule) {
        AclRuleResponse response = new AclRuleResponse();
        response.setName(rule.getName());
        response.setSubscribeLimit(rule.getSubscribeLimit());
        response.setPublishRateLimit(rule.getPublishRateLimit());
        response.setGeohash(rule.geohashSpec());
        response.setRoles(ProviderRole.names(ProviderRole.parseCsv(rule.getRoles())));
        response.setPublish(List.copyOf(rule.getPublishTopics()));
        response.setSubscribe(List.copyOf(rule.getSubscribeTopics()));
        response.setCreatedAt(rule.getCreatedAt());
        response.setUpdatedAt(rule.getUpdatedAt());
        response.setCreatedBy(rule.getCreatedBy());
        response.setUpdatedBy(rule.getUpdatedBy());
        return response;
    }
}
