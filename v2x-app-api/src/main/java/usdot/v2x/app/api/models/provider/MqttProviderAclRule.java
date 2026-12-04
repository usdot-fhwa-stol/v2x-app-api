package usdot.v2x.app.api.models.provider;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OrderColumn;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;
import usdot.v2x.app.api.models.dto.provider.GeohashTopicSpec;

/**
 * An ACL rule for a provider: subscribe and publish topic templates, limits,
 * geohash expansion settings and optional role scoping. Maps
 * {@code mqtt_provider_acl_rules} and its two ordered topic tables.
 */
@Entity
@Table(name = "mqtt_provider_acl_rules", uniqueConstraints = @UniqueConstraint(name = "uk_mqtt_provider_acl_rules_provider_name", columnNames = {
        "provider_id", "name" }))
@Data
public class MqttProviderAclRule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "provider_id", nullable = false)
    private Long providerId;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "subscribe_limit")
    private Integer subscribeLimit;

    @Column(name = "publish_rate_limit")
    private Integer publishRateLimit;

    @Column(name = "geohash_symbol", nullable = false, length = 8)
    private String geohashSymbol = GeohashTopicSpec.DEFAULT_SYMBOL;

    @Column(name = "geohash_levels", nullable = false)
    private Integer geohashLevels = GeohashTopicSpec.DEFAULT_LEVELS;

    @Column(name = "publish_precision", nullable = false)
    private Integer publishPrecision = GeohashTopicSpec.DEFAULT_PRECISION;

    @Column(name = "subscribe_precision", nullable = false)
    private Integer subscribePrecision = GeohashTopicSpec.DEFAULT_PRECISION;

    @Column(name = "subscribe_grid_radius", nullable = false)
    private Integer subscribeGridRadius = GeohashTopicSpec.DEFAULT_SUBSCRIBE_GRID_RADIUS;

    /** Comma-separated {@link ProviderRole} names; {@code null} applies to every role. */
    @Column(name = "roles")
    private String roles;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "mqtt_provider_acl_publish_topics", joinColumns = @JoinColumn(name = "rule_id"))
    @OrderColumn(name = "topic_order")
    @Column(name = "topic", nullable = false, length = 1024)
    private List<String> publishTopics = new ArrayList<>();

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "mqtt_provider_acl_subscribe_topics", joinColumns = @JoinColumn(name = "rule_id"))
    @OrderColumn(name = "topic_order")
    @Column(name = "topic", nullable = false, length = 1024)
    private List<String> subscribeTopics = new ArrayList<>();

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

    /**
     * @return the geohash expansion settings as a spec
     */
    public GeohashTopicSpec geohashSpec() {
        return new GeohashTopicSpec(geohashSymbol, geohashLevels, publishPrecision, subscribePrecision,
                subscribeGridRadius);
    }

    /**
     * Copies the geohash expansion settings from a spec.
     */
    public void applyGeohashSpec(GeohashTopicSpec spec) {
        this.geohashSymbol = spec.getSymbol();
        this.geohashLevels = spec.getLevels();
        this.publishPrecision = spec.getPublishPrecision();
        this.subscribePrecision = spec.getSubscribePrecision();
        this.subscribeGridRadius = spec.getSubscribeGridRadius();
    }
}
