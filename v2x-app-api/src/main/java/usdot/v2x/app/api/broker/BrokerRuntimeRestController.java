package usdot.v2x.app.api.broker;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerClient;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerClientList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerMetrics;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerRejectionList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerReloadResult;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerRetainedMessageList;
import usdot.v2x.app.api.models.dto.broker.BrokerRuntimeDtos.BrokerStatus;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/**
 * Admin endpoints for V2X-MB status, metrics, connected clients and
 * retained messages. Passed through to the broker's internal admin API.
 */
@Slf4j
@RestController
@RequestMapping(path = "/prd/v3/admin/broker", produces = MediaType.APPLICATION_JSON_VALUE)
@PreAuthorize("hasRole('ROLE_ADMIN')")
@RequiredArgsConstructor
@Tag(name = "V2X-MB Runtime", description = "Inspect V2X-MB status and manage connected clients and retained messages (Admin only)")
@ApiResponses({
        @ApiResponse(responseCode = "200", description = "OK"),
        @ApiResponse(responseCode = "502", description = "The broker answered with an error", content = @Content),
        @ApiResponse(responseCode = "503", description = "The broker is unreachable, or MQTT_BROKER_ADMIN_TOKEN isn't set", content = @Content),
        @ApiResponse(responseCode = "504", description = "The broker didn't answer in time", content = @Content) })
public class BrokerRuntimeRestController {

    private final BrokerRuntimeClient runtimeClient;
    private final SecurityContextUtils securityContextUtils;

    @GetMapping("/status")
    @Operation(summary = "Get broker status", description = "Version, uptime, client and message counters, and the loaded configuration version", security = @SecurityRequirement(name = "BearerAuth"))
    public BrokerStatus status() {
        return runtimeClient.status();
    }

    @GetMapping("/metrics")
    @Operation(summary = "Get broker metrics", description = "mqtt_broker_ Prometheus samples as JSON, including authentication, ACL denies and regional wide-area counters. Go and process metrics are omitted.", security = @SecurityRequirement(name = "BearerAuth"))
    public BrokerMetrics metrics() {
        return runtimeClient.metrics();
    }

    @GetMapping("/clients")
    @Operation(summary = "List broker clients", description = "Connected clients and persistent sessions whose client is disconnected, sorted by client ID", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "400", description = "Invalid limit", content = @Content)
    public BrokerClientList clients(
            @Parameter(description = "Only clients with this username") @RequestParam(name = "username", required = false) String username,
            @Parameter(description = "Most clients to return (1-10000, default 100)") @RequestParam(name = "limit", required = false) Integer limit) {
        return runtimeClient.clients(username, limit);
    }

    @GetMapping("/client")
    @Operation(summary = "Look up a client by exact MQTT ID", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "Missing clientId", content = @Content),
            @ApiResponse(responseCode = "404", description = "Client not found", content = @Content) })
    public BrokerClient clientById(@RequestParam("clientId") String clientId) {
        return client(clientId);
    }

    @DeleteMapping("/client")
    @Operation(summary = "Disconnect a client by exact MQTT ID", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "Missing clientId", content = @Content),
            @ApiResponse(responseCode = "404", description = "Client not found", content = @Content) })
    public ResponseEntity<Void> disconnectById(@RequestParam("clientId") String clientId) {
        return disconnect(clientId);
    }

    @GetMapping("/clients/{clientId}")
    @Operation(summary = "Get a broker client", description = "Includes the client's subscriptions", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Client not found", content = @Content)
    public BrokerClient client(@PathVariable("clientId") String clientId) {
        return runtimeClient.client(clientId);
    }

    @DeleteMapping("/clients/{clientId}")
    @Operation(summary = "Disconnect a broker client", description = "Disconnects the client and discards its session. The client can reconnect until its token expires; use the denylist to block it.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Client not found", content = @Content)
    public ResponseEntity<Void> disconnect(@PathVariable("clientId") String clientId) {
        runtimeClient.disconnect(clientId);
        log.info("Broker client '{}' disconnected by {}", clientId, securityContextUtils.getCurrentUsername());
        return ResponseEntity.ok().build();
    }

    @GetMapping("/rejections")
    @Operation(summary = "List recent client publish rejections", description = "Recent J2735 publish rejections, newest first, with at most one entry per client, topic and reason each minute", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "400", description = "Invalid limit", content = @Content)
    public BrokerRejectionList rejections(
            @Parameter(description = "Only rejections for this broker user") @RequestParam(name = "username", required = false) String username,
            @Parameter(description = "Most rejections to return (1-10000, default 100)") @RequestParam(name = "limit", required = false) Integer limit) {
        return runtimeClient.rejections(username, limit);
    }

    @GetMapping("/retained-messages")
    @Operation(summary = "List retained messages", description = "Retained messages on topics matching the filter, sorted by topic, with when a retained message policy will delete them", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "400", description = "Invalid filter or limit", content = @Content)
    public BrokerRetainedMessageList retainedMessages(
            @Parameter(description = "MQTT topic filter", example = "TIM/#") @RequestParam(name = "filter", required = false, defaultValue = "#") String filter,
            @Parameter(description = "Most messages to return (1-10000, default 100). With includePayload=true, 1-20 and default 20.") @RequestParam(name = "limit", required = false) Integer limit,
            @Parameter(description = "Include each payload, base64-encoded. At most 20 messages are then returned.") @RequestParam(name = "includePayload", required = false, defaultValue = "false") boolean includePayload) {
        return runtimeClient.retained(filter, limit, includePayload); // the broker validates the filter
    }

    @DeleteMapping("/retained-messages")
    @Operation(summary = "Delete a retained message", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "Missing topic, or topic has wildcards", content = @Content),
            @ApiResponse(responseCode = "404", description = "No retained message on that topic", content = @Content) })
    public ResponseEntity<Void> deleteRetainedMessage(
            @Parameter(description = "Topic of the retained message", example = "TIM/unsigned/J2735/1") @RequestParam(name = "topic") String topic) {
        runtimeClient.deleteRetained(topic); // the broker validates the topic
        log.info("Retained message on '{}' deleted by {}", topic, securityContextUtils.getCurrentUsername());
        return ResponseEntity.ok().build();
    }

    @PostMapping("/reload")
    @Operation(summary = "Reload broker configuration", description = "Makes the broker reload its configuration from the database now. "
            + "Not normally needed: the broker reloads by itself within a second of every change.", security = @SecurityRequirement(name = "BearerAuth"))
    public BrokerReloadResult reload() {
        BrokerReloadResult result = runtimeClient.reload();
        log.info("Broker configuration reload requested by {}", securityContextUtils.getCurrentUsername());
        return result;
    }
}
