package usdot.v2x.app.api.models.provider;

import java.time.Instant;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

/**
 * An MQTT provider (broker) that the mobile app can connect to. Maps
 * {@code mqtt_providers} from migrations 010 and 011.
 */
@Entity
@Table(name = "mqtt_providers")
@Data
public class MqttProvider {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "provider_key", nullable = false, unique = true, length = 64)
    private String providerKey;

    @Column(name = "display_name", nullable = false)
    private String displayName;

    @Column(name = "provider_type", nullable = false, length = 32)
    private String providerType;

    @Column(name = "enabled", nullable = false)
    private Boolean enabled = true;

    @Enumerated(EnumType.STRING)
    @Column(name = "connection_source", nullable = false, length = 32)
    private ConnectionSource connectionSource = ConnectionSource.STATIC;

    @Column(name = "mqtt_host")
    private String mqttHost;

    @Column(name = "mqtt_protocol", length = 8)
    private String mqttProtocol;

    @Column(name = "mqtt_port")
    private Integer mqttPort;

    @Column(name = "tls_enabled", nullable = false)
    private Boolean tlsEnabled = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "mqtt_auth_type", nullable = false, length = 32)
    private MqttAuthType mqttAuthType = MqttAuthType.NONE;

    /** Protocol version for the server-side publisher (migration 011). */
    @Enumerated(EnumType.STRING)
    @Column(name = "mqtt_version", nullable = false, length = 8)
    private MqttVersion mqttVersion = MqttVersion.V3_1_1;

    @Enumerated(EnumType.STRING)
    @Column(name = "payload_format", nullable = false, length = 64)
    private PayloadFormat payloadFormat;

    /** Upstream base URL for the REST proxy; never returned to the app. */
    @Column(name = "rest_base_url", length = 1024)
    private String restBaseUrl;

    /** {@code null} means the proxy calls the upstream without credentials. */
    @Enumerated(EnumType.STRING)
    @Column(name = "rest_auth_type", length = 32)
    private RestAuthType restAuthType;

    @Column(name = "is_active", nullable = false)
    private Boolean isActive = true;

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
