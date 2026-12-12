package usdot.v2x.app.api.models.broker;

import java.time.Instant;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

/**
 * Deletes retained messages on topics matching a filter a fixed time after
 * they were published. Maps {@code mqtt_broker_retained_policies}.
 */
@Entity
@Table(name = "mqtt_broker_retained_policies")
@Data
public class MqttBrokerRetainedPolicy {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "topic_filter", nullable = false, unique = true, length = 1024)
    private String topicFilter;

    @Column(name = "ttl_seconds", nullable = false)
    private Long ttlSeconds;

    @Column(name = "description", length = 1024)
    private String description;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "created_by")
    private String createdBy;

    @Column(name = "updated_by")
    private String updatedBy;
}
