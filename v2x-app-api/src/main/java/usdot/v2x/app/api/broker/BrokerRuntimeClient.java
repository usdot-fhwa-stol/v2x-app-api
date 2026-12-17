package usdot.v2x.app.api.broker;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import lombok.extern.slf4j.Slf4j;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerClient;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerClientList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetrics;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerRejectionList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerReloadResult;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerRetainedMessageList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerStatus;

/**
 * Calls the MQTT broker's internal admin API ({@code mqtt-broker.admin-url})
 * for runtime state and actions: status, clients and retained messages.
 * <p>
 * Errors map to HTTP statuses: the broker's 400 to
 * {@link IllegalArgumentException} (400), its 404 to
 * {@link BrokerNotFoundException} (404), an unset token or an unreachable
 * broker to 503, a timeout to 504, and anything else to 502.
 */
@Slf4j
@Component
public class BrokerRuntimeClient {

    private final BrokerProperties properties;
    private final RestClient restClient;

    @Autowired
    public BrokerRuntimeClient(BrokerProperties properties, RestClient.Builder builder) {
        this(properties, builder.clone().requestFactory(requestFactory(properties)).build());
    }

    BrokerRuntimeClient(BrokerProperties properties, RestClient restClient) {
        this.properties = properties;
        this.restClient = restClient;
    }

    private static SimpleClientHttpRequestFactory requestFactory(BrokerProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getTimeout());
        factory.setReadTimeout(properties.getTimeout());
        return factory;
    }

    public BrokerStatus status() {
        return get(uri("/api/v1/status", Map.of()), BrokerStatus.class);
    }

    /**
     * Reads the broker's Prometheus scrape and keeps the {@code mqtt_broker_}
     * samples. {@code /metrics} is on the same port as the admin API and is not
     * behind the admin token; the token is still required here so this call
     * fails the same way as the other runtime calls when the broker is unconfigured.
     */
    public BrokerMetrics metrics() {
        String body = get(uri("/metrics", Map.of()), String.class);
        return new BrokerMetrics(PrometheusExposition.mqttBrokerSamples(body));
    }

    public BrokerClientList clients(String username, Integer limit) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (username != null && !username.isEmpty()) {
            query.put("username", username);
        }
        if (limit != null) {
            query.put("limit", limit);
        }
        return get(uri("/api/v1/clients", query), BrokerClientList.class);
    }

    public BrokerRejectionList rejections(String username, Integer limit) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (username != null && !username.isEmpty()) {
            query.put("username", username);
        }
        if (limit != null) {
            query.put("limit", limit);
        }
        return get(uri("/api/v1/rejections", query), BrokerRejectionList.class);
    }

    public BrokerClient client(String clientId) {
        return get(uri("/api/v1/clients/{id}", Map.of(), clientId), BrokerClient.class);
    }

    public void disconnect(String clientId) {
        call(uri("/api/v1/clients/{id}", Map.of(), clientId),
                u -> restClient.delete().uri(u).headers(this::auth).retrieve().toBodilessEntity());
    }

    public BrokerRetainedMessageList retained(String filter, Integer limit, boolean includePayload) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("filter", filter);
        if (limit != null) {
            query.put("limit", limit);
        }
        if (includePayload) {
            query.put("includePayload", "true");
        }
        return get(uri("/api/v1/retained", query), BrokerRetainedMessageList.class);
    }

    public void deleteRetained(String topic) {
        call(uri("/api/v1/retained", Map.of("topic", topic)),
                u -> restClient.delete().uri(u).headers(this::auth).retrieve().toBodilessEntity());
    }

    public BrokerReloadResult reload() {
        return call(uri("/api/v1/config/reload", Map.of()),
                u -> restClient.post().uri(u).headers(this::auth).retrieve().body(BrokerReloadResult.class));
    }

    private <T> T get(URI uri, Class<T> type) {
        return call(uri, u -> restClient.get().uri(u).headers(this::auth).retrieve().body(type));
    }

    private void auth(HttpHeaders headers) {
        headers.setBearerAuth(properties.getAdminToken());
    }

    /**
     * Builds the URI with every path variable and query value strictly encoded,
     * so topic filters keep their '+', '#' and '/'.
     */
    private URI uri(String path, Map<String, Object> query, Object... pathVars) {
        UriComponentsBuilder b = UriComponentsBuilder.fromUriString(properties.getAdminUrl()).path(path);
        Object[] values = new Object[pathVars.length + query.size()];
        System.arraycopy(pathVars, 0, values, 0, pathVars.length);
        int i = pathVars.length;
        for (Map.Entry<String, Object> e : query.entrySet()) {
            b.queryParam(e.getKey(), "{q" + i + "}");
            values[i++] = e.getValue();
        }
        return b.encode().buildAndExpand(values).toUri();
    }

    private <T> T call(URI uri, Function<URI, T> request) {
        String token = properties.getAdminToken();
        if (token == null || token.isBlank()) {
            throw new BrokerUnavailableException(HttpStatus.SERVICE_UNAVAILABLE,
                    "MQTT broker admin API is not configured (set MQTT_BROKER_ADMIN_TOKEN)");
        }
        try {
            return request.apply(uri);
        } catch (RestClientResponseException e) {
            HttpStatusCode status = e.getStatusCode();
            String message = errorMessage(e);
            if (status.value() == 400) {
                throw new IllegalArgumentException(message);
            }
            if (status.value() == 404) {
                throw new BrokerNotFoundException(message);
            }
            log.warn("MQTT broker admin API {} returned {}: {}", uri.getPath(), status.value(), message);
            String reason = status.value() == 401
                    ? "MQTT broker rejected the admin token (check MQTT_BROKER_ADMIN_TOKEN on both services)"
                    : "MQTT broker admin API returned " + status.value() + ": " + message;
            throw new BrokerUnavailableException(HttpStatus.BAD_GATEWAY, reason, e);
        } catch (ResourceAccessException e) {
            if (isTimeout(e)) {
                throw new BrokerUnavailableException(HttpStatus.GATEWAY_TIMEOUT,
                        "MQTT broker admin API did not answer within " + properties.getTimeout(), e);
            }
            log.warn("MQTT broker admin API unreachable at {}: {}", properties.getAdminUrl(), e.getMessage());
            throw new BrokerUnavailableException(HttpStatus.SERVICE_UNAVAILABLE,
                    "MQTT broker admin API is unreachable", e);
        } catch (RestClientException e) {
            throw new BrokerUnavailableException(HttpStatus.BAD_GATEWAY,
                    "unexpected response from the MQTT broker admin API", e);
        }
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ErrorBody(String error) {
    }

    private static String errorMessage(RestClientResponseException e) {
        try {
            ErrorBody body = e.getResponseBodyAs(ErrorBody.class);
            if (body != null && body.error() != null && !body.error().isBlank()) {
                return body.error();
            }
        } catch (RuntimeException ignored) {
            // not JSON: fall back to the status text
        }
        return e.getStatusText().isBlank() ? "HTTP " + e.getStatusCode().value() : e.getStatusText();
    }
}
