package usdot.v2x.app.api.services;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.fasterxml.jackson.databind.ObjectMapper;

import usdot.v2x.app.api.models.etx.configuration.geofence.GeofenceFeatureCollection;
import usdot.v2x.app.api.models.geofence.GeofenceDeployment;
import usdot.v2x.app.api.models.geofence.GeofenceDeploymentRequest;
import usdot.v2x.app.api.repositories.GeofenceDeploymentRepository;
import usdot.v2x.app.api.repositories.GeofenceGeohashRepository;

class GeofenceDeploymentServiceImplTest {

    private static final String PACKET_ID = "ABFFF1CEC94C28AF8D";

    private GeofenceDeploymentRepository deployments;
    private JdbcTemplate jdbcTemplate;
    private GeofenceDeploymentServiceImpl service;

    @BeforeEach
    void setUp() {
        deployments = mock(GeofenceDeploymentRepository.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> new GeofenceDeployment());
        service = new GeofenceDeploymentServiceImpl(deployments, mock(GeofenceGeohashRepository.class),
                jdbcTemplate, new ObjectMapper());
    }

    @Test
    void newTimDeactivatesOtherMsgCntsOfSamePacketId() {
        service.createGeofenceDeployment(request("TIM", PACKET_ID + "_2"));

        InOrder order = inOrder(jdbcTemplate, deployments);
        order.verify(jdbcTemplate).queryForList(contains("pg_advisory_xact_lock"), eq(PACKET_ID));
        order.verify(deployments).existsByGeofenceId(PACKET_ID + "_2");
        order.verify(jdbcTemplate).update(contains("SET is_active = false"),
                eq("TIM"), eq(PACKET_ID + "_2"), eq(PACKET_ID));
    }

    @Test
    void redepositedTimDeactivatesOtherMsgCntsOfSamePacketId() {
        GeofenceDeployment existing = new GeofenceDeployment();
        existing.setId(1L);
        when(deployments.existsByGeofenceId(PACKET_ID + "_0")).thenReturn(true);
        when(deployments.findByGeofenceId(PACKET_ID + "_0")).thenReturn(Optional.of(existing));

        service.createGeofenceDeployment(request("TIM", PACKET_ID + "_0"));

        verify(jdbcTemplate).update(contains("SET is_active = false"),
                eq("TIM"), eq(PACKET_ID + "_0"), eq(PACKET_ID));
    }

    @Test
    void mapDoesNotDeactivateOtherDeployments() {
        service.createGeofenceDeployment(request("MAP", "12345"));

        verify(jdbcTemplate, never()).update(contains("SET is_active = false"), any(), any(), any());
        verify(jdbcTemplate, never()).queryForList(contains("pg_advisory_xact_lock"), any(Object.class));
    }

    private static GeofenceDeploymentRequest request(String msgType, String geofenceId) {
        GeofenceDeploymentRequest request = new GeofenceDeploymentRequest();
        request.setMsgType(msgType);
        request.setGeofenceId(geofenceId);
        request.setGeojson(new GeofenceFeatureCollection());
        request.setHexPayload("001F");
        request.setDeployedBy("tester");
        request.setGeohashes(List.of());
        return request;
    }
}
