package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;

import java.io.IOException;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerClient;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetrics;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerRejectionList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerRetainedMessageList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerStatus;

class BrokerRuntimeClientTest {

    private BrokerProperties props;
    private MockRestServiceServer server;
    private BrokerRuntimeClient client;

    @BeforeEach
    void setUp() {
        props = new BrokerProperties();
        props.setAdminUrl("http://broker:8081");
        props.setAdminToken("secret-token");
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new BrokerRuntimeClient(props, builder.build());
    }

    @Test
    void sendsTheTokenAndParsesStatus() {
        server.expect(requestTo("http://broker:8081/api/v1/status"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer secret-token"))
                .andRespond(withSuccess("""
                        {"version":"1.0.0","startedAt":"2026-01-02T03:04:05Z","uptimeSeconds":5,
                         "clientsConnected":2,"retainedMessages":3,"configVersion":4,"newField":true,
                         "listeners":["tcp","tls"]}""", MediaType.APPLICATION_JSON));

        BrokerStatus status = client.status();
        assertEquals("1.0.0", status.version());
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), status.startedAt());
        assertEquals(2, status.clientsConnected());
        assertEquals(4, status.configVersion());
        server.verify();
    }

    @Test
    void readsMqttBrokerMetricsAndDropsGoMetrics() {
        server.expect(requestTo("http://broker:8081/metrics"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer secret-token"))
                .andRespond(withSuccess("""
                        # TYPE mqtt_broker_auth_attempts_total counter
                        mqtt_broker_auth_attempts_total{method="password",result="success"} 4
                        go_goroutines 10
                        """, MediaType.TEXT_PLAIN));

        BrokerMetrics metrics = client.metrics();
        assertEquals(1, metrics.samples().size());
        assertEquals("mqtt_broker_auth_attempts_total", metrics.samples().get(0).name());
        assertEquals("password", metrics.samples().get(0).labels().get("method"));
        assertEquals(4, metrics.samples().get(0).value(), 0);
        server.verify();
    }

    @Test
    void encodesTopicFiltersAndClientIdsStrictly() {
        server.expect(requestTo("http://broker:8081/api/v1/retained?filter=a%2F%2B%2F%23&limit=5&includePayload=true"))
                .andRespond(withSuccess("""
                        {"messages":[{"topic":"a/b/c","payloadSize":2,"qos":1,
                          "publishedAt":"2026-01-02T03:04:05Z","payloadBase64":"aGk="}],
                         "total":1,"truncated":false}""", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://broker:8081/api/v1/client?clientId=a%2Fb%20c"))
                .andRespond(withSuccess("""
                        {"clientId":"a/b c","username":"obu-1","connected":true,"protocolVersion":5,
                         "subscriptions":[{"filter":"x/#","qos":1}]}""", MediaType.APPLICATION_JSON));

        BrokerRetainedMessageList list = client.retained("a/+/#", 5, true);
        assertEquals("a/b/c", list.messages().get(0).topic());
        assertNull(list.messages().get(0).expiresAt());
        BrokerClient c = client.client("a/b c");
        assertEquals("x/#", c.subscriptions().get(0).filter());
        server.verify();
    }

    @Test
    void readsRecentRejections() {
        server.expect(requestTo("http://broker:8081/api/v1/rejections?username=obu-1&limit=10"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer secret-token"))
                .andRespond(withSuccess("""
                        {"rejections":[{"clientId":"car-1","username":"obu-1","protocolVersion":5,
                          "topic":"v1/g32/d/q/c/j/k/20","messageType":"BSM","reason":"stale",
                          "error":"J2735 generation time exceeds age limit","rejectedAt":"2026-01-02T03:04:05Z"}],
                         "total":1,"truncated":false}""", MediaType.APPLICATION_JSON));

        BrokerRejectionList list = client.rejections("obu-1", 10);
        assertEquals(1, list.total());
        assertEquals("car-1", list.rejections().get(0).clientId());
        assertEquals("stale", list.rejections().get(0).reason());
        server.verify();
    }

    @Test
    void deleteRetainedSendsTheTopic() {
        server.expect(requestTo("http://broker:8081/api/v1/retained?topic=TIM%2F1"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withNoContent());
        client.deleteRetained("TIM/1");
        server.verify();
    }

    @Test
    void mapsBrokerErrors() {
        server.expect(requestTo("http://broker:8081/api/v1/client?clientId=x")).andRespond(withResourceNotFound()
                .contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"client not found\"}"));
        server.expect(requestTo("http://broker:8081/api/v1/clients?limit=0")).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"limit must be a whole number\"}"));
        server.expect(requestTo("http://broker:8081/api/v1/status")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo("http://broker:8081/api/v1/config/reload")).andRespond(request -> {
            throw new IOException("connection refused");
        });

        BrokerNotFoundException notFound = assertThrows(BrokerNotFoundException.class, () -> client.client("x"));
        assertEquals("client not found", notFound.getReason());

        IllegalArgumentException invalid = assertThrows(IllegalArgumentException.class, () -> client.clients(null, 0));
        assertEquals("limit must be a whole number", invalid.getMessage());

        BrokerUnavailableException bad = assertThrows(BrokerUnavailableException.class, () -> client.status());
        assertEquals(502, bad.getStatusCode().value());
        assertTrue(bad.getReason().contains("token"));

        BrokerUnavailableException down = assertThrows(BrokerUnavailableException.class, () -> client.reload());
        assertEquals(503, down.getStatusCode().value());
        server.verify();
    }

    @Test
    void withoutATokenNothingIsSent() {
        props.setAdminToken("");
        BrokerUnavailableException e = assertThrows(BrokerUnavailableException.class, () -> client.status());
        assertEquals(503, e.getStatusCode().value());
        assertFalse(e.getReason().isEmpty());
        server.verify();
    }
}
