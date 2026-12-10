package com.neaera.cvmec.kafkaproducer.services;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neaera.cvmec.kafkaproducer.models.postgres.derived.GeohashPayloadMessage;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PostgresServiceTest {

    @Test
    void queryLeavesOutInactiveAndExpiredDeployments() {
        String query = PostgresService.FIND_GEOHASH_PAYLOADS;
        assertTrue(query.contains("gd.isActive = true"), query);
        assertTrue(query.contains("AND (gd.expiresAt IS NULL OR gd.expiresAt > :now)"), query);
        assertTrue(query.contains("gd.hexPayload, gd.expiresAt"), query);
    }

    @Test
    @SuppressWarnings("unchecked")
    void runsTheQuery() {
        EntityManager entityManager = mock(EntityManager.class);
        TypedQuery<GeohashPayloadMessage> typedQuery = mock(TypedQuery.class);
        List<GeohashPayloadMessage> rows = List.of(new GeohashPayloadMessage("dqcjq", "001f"));
        when(entityManager.createQuery(anyString(), eq(GeohashPayloadMessage.class))).thenReturn(typedQuery);
        when(typedQuery.getResultList()).thenReturn(rows);
        Instant now = Instant.parse("2026-12-09T12:00:00Z");
        PostgresService service = new PostgresService(Clock.fixed(now, ZoneOffset.UTC));
        ReflectionTestUtils.setField(service, "entityManager", entityManager);

        assertSame(rows, service.getGeohashPayloadMessages());
        verify(entityManager).createQuery(PostgresService.FIND_GEOHASH_PAYLOADS, GeohashPayloadMessage.class);
        verify(typedQuery).setParameter("now", now);
    }
}
