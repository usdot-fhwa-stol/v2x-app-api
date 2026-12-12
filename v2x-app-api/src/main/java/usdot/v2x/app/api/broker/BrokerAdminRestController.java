package usdot.v2x.app.api.broker;

import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import usdot.v2x.app.api.models.dto.broker.BrokerCertificateRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerCertificateResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerTrustedCaRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerTrustedCaResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerUserRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerUserResponse;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/**
 * Admin endpoints for V2X-MB configuration: roles and ACL
 * rules, users, client certificates, trusted client CAs and retained message
 * policies. POST upserts a record. Changes reach the running broker within a
 * second, through Postgres notifications.
 */
@RestController
@RequestMapping(path = "/prd/v3/admin/broker", produces = MediaType.APPLICATION_JSON_VALUE)
@PreAuthorize("hasRole('ROLE_ADMIN')")
@RequiredArgsConstructor
@Tag(name = "V2X-MB Administration", description = "Admin-only management of users, roles, ACL rules, client certificates and retained message policies for the Vehicle-to-Everything Message Broker (V2X-MB)")
public class BrokerAdminRestController {

    private final BrokerAdminService adminService;
    private final SecurityContextUtils securityContextUtils;

    // -------------------------------------------------------------------- roles

    @GetMapping("/roles")
    @Operation(summary = "List broker roles", security = @SecurityRequirement(name = "BearerAuth"))
    public List<BrokerRoleResponse> listRoles() {
        return adminService.listRoles();
    }

    @PostMapping("/roles")
    @Operation(summary = "Create or replace a broker role", description = "Upserts by name; the rules replace the role's current rules. "
            + "A matching DENY rule wins over any ALLOW rule, and topics no rule allows are denied. "
            + "Connected clients get the new rules on their next publish or delivery.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Role saved"),
            @ApiResponse(responseCode = "400", description = "Invalid name or rule") })
    public BrokerRoleResponse upsertRole(@RequestBody BrokerRoleRequest request) {
        return adminService.upsertRole(request, username());
    }

    @GetMapping("/roles/{name}")
    @Operation(summary = "Get a broker role", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Role not found")
    public BrokerRoleResponse getRole(@Parameter(example = "vehicle") @PathVariable("name") String name) {
        return adminService.getRole(name);
    }

    @DeleteMapping("/roles/{name}")
    @Operation(summary = "Delete a broker role", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "404", description = "Role not found"),
            @ApiResponse(responseCode = "409", description = "Users still have the role") })
    public ResponseEntity<Void> deleteRole(@PathVariable("name") String name) {
        adminService.deleteRole(name, username());
        return ResponseEntity.ok().build();
    }

    // -------------------------------------------------------------------- users

    @GetMapping("/users")
    @Operation(summary = "List broker users", security = @SecurityRequirement(name = "BearerAuth"))
    public List<BrokerUserResponse> listUsers(
            @Parameter(description = "Only users with this role") @RequestParam(name = "role", required = false) String role) {
        return adminService.listUsers(role);
    }

    @PostMapping("/users")
    @Operation(summary = "Create or replace a broker user", description = "Upserts by username. Omitting password keeps the current one. "
            + "Changing the password, disabling the user or changing its certificates disconnects its clients.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "User saved"),
            @ApiResponse(responseCode = "400", description = "Invalid username or password, or unknown role") })
    public BrokerUserResponse upsertUser(@RequestBody BrokerUserRequest request) {
        return adminService.upsertUser(request, username());
    }

    @GetMapping("/users/{username}")
    @Operation(summary = "Get a broker user", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "User not found")
    public BrokerUserResponse getUser(@Parameter(example = "obu-1234") @PathVariable("username") String username) {
        return adminService.getUser(username);
    }

    @DeleteMapping("/users/{username}")
    @Operation(summary = "Delete a broker user", description = "Also deletes its client certificates and disconnects its clients", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "User not found")
    public ResponseEntity<Void> deleteUser(@PathVariable("username") String username) {
        adminService.deleteUser(username, username());
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/users/{username}/password")
    @Operation(summary = "Remove a broker user's password", description = "The user can then log in only with a client certificate", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "User not found")
    public BrokerUserResponse clearPassword(@PathVariable("username") String username) {
        return adminService.clearPassword(username, username());
    }

    // ------------------------------------------------------ client certificates

    @GetMapping("/users/{username}/certificates")
    @Operation(summary = "List a broker user's client certificates", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "User not found")
    public List<BrokerCertificateResponse> listCertificates(@PathVariable("username") String username) {
        return adminService.listCertificates(username);
    }

    @PostMapping("/users/{username}/certificates")
    @Operation(summary = "Pin a client certificate to a broker user", description = "A client presenting this certificate on the TLS listener logs in as the user", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Certificate pinned"),
            @ApiResponse(responseCode = "400", description = "Not a single valid, unexpired PEM certificate"),
            @ApiResponse(responseCode = "404", description = "User not found"),
            @ApiResponse(responseCode = "409", description = "Certificate already pinned") })
    public BrokerCertificateResponse addCertificate(@PathVariable("username") String username,
            @RequestBody BrokerCertificateRequest request) {
        return adminService.addCertificate(username, request, username());
    }

    @DeleteMapping("/users/{username}/certificates/{fingerprint}")
    @Operation(summary = "Unpin a client certificate", description = "Disconnects clients that logged in with it", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "User not found, or certificate not pinned to it")
    public ResponseEntity<Void> deleteCertificate(@PathVariable("username") String username,
            @Parameter(description = "SHA-256 fingerprint in hex") @PathVariable("fingerprint") String fingerprint) {
        adminService.deleteCertificate(username, fingerprint, username());
        return ResponseEntity.ok().build();
    }

    // -------------------------------------------------------------- trusted CAs

    @GetMapping("/trusted-cas")
    @Operation(summary = "List trusted client CAs", security = @SecurityRequirement(name = "BearerAuth"))
    public List<BrokerTrustedCaResponse> listTrustedCas() {
        return adminService.listTrustedCas();
    }

    @PostMapping("/trusted-cas")
    @Operation(summary = "Create or replace a trusted client CA", description = "Upserts by name. With MQTT_BROKER_TLS_CN_AUTH=true on the broker, a client "
            + "certificate this CA issued logs in as the broker user named by its common name.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "CA saved"),
            @ApiResponse(responseCode = "400", description = "Not a single valid, unexpired CA certificate"),
            @ApiResponse(responseCode = "409", description = "Certificate already trusted under another name") })
    public BrokerTrustedCaResponse upsertTrustedCa(@RequestBody BrokerTrustedCaRequest request) {
        return adminService.upsertTrustedCa(request, username());
    }

    @DeleteMapping("/trusted-cas/{name}")
    @Operation(summary = "Delete a trusted client CA", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "CA not found")
    public ResponseEntity<Void> deleteTrustedCa(@PathVariable("name") String name) {
        adminService.deleteTrustedCa(name, username());
        return ResponseEntity.ok().build();
    }

    // ------------------------------------------------------ retained policies

    @GetMapping("/retained-policies")
    @Operation(summary = "List retained message policies", security = @SecurityRequirement(name = "BearerAuth"))
    public List<BrokerRetainedPolicyResponse> listRetainedPolicies() {
        return adminService.listRetainedPolicies();
    }

    @PostMapping("/retained-policies")
    @Operation(summary = "Create or replace a retained message policy", description = "Upserts by topic filter. Retained messages on matching topics "
            + "are deleted ttlSeconds after they were published, including messages already retained. When several "
            + "filters match a topic, the most specific one applies.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Policy saved"),
            @ApiResponse(responseCode = "400", description = "Invalid topic filter or ttlSeconds") })
    public BrokerRetainedPolicyResponse upsertRetainedPolicy(@RequestBody BrokerRetainedPolicyRequest request) {
        return adminService.upsertRetainedPolicy(request, username());
    }

    @DeleteMapping("/retained-policies/{id}")
    @Operation(summary = "Delete a retained message policy", description = "Retained messages it covered are kept until another policy applies or they are replaced", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponse(responseCode = "404", description = "Policy not found")
    public ResponseEntity<Void> deleteRetainedPolicy(@PathVariable("id") long id) {
        adminService.deleteRetainedPolicy(id, username());
        return ResponseEntity.ok().build();
    }

    private String username() {
        return securityContextUtils.getCurrentUsername();
    }
}
