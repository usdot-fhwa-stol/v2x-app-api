package com.neaera.cvmec.kafkaproducer.services;

import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class PostgresService {

    @PersistenceContext
    private EntityManager entityManager;

    /** Active deployments that have not reached their end time, one row per geohash. */
    static final String FIND_GEOHASH_PAYLOADS = "SELECT new com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage("
            + "gg.geohash, gd.hexPayload, gd.msgType, gd.expiresAt) "
            + "FROM GeofenceGeohashes gg "
            + "JOIN GeofenceDeployments gd ON gg.geofenceDeploymentId = gd.id "
            + "WHERE gd.isActive = true "
            + "AND (gd.expiresAt IS NULL OR gd.expiresAt > CURRENT_TIMESTAMP)";

    public List<GeohashPayloadMessage> getGeohashPayloadMessages() {
        TypedQuery<GeohashPayloadMessage> query = entityManager.createQuery(FIND_GEOHASH_PAYLOADS,
                GeohashPayloadMessage.class);
        return query.getResultList();
    }
}
