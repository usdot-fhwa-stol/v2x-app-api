package usdot.v2x.app.api.models.provider;

import java.io.Serializable;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One value of an admin override for a {@code {name}} topic variable. A
 * variable's values are the rows for (provider, name) in {@code valueOrder}.
 * Maps {@code mqtt_provider_topic_variables}.
 */
@Entity
@Table(name = "mqtt_provider_topic_variables", uniqueConstraints = @UniqueConstraint(name = "uk_mqtt_provider_topic_variables_value", columnNames = {
        "provider_id", "name", "`value`" }))
@IdClass(MqttProviderTopicVariable.Key.class)
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MqttProviderTopicVariable {

    @Id
    @Column(name = "provider_id", nullable = false)
    private Long providerId;

    @Id
    @Column(name = "name", nullable = false, length = 64)
    private String name;

    @Id
    @Column(name = "value_order", nullable = false)
    private Integer valueOrder;

    @Column(name = "`value`", nullable = false)
    private String value;

    /** Composite primary key. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Key implements Serializable {
        private Long providerId;
        private String name;
        private Integer valueOrder;
    }
}
