package usdot.v2x.app.api.broker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetricSample;

/**
 * Reads a Prometheus text scrape and keeps {@code mqtt_broker_} samples.
 * Non-finite values are dropped so the JSON response stays valid.
 */
public final class PrometheusExposition {

    /** One {@code name="value"} pair. A backslash in the value escapes the next character. */
    private static final Pattern LABEL = Pattern
            .compile("\\G[ ,]*+([^=\\s]++)\\s*+=\"([^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+)\"", Pattern.DOTALL);
    private static final Pattern ESCAPE = Pattern.compile("\\\\(.)", Pattern.DOTALL);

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
            // the last brace: quoted label values may contain others
            int end = line.lastIndexOf('}');
            if (end < brace) {
                return null;
            }
            Optional<Map<String, String>> parsed = parseLabels(line.substring(brace + 1, end));
            if (parsed.isEmpty()) {
                return null;
            }
            labels = parsed.get();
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

    /** Returns empty if the labels are malformed. */
    private static Optional<Map<String, String>> parseLabels(String body) {
        Map<String, String> labels = new LinkedHashMap<>();
        Matcher label = LABEL.matcher(body);
        int end = 0;
        while (label.find()) {
            labels.put(label.group(1), unescape(label.group(2)));
            end = label.end();
        }
        boolean complete = body.substring(end).chars().allMatch(c -> c == ' ' || c == ',');
        return complete ? Optional.of(labels) : Optional.empty();
    }

    private static String unescape(String value) {
        return ESCAPE.matcher(value).replaceAll(
                m -> Matcher.quoteReplacement("n".equals(m.group(1)) ? "\n" : m.group(1)));
    }
}
