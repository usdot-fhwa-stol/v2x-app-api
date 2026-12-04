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
import jakarta.persistence.UniqueConstraint;
import lombok.Data;

/**
 * Where the app publishes, or subscribes to, one J2735 message type for a
 * provider, and how the payload is written. ACL rules say what the broker
 * allows; this says which topic each message goes on. Maps
 * {@code mqtt_provider_message_topics}.
 */
@Entity
@Table(name = "mqtt_provider_message_topics", uniqueConstraints = @UniqueConstraint(name = "uk_mqtt_provider_message_topics_message", columnNames = {
        "provider_id", "direction", "message_code" }))
@Data
public class MqttProviderMessageTopic {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "provider_id", nullable = false)
    private Long providerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "direction", nullable = false, length = 16)
    private MessageTopicDirection direction;

    /** {@link J2735MessageId#getCode()}, e.g. {@code MAP}. */
    @Column(name = "message_code", nullable = false, length = 16)
    private String messageCode;

    /** Topic template: same syntax as ACL topics ({@code @}, {@code {name}}). */
    @Column(name = "topic", nullable = false, length = 1024)
    private String topic;

    /** {@code null} means the provider's payload format. */
    @Enumerated(EnumType.STRING)
    @Column(name = "payload_format", length = 64)
    private PayloadFormat payloadFormat;

    @Enumerated(EnumType.STRING)
    @Column(name = "payload_encoding", nullable = false, length = 16)
    private PayloadEncoding payloadEncoding = PayloadEncoding.BINARY;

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

    /**
     * @return the stored payload format, or the provider's when none is stored
     */
    public PayloadFormat effectivePayloadFormat(MqttProvider provider) {
        return payloadFormat != null ? payloadFormat : provider.getPayloadFormat();
    }
}
