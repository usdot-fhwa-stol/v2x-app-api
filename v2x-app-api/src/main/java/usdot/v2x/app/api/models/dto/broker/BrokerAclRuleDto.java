package usdot.v2x.app.api.models.dto.broker;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.broker.MqttBrokerAclRule;

/**
 * One ACL rule of a broker role, in requests and responses.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "A broker ACL rule. Any matching DENY wins over any matching ALLOW; topics no rule matches are denied.")
public class BrokerAclRuleDto {

    @Schema(description = "MQTT topic filter. ${username} and ${clientid} are replaced with the client's values.", example = "vehicles/${username}/#", requiredMode = Schema.RequiredMode.REQUIRED)
    private String topicFilter;

    @Schema(description = "PUBLISH, SUBSCRIBE (subscribing and receiving) or ALL", example = "PUBLISH", requiredMode = Schema.RequiredMode.REQUIRED)
    private BrokerAclAction action;

    @Schema(description = "ALLOW or DENY", example = "ALLOW", defaultValue = "ALLOW")
    private BrokerAclPermission permission;

    public static BrokerAclRuleDto from(MqttBrokerAclRule rule) {
        return new BrokerAclRuleDto(rule.getTopicFilter(), rule.getAction(), rule.getPermission());
    }
}
