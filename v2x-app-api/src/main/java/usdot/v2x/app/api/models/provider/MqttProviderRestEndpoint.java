package usdot.v2x.app.api.models.provider;

import java.io.Serializable;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A named REST endpoint the proxy may call, relative to the provider's REST
 * base URL. Maps {@code mqtt_provider_rest_endpoints}.
 */
@Entity
@Table(name = "mqtt_provider_rest_endpoints")
@IdClass(MqttProviderRestEndpoint.Key.class)
@Data
public class MqttProviderRestEndpoint {

    @Id
    @Column(name = "provider_id", nullable = false)
    private Long providerId;

    @Id
    @Column(name = "name", nullable = false, length = 64)
    private String name;

    /** Upstream path relative to the provider's REST base URL, e.g. {@code /tims}. */
    @Column(name = "path", nullable = false, length = 1024)
    private String path;

    /** Comma-separated HTTP methods the proxy forwards. */
    @Column(name = "allowed_methods", nullable = false, length = 64)
    private String allowedMethods = "GET";

    /** Comma-separated {@link ProviderRole} names; {@code null} allows every role. */
    @Column(name = "roles")
    private String roles;

    /** Composite primary key. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Key implements Serializable {
        private Long providerId;
        private String name;
    }
}
