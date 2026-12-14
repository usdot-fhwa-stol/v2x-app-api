package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import java.time.Clock;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class PostgresService {

    @PersistenceContext
    private EntityManager entityManager;

    private final Clock clock;

    /** @param clock gives the time end times are compared with */
    public PostgresService(Clock clock) {
        this.clock = clock;
    }

    /**
     * Active deployments that have not reached their end time, one row per
     * geohash. The time is a parameter rather than {@code CURRENT_TIMESTAMP}:
     * {@code expires_at} has no time zone and holds UTC, and the database
     * session's zone follows this JVM's.
     */
    static final String FIND_GEOHASH_PAYLOADS = "SELECT new com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage("
            + "gg.geohash, gd.hexPayload, gd.msgType, gd.expiresAt, gd.id) "
            + "FROM GeofenceGeohashes gg "
            + "JOIN GeofenceDeployments gd ON gg.geofenceDeploymentId = gd.id "
            + "WHERE gd.isActive = true "
            + "AND (gd.expiresAt IS NULL OR gd.expiresAt > :now)";

    public List<GeohashPayloadMessage> getGeohashPayloadMessages() {
        TypedQuery<GeohashPayloadMessage> query = entityManager.createQuery(FIND_GEOHASH_PAYLOADS,
                GeohashPayloadMessage.class);
        query.setParameter("now", clock.instant());
        return query.getResultList();
    }
}
