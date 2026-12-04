package usdot.v2x.app.api.provider.admin;

import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import usdot.v2x.app.api.models.dto.provider.AclRuleRequest;
import usdot.v2x.app.api.models.dto.provider.AclRuleResponse;
import usdot.v2x.app.api.models.dto.provider.MessageTopicRequest;
import usdot.v2x.app.api.models.dto.provider.MessageTopicResponse;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.ProviderResponse;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointResponse;
import usdot.v2x.app.api.models.dto.provider.TopicVariableResponse;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/**
 * Admin endpoints for MQTT providers, their ACL rules, topic variables,
 * message topics and REST proxy endpoints. POST (PUT for topic variables and
 * message topics) upserts a record; DELETE soft-deletes providers and rules,
 * reverts topic variables to their default, and removes message topics and
 * REST endpoints.
 */
@RestController
@RequestMapping(path = "/prd/v3/admin/providers", produces = MediaType.APPLICATION_JSON_VALUE)
@PreAuthorize("hasRole('ROLE_ADMIN')")
@RequiredArgsConstructor
@Tag(name = "Provider Administration", description = "Manage MQTT providers, ACL rules, topic variables, message topics and REST proxy endpoints (Admin only)")
public class ProviderAdminRestController {

    private final ProviderAdminService adminService;
    private final SecurityContextUtils securityContextUtils;

    // ---------------------------------------------------------------- providers

    @GetMapping
    @Operation(summary = "List providers", description = "Lists every provider that has not been deleted, enabled or not", security = @SecurityRequirement(name = "BearerAuth"))
    public List<ProviderResponse> listProviders() {
        return adminService.listProviders().stream().map(ProviderResponse::from).toList();
    }

    @PostMapping
    @Operation(summary = "Create or replace a provider", description = "Upserts by key. Omitted optional fields take their defaults. Recreating a deleted provider reactivates it.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Provider saved"),
            @ApiResponse(responseCode = "400", description = "Invalid provider") })
    public ProviderResponse upsertProvider(@RequestBody ProviderRequest request) {
        return ProviderResponse.from(adminService.upsertProvider(request, username()));
    }

    @GetMapping("/{key}")
    @Operation(summary = "Get a provider", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found")
    public ProviderResponse getProvider(@Parameter(example = "av") @PathVariable("key") String key) {
        return ProviderResponse.from(adminService.getProvider(key));
    }

    @DeleteMapping("/{key}")
    @Operation(summary = "Delete a provider", description = "Soft-deletes the provider; the app stops seeing it immediately", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found")
    public ResponseEntity<Void> deleteProvider(@PathVariable("key") String key) {
        adminService.deleteProvider(key, username());
        return ResponseEntity.ok().build();
    }

    @PostMapping("/{key}/enable")
    @Operation(summary = "Enable a provider", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "A STATIC provider has no host, protocol or port"),
            @ApiResponse(responseCode = "404", description = "Provider not found") })
    public ProviderResponse enableProvider(@PathVariable("key") String key) {
        return ProviderResponse.from(adminService.setEnabled(key, true, username()));
    }

    @PostMapping("/{key}/disable")
    @Operation(summary = "Disable a provider", description = "The app stops using the provider immediately", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found")
    public ProviderResponse disableProvider(@PathVariable("key") String key) {
        return ProviderResponse.from(adminService.setEnabled(key, false, username()));
    }

    // ---------------------------------------------------------------- ACL rules

    @GetMapping("/{key}/acl-rules")
    @Operation(summary = "List a provider's ACL rules", description = "Topic templates are shown as stored, with variables unresolved", security = @SecurityRequirement(name = "BearerAuth"))
    public List<AclRuleResponse> listRules(@PathVariable("key") String key) {
        return adminService.listRules(key).stream().map(AclRuleResponse::from).toList();
    }

    @PostMapping("/{key}/acl-rules")
    @Operation(summary = "Create or replace an ACL rule", description = "Upserts by name. Templates, geohash settings and the subscribe limit are validated against the provider's effective topic variables.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Rule saved"),
            @ApiResponse(responseCode = "400", description = "Invalid rule, unknown variable, or subscribe limit exceeded"),
            @ApiResponse(responseCode = "404", description = "Provider not found") })
    public AclRuleResponse upsertRule(@PathVariable("key") String key, @RequestBody AclRuleRequest request) {
        return AclRuleResponse.from(adminService.upsertRule(key, request, username()));
    }

    @DeleteMapping("/{key}/acl-rules/{name}")
    @Operation(summary = "Delete an ACL rule", description = "Soft-deletes the rule", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider or rule not found")
    public ResponseEntity<Void> deleteRule(@PathVariable("key") String key, @PathVariable("name") String name) {
        adminService.deleteRule(key, name, username());
        return ResponseEntity.ok().build();
    }

    // ---------------------------------------------------------- topic variables

    @GetMapping("/{key}/topic-variables")
    @Operation(summary = "List topic variables", description = "Effective values of each {name} variable, and whether they come from an admin override or the environment default", security = @SecurityRequirement(name = "BearerAuth"))
    public List<TopicVariableResponse> listVariables(@PathVariable("key") String key) {
        return adminService.listVariables(key);
    }

    @GetMapping("/{key}/topic-variables/{name}")
    @Operation(summary = "Get a topic variable", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider or variable not found")
    public TopicVariableResponse getVariable(@PathVariable("key") String key, @PathVariable("name") String name) {
        return adminService.getVariable(key, name);
    }

    @PutMapping("/{key}/topic-variables/{name}")
    @Operation(summary = "Set a topic variable", description = "Body is the ordered list of values, e.g. [\"DDOT\", \"Raven\"]. Overrides the environment default and takes effect immediately.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Variable set"),
            @ApiResponse(responseCode = "400", description = "Empty list, duplicate value, or a value that isn't a literal topic level"),
            @ApiResponse(responseCode = "404", description = "Provider not found"),
            @ApiResponse(responseCode = "409", description = "An ACL rule would become invalid, e.g. exceed its subscribe limit") })
    public TopicVariableResponse setVariable(@PathVariable("key") String key, @PathVariable("name") String name,
            @RequestBody List<String> values) {
        return adminService.setVariable(key, name, values, username());
    }

    @DeleteMapping("/{key}/topic-variables/{name}")
    @Operation(summary = "Revert a topic variable to its default", description = "Deletes the admin override so the environment default applies again", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "404", description = "Provider not found, or the variable has no override"),
            @ApiResponse(responseCode = "409", description = "An ACL rule uses the variable and would become invalid without the override") })
    public ResponseEntity<Void> deleteVariable(@PathVariable("key") String key, @PathVariable("name") String name) {
        adminService.deleteVariable(key, name, username());
        return ResponseEntity.ok().build();
    }

    // ----------------------------------------------------------- message topics

    @GetMapping("/{key}/message-topics")
    @Operation(summary = "List message topics", description = "The topic the app uses for each message type and direction, "
            + "with its payload format and encoding. Topics are shown as stored, with variables unresolved.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider not found")
    public List<MessageTopicResponse> listMessageTopics(@Parameter(example = "av") @PathVariable("key") String key) {
        return adminService.listMessageTopics(key);
    }

    @GetMapping("/{key}/message-topics/{direction}/{messageType}")
    @Operation(summary = "Get the topic for one message type and direction", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "Invalid direction"),
            @ApiResponse(responseCode = "404", description = "Provider or message topic not found") })
    public MessageTopicResponse getMessageTopic(@Parameter(example = "av") @PathVariable("key") String key,
            @Parameter(description = "PUBLISH or SUBSCRIBE", example = "SUBSCRIBE") @PathVariable("direction") String direction,
            @Parameter(description = "J2735 message type code", example = "MAP") @PathVariable("messageType") String messageType) {
        return adminService.getMessageTopic(key, direction, messageType);
    }

    @PutMapping("/{key}/message-topics/{direction}/{messageType}")
    @Operation(summary = "Create or replace the topic for one message type and direction", description = "Sets the topic "
            + "template, payload format (omit for the provider's) and payload encoding (BINARY or HEX, default BINARY). "
            + "The topic must resolve with the provider's topic variables, a publish topic must be a single topic, and "
            + "the topic must be allowed by an active ACL rule (not checked for ETX).", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Message topic saved"),
            @ApiResponse(responseCode = "400", description = "Invalid direction, message type, topic, payload format or encoding, or the topic isn't allowed by any ACL rule"),
            @ApiResponse(responseCode = "404", description = "Provider not found") })
    public MessageTopicResponse upsertMessageTopic(@Parameter(example = "av") @PathVariable("key") String key,
            @Parameter(description = "PUBLISH or SUBSCRIBE", example = "SUBSCRIBE") @PathVariable("direction") String direction,
            @Parameter(description = "J2735 message type code", example = "MAP") @PathVariable("messageType") String messageType,
            @RequestBody MessageTopicRequest request) {
        return adminService.upsertMessageTopic(key, direction, messageType, request, username());
    }

    @DeleteMapping("/{key}/message-topics/{direction}/{messageType}")
    @Operation(summary = "Delete the topic for one message type and direction", description = "The app stops using the message type in that direction for this provider.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "Invalid direction"),
            @ApiResponse(responseCode = "404", description = "Provider or message topic not found") })
    public ResponseEntity<Void> deleteMessageTopic(@PathVariable("key") String key,
            @PathVariable("direction") String direction, @PathVariable("messageType") String messageType) {
        adminService.deleteMessageTopic(key, direction, messageType, username());
        return ResponseEntity.ok().build();
    }

    // ----------------------------------------------------------- REST endpoints

    @GetMapping("/{key}/rest-endpoints")
    @Operation(summary = "List REST proxy endpoints", security = @SecurityRequirement(name = "BearerAuth"))
    public List<RestEndpointResponse> listRestEndpoints(@PathVariable("key") String key) {
        return adminService.listRestEndpoints(key).stream().map(RestEndpointResponse::from).toList();
    }

    @PostMapping("/{key}/rest-endpoints")
    @Operation(summary = "Create or replace a REST proxy endpoint", description = "Upserts by name. The path is relative to the provider's REST base URL.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Endpoint saved"),
            @ApiResponse(responseCode = "400", description = "Invalid name, path, method or role"),
            @ApiResponse(responseCode = "404", description = "Provider not found") })
    public RestEndpointResponse upsertRestEndpoint(@PathVariable("key") String key,
            @RequestBody RestEndpointRequest request) {
        return RestEndpointResponse.from(adminService.upsertRestEndpoint(key, request, username()));
    }

    @DeleteMapping("/{key}/rest-endpoints/{name}")
    @Operation(summary = "Delete a REST proxy endpoint", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Provider or endpoint not found")
    public ResponseEntity<Void> deleteRestEndpoint(@PathVariable("key") String key,
            @PathVariable("name") String name) {
        adminService.deleteRestEndpoint(key, name, username());
        return ResponseEntity.ok().build();
    }

    private String username() {
        return securityContextUtils.getCurrentUsername();
    }
}
