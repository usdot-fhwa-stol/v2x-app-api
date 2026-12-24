package usdot.v2x.app.api.models.dto.broker;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Runtime views of the MQTT broker, as returned by its internal admin API and
 * passed through by v2x-app-api.
 */
public final class BrokerRuntimeDtos {

    private BrokerRuntimeDtos() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "MQTT broker status and counters since it started")
    public record BrokerStatus(
            String version,
            Instant startedAt,
            long uptimeSeconds,
            long clientsConnected,
            @Schema(description = "Persistent sessions whose client is disconnected") long clientsDisconnected,
            @Schema(description = "Most clients connected at once since start") long clientsMaximum,
            long subscriptions,
            long retainedMessages,
            @Schema(description = "Retained messages with a publish or broker expiry deadline") long retainedMessagesWithExpiry,
            long inflightMessages,
            long messagesReceived,
            long messagesSent,
            @Schema(description = "Messages dropped because a subscriber was too slow") long messagesDropped,
            long bytesReceived,
            long bytesSent,
            @Schema(description = "Increments every time the broker reloads its configuration") long configVersion,
            Instant configLoadedAt,
            List<String> listeners) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "A subscription of a broker client")
    public record BrokerSubscription(String filter, int qos) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "A broker client: connected, or a persistent session whose client is disconnected")
    public record BrokerClient(
            String clientId,
            String username,
            @Schema(description = "Keycloak user ID (the token's sub), which the denylist takes. Absent for anonymous clients.", nullable = true) String subject,
            @Schema(description = "jwt or anonymous") String authMethod,
            boolean connected,
            @Schema(description = "When the client's token expires and the broker disconnects it. Absent for anonymous clients.", nullable = true) Instant tokenExpiresAt,
            Instant connectedAt,
            Instant disconnectedAt,
            String remoteAddress,
            @Schema(description = "tcp, tls or ws") String listener,
            @Schema(description = "3 (MQTT 3.1), 4 (MQTT 3.1.1) or 5 (MQTT 5)") int protocolVersion,
            boolean cleanSession,
            int subscriptionCount,
            int inflightMessages,
            @Schema(description = "PUBLISH packets received from this client since it was first seen") long messagesReceived,
            @Schema(description = "PUBLISH packets sent to this client since it was first seen") long messagesSent,
            long bytesReceived,
            long bytesSent,
            @Schema(description = "Publishes dropped because this client's outbound queue was full") long messagesDropped,
            @Schema(description = "Only when fetching a single client") List<BrokerSubscription> subscriptions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "Broker clients, sorted by client ID")
    public record BrokerClientList(List<BrokerClient> clients, int total, boolean truncated) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "A recent J2735 publish rejection. MQTT 5 clients stay connected; MQTT 3 clients are disconnected")
    public record BrokerRejection(
            String clientId,
            String username,
            String remoteAddress,
            String listener,
            int protocolVersion,
            String topic,
            String messageType,
            String reason,
            String error,
            Instant rejectedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "Recent client publish rejections, newest first")
    public record BrokerRejectionList(List<BrokerRejection> rejections, int total, boolean truncated) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "A retained message")
    public record BrokerRetainedMessage(
            String topic,
            int payloadSize,
            int qos,
            Instant publishedAt,
            @Schema(description = "Earliest expiry from the MQTT publish, broker cap or retained policy. Absent when none applies.") Instant expiresAt,
            @Schema(description = "Base64 payload, only with includePayload=true") String payloadBase64) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "Retained messages, sorted by topic")
    public record BrokerRetainedMessageList(List<BrokerRetainedMessage> messages, int total, boolean truncated) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "Result of a configuration reload")
    public record BrokerReloadResult(long configVersion) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "One mqtt_broker_ Prometheus sample. Go and process metrics are omitted.")
    public record BrokerMetricSample(String name, Map<String, String> labels, double value) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Schema(description = "Broker Prometheus samples since the process started")
    public record BrokerMetrics(List<BrokerMetricSample> samples) {
    }
}
