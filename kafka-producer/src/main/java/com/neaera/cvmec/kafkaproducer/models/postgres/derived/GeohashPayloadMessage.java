package com.neaera.cvmec.kafkaproducer.models.postgres.derived;

import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * An active deployment payload and the geohash kafka-producer should publish
 * it to. Loaded from {@code geofence_geohashes} joined to
 * {@code geofence_deployments}, then sent as a {@code GeoHashRoutedMsg}.
 * The geohash is the outbound route, not the place a V2X message was
 * received. One deployment covers many geohashes, so the join has one row
 * per geohash.
 */
@Getter
@Setter
@EqualsAndHashCode
@ToString
@AllArgsConstructor
public class GeohashPayloadMessage {
    private String geohash;
    private String hexPayload;
    /** {@code geofence_deployments.msg_type}, e.g. TIM. */
    private String msgType;
    /** {@code geofence_deployments.expires_at}; {@code null} when the deployment has no end time. */
    private Instant expiresAt;
    private Long deploymentId;

    public GeohashPayloadMessage(String geohash, String hexPayload, String msgType, Instant expiresAt) {
        this(geohash, hexPayload, msgType, expiresAt, null);
    }

    /**
     * Creates a message with no message type and no end time.
     *
     * @param geohash    the geohash
     * @param hexPayload the payload as hex
     */
    public GeohashPayloadMessage(String geohash, String hexPayload) {
        this(geohash, hexPayload, null, null);
    }
}
