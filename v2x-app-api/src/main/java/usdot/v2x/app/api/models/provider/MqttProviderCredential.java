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
import lombok.ToString;

/**
 * One credential set for a provider and role. MQTT credentials are returned to
 * the app; REST credentials are used only by the server-side REST proxy. Secret
 * columns ({@code *Enc}) hold ciphertext written by
 * {@link usdot.v2x.app.api.crypto.AesGcmEncryptor}. Maps
 * {@code mqtt_provider_credentials}.
 */
@Entity
@Table(name = "mqtt_provider_credentials", uniqueConstraints = @UniqueConstraint(name = "uk_mqtt_provider_credentials_provider_role", columnNames = {
        "provider_id", "credential_role" }))
@Data
public class MqttProviderCredential {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "provider_id", nullable = false)
    private Long providerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "credential_role", nullable = false, length = 16)
    private ProviderRole credentialRole;

    @Column(name = "mqtt_username")
    private String mqttUsername;

    @ToString.Exclude
    @Column(name = "mqtt_password_enc", columnDefinition = "TEXT")
    private String mqttPasswordEnc;

    @Column(name = "rest_username")
    private String restUsername;

    @Column(name = "rest_client_id")
    private String restClientId;

    @ToString.Exclude
    @Column(name = "rest_secret_enc", columnDefinition = "TEXT")
    private String restSecretEnc;

    @Column(name = "rest_api_key_header")
    private String restApiKeyHeader;

    @Column(name = "rest_token_url", length = 1024)
    private String restTokenUrl;

    @Column(name = "rest_scope", length = 1024)
    private String restScope;

    /** Version of the encryption key the secrets in this row were written with. */
    @Column(name = "key_version", nullable = false)
    private Integer keyVersion = 1;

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
     * @return true when the set has MQTT credentials for the app
     */
    public boolean hasMqttCredentials() {
        return mqttUsername != null;
    }

    /**
     * @return true when the set has REST credentials for the proxy
     */
    public boolean hasRestCredentials() {
        return restUsername != null || restClientId != null || restSecretEnc != null;
    }
}
