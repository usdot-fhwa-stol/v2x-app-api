package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetricSample;

class PrometheusExpositionTest {

    @Test
    void keepsMqttBrokerSamplesAndDropsTheRest() {
        List<BrokerMetricSample> samples = PrometheusExposition.mqttBrokerSamples("""
                # HELP mqtt_broker_auth_attempts_total Client authentication attempts by method and result.
                # TYPE mqtt_broker_auth_attempts_total counter
                mqtt_broker_auth_attempts_total{method="jwt",result="success"} 4
                mqtt_broker_auth_attempts_total{method="jwt",result="jwt_expired"} 1
                mqtt_broker_wide_area_publishes_total 3
                mqtt_broker_regional_publishes_rejected_total +Inf
                go_goroutines 10
                process_cpu_seconds_total 1.5
                """);

        assertEquals(3, samples.size());
        assertEquals("mqtt_broker_auth_attempts_total", samples.get(0).name());
        assertEquals("jwt", samples.get(0).labels().get("method"));
        assertEquals("success", samples.get(0).labels().get("result"));
        assertEquals(4, samples.get(0).value(), 0);
        assertEquals("jwt_expired", samples.get(1).labels().get("result"));
        assertEquals("mqtt_broker_wide_area_publishes_total", samples.get(2).name());
        assertTrue(samples.get(2).labels().isEmpty());
        assertEquals(3, samples.get(2).value(), 0);
    }

    @Test
    void readsEscapedLabelValues() {
        List<BrokerMetricSample> samples = PrometheusExposition.mqttBrokerSamples(
                "mqtt_broker_acl_denied_total{action=\"pub\\\"lish\"} 2 1710000000\n");
        assertEquals(1, samples.size());
        assertEquals("pub\"lish", samples.get(0).labels().get("action"));
        assertEquals(2, samples.get(0).value(), 0);
    }

    @Test
    void readsBracesInsideLabelValues() {
        List<BrokerMetricSample> samples = PrometheusExposition.mqttBrokerSamples(
                "mqtt_broker_acl_denied_total{action=\"a}b,{c\",reason=\"x\"} 2\n");
        assertEquals(1, samples.size());
        assertEquals("a}b,{c", samples.get(0).labels().get("action"));
        assertEquals("x", samples.get(0).labels().get("reason"));
        assertEquals(2, samples.get(0).value(), 0);
    }

    @Test
    void emptyAndBrokenLinesAddNothing() {
        assertTrue(PrometheusExposition.mqttBrokerSamples(null).isEmpty());
        assertTrue(PrometheusExposition.mqttBrokerSamples("").isEmpty());
        assertTrue(PrometheusExposition.mqttBrokerSamples("mqtt_broker_clients_connected\n").isEmpty());
        assertTrue(PrometheusExposition.mqttBrokerSamples("mqtt_broker_clients_connected{nope} 1\n").isEmpty());
        for (String labels : List.of("a=\"x", "a=x", "=\"x\"", "a=\"x\",b", "a=\"x\\\"")) {
            assertTrue(PrometheusExposition.mqttBrokerSamples("mqtt_broker_x{" + labels + "} 1\n").isEmpty(), labels);
        }
    }
}
