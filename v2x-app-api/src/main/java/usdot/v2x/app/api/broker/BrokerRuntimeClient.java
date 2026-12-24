package usdot.v2x.app.api.broker;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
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
 * broker to 503, a read timeout to 504, and anything else to 502.
 */
@Component
public class BrokerRuntimeClient {

    /** Most retained messages in one response with payloads, which are held in memory. */
    private static final int MAX_RETAINED_WITH_PAYLOAD = 20;

    /** How long the broker itself lets a reload run. */
    private static final Duration BROKER_RELOAD_LIMIT = Duration.ofSeconds(30);

    private final BrokerProperties properties;
    private final RestClient restClient;
    private final RestClient reloadRestClient;

    @Autowired
    public BrokerRuntimeClient(BrokerProperties properties, RestClient.Builder builder) {
        this(properties, restClient(properties, builder, properties.getTimeout()),
                restClient(properties, builder, properties.getTimeout().plus(BROKER_RELOAD_LIMIT)));
    }

    BrokerRuntimeClient(BrokerProperties properties, RestClient restClient) {
        this(properties, restClient, restClient);
    }

    private BrokerRuntimeClient(BrokerProperties properties, RestClient restClient, RestClient reloadRestClient) {
        this.properties = properties;
        this.restClient = restClient;
        this.reloadRestClient = reloadRestClient;
    }

    private static RestClient restClient(BrokerProperties properties, RestClient.Builder builder,
            Duration readTimeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getTimeout());
        factory.setReadTimeout(readTimeout);
        return builder.clone().requestFactory(factory).build();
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
        return get(uri("/api/v1/clients", userQuery(username, limit)), BrokerClientList.class);
    }

    public BrokerRejectionList rejections(String username, Integer limit) {
        return get(uri("/api/v1/rejections", userQuery(username, limit)), BrokerRejectionList.class);
    }

    private static Map<String, Object> userQuery(String username, Integer limit) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (username != null && !username.isEmpty()) {
            query.put("username", username);
        }
        if (limit != null) {
            query.put("limit", limit);
        }
        return query;
    }

    public BrokerClient client(String clientId) {
        return get(uri("/api/v1/client", Map.of("clientId", clientId)), BrokerClient.class);
    }

    public void disconnect(String clientId) {
        call(uri("/api/v1/client", Map.of("clientId", clientId)),
                u -> restClient.delete().uri(u).headers(this::auth).retrieve().toBodilessEntity());
    }

    public BrokerRetainedMessageList retained(String filter, Integer limit, boolean includePayload) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("filter", filter);
        if (includePayload) {
            if (limit == null) {
                limit = MAX_RETAINED_WITH_PAYLOAD;
            } else if (limit > MAX_RETAINED_WITH_PAYLOAD) {
                throw new IllegalArgumentException("limit must be at most " + MAX_RETAINED_WITH_PAYLOAD
                        + " when includePayload is true");
            }
        }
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
                u -> reloadRestClient.post().uri(u).headers(this::auth).retrieve().body(BrokerReloadResult.class));
    }

    private <T> T get(URI uri, Class<T> type) {
        return call(uri, u -> restClient.get().uri(u).headers(this::auth).retrieve().body(type));
    }

    private void auth(HttpHeaders headers) {
        headers.setBearerAuth(properties.getAdminToken());
    }

    /**
     * Builds the URI with every query value strictly encoded,
     * so topic filters keep their '+', '#' and '/'.
     */
    private URI uri(String path, Map<String, Object> query) {
        UriComponentsBuilder b = UriComponentsBuilder.fromUriString(properties.getAdminUrl()).path(path);
        Object[] values = new Object[query.size()];
        int i = 0;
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
            String reason = status.value() == 401
                    ? "MQTT broker rejected the admin token (check MQTT_BROKER_ADMIN_TOKEN on both services)"
                    : "MQTT broker admin API returned " + status.value() + ": " + message;
            throw new BrokerUnavailableException(HttpStatus.BAD_GATEWAY, reason, e);
        } catch (RestClientException e) {
            if (isReadTimeout(e)) { // before the response, or partway through its body
                throw new BrokerUnavailableException(HttpStatus.GATEWAY_TIMEOUT,
                        "MQTT broker admin API did not answer in time", e);
            }
            if (e instanceof ResourceAccessException) {
                throw new BrokerUnavailableException(HttpStatus.SERVICE_UNAVAILABLE,
                        "MQTT broker admin API is unreachable", e);
            }
            throw new BrokerUnavailableException(HttpStatus.BAD_GATEWAY,
                    "unexpected response from the MQTT broker admin API", e);
        }
    }

    /**
     * A connect timeout means the broker is unreachable, so it doesn't count.
     * The JDK throws the same exception type for both; only the message differs.
     */
    private static boolean isReadTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException) {
                return !"Connect timed out".equalsIgnoreCase(t.getMessage());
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
