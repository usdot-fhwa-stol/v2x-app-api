package usdot.v2x.app.api.broker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetricSample;

/**
 * Reads a Prometheus text scrape and keeps {@code mqtt_broker_} samples.
 * Non-finite values are dropped so the JSON response stays valid.
 */
public final class PrometheusExposition {

    private PrometheusExposition() {
    }

    public static List<BrokerMetricSample> mqttBrokerSamples(String text) {
        List<BrokerMetricSample> samples = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return samples;
        }
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.charAt(0) == '#') {
                continue;
            }
            BrokerMetricSample sample = parseLine(line);
            if (sample != null) {
                samples.add(sample);
            }
        }
        return samples;
    }

    private static BrokerMetricSample parseLine(String line) {
        int brace = line.indexOf('{');
        int space = line.indexOf(' ');
        String name;
        Map<String, String> labels = Map.of();
        String rest;
        if (brace >= 0 && (space < 0 || brace < space)) {
            name = line.substring(0, brace);
            int end = line.indexOf('}', brace);
            if (end < 0) {
                return null;
            }
            Map<String, String> parsed = parseLabels(line.substring(brace + 1, end));
            if (parsed == null) {
                return null;
            }
            labels = parsed;
            rest = line.substring(end + 1).trim();
        } else {
            if (space < 0) {
                return null;
            }
            name = line.substring(0, space);
            rest = line.substring(space + 1).trim();
        }
        if (!name.startsWith("mqtt_broker_") || rest.isEmpty()) {
            return null;
        }
        String valueText = rest.split("\\s+")[0];
        double value;
        try {
            value = Double.parseDouble(valueText);
        } catch (NumberFormatException e) {
            return null;
        }
        if (!Double.isFinite(value)) {
            return null;
        }
        return new BrokerMetricSample(name, labels, value);
    }

    private static Map<String, String> parseLabels(String body) {
        Map<String, String> labels = new LinkedHashMap<>();
        int i = 0;
        int n = body.length();
        while (i < n) {
            while (i < n && (body.charAt(i) == ' ' || body.charAt(i) == ',')) {
                i++;
            }
            if (i >= n) {
                break;
            }
            int eq = body.indexOf('=', i);
            if (eq <= i) {
                return null;
            }
            String key = body.substring(i, eq).trim();
            i = eq + 1;
            if (i >= n || body.charAt(i) != '"') {
                return null;
            }
            i++;
            StringBuilder value = new StringBuilder();
            boolean closed = false;
            while (i < n) {
                char c = body.charAt(i++);
                if (c == '\\') {
                    if (i >= n) {
                        return null;
                    }
                    char escaped = body.charAt(i++);
                    value.append(escaped == 'n' ? '\n' : escaped);
                } else if (c == '"') {
                    closed = true;
                    break;
                } else {
                    value.append(c);
                }
            }
            if (!closed || key.isEmpty()) {
                return null;
            }
            labels.put(key, value.toString());
        }
        return labels;
    }
}
