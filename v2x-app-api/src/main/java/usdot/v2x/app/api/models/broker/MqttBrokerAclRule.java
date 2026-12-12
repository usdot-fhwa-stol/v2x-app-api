package usdot.v2x.app.api.models.broker;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

/**
 * One ACL rule of a broker role. The topic filter may contain
 * {@code ${username}} and {@code ${clientid}}. Maps
 * {@code mqtt_broker_acl_rules}.
 */
@Entity
@Table(name = "mqtt_broker_acl_rules", uniqueConstraints = @UniqueConstraint(name = "uk_mqtt_broker_acl_rules_role_filter_action", columnNames = {
        "role_id", "topic_filter", "action" }))
@Getter
@Setter
public class MqttBrokerAclRule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "role_id", nullable = false)
    private MqttBrokerRole role;

    @Column(name = "topic_filter", nullable = false, length = 1024)
    private String topicFilter;

    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false, length = 16)
    private BrokerAclAction action;

    @Enumerated(EnumType.STRING)
    @Column(name = "permission", nullable = false, length = 8)
    private BrokerAclPermission permission = BrokerAclPermission.ALLOW;

    /** Position of the rule in its role, for display. Evaluation doesn't depend on order. */
    @Column(name = "rule_order", nullable = false)
    private Integer ruleOrder = 0;
}
