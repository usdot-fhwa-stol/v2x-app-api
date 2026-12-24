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
 * A token subject (Keycloak user ID) that can't connect to the broker until a
 * given time. Maps {@code mqtt_broker_denied_subjects}.
 */
@Entity
@Table(name = "mqtt_broker_denied_subjects")
@Data
public class MqttBrokerDeniedSubject {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "subject", nullable = false, unique = true)
    private String subject;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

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
