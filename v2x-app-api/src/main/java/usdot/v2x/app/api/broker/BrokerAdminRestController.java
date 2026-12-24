package usdot.v2x.app.api.broker;

import java.util.List;
import java.util.Set;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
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
import usdot.v2x.app.api.GlobalExceptionHandler;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/**
 * Admin endpoints for V2X-MB configuration: roles and ACL
 * rules, denied token subjects and retained message policies. POST upserts a
 * record. Changes reach the running broker within a second, through Postgres
 * notifications. Users and the roles they hold are managed in Keycloak.
 */
@Slf4j
@RestController
@RequestMapping(path = "/prd/v3/admin/broker", produces = MediaType.APPLICATION_JSON_VALUE)
@PreAuthorize("hasRole('ROLE_ADMIN')")
@RequiredArgsConstructor
@Tag(name = "V2X-MB Administration", description = "Admin-only management of roles, ACL rules, denied token subjects and retained message policies for the Vehicle-to-Everything Message Broker (V2X-MB)")
public class BrokerAdminRestController {

    /** Unique and foreign key violations. */
    private static final Set<String> LOST_RACE_SQL_STATES = Set.of("23505", "23503");

    private final BrokerAdminService adminService;
    private final SecurityContextUtils securityContextUtils;
    private final GlobalExceptionHandler globalExceptionHandler;

    // -------------------------------------------------------------------- roles

    @GetMapping("/roles")
    @Operation(summary = "List broker roles", security = @SecurityRequirement(name = "BearerAuth"))
    public List<BrokerRoleResponse> listRoles() {
        return adminService.listRoles();
    }

    @PostMapping("/roles")
    @Operation(summary = "Create or replace a broker role", description = "Upserts by name, which is the name of a client role of the Keycloak client v2x-mb; the rules replace the role's current rules. "
            + "A matching DENY rule wins over any ALLOW rule, and topics no rule allows are denied. "
            + "Connected clients get the new rules on their next publish or delivery.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Role saved"),
            @ApiResponse(responseCode = "400", description = "Invalid name or rule", content = @Content),
            @ApiResponse(responseCode = "409", description = "Changed by another request at the same time", content = @Content) })
    public BrokerRoleResponse upsertRole(@RequestBody BrokerRoleRequest request) {
        return adminService.upsertRole(request, username());
    }

    @GetMapping("/roles/{name}")
    @Operation(summary = "Get a broker role", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Role found"),
            @ApiResponse(responseCode = "404", description = "Role not found", content = @Content) })
    public BrokerRoleResponse getRole(@Parameter(example = "vehicle") @PathVariable("name") String name) {
        return adminService.getRole(name);
    }

    @DeleteMapping("/roles/{name}")
    @Operation(summary = "Delete a broker role", description = "The broker rejects logins with a token that still carries the role, "
            + "so remove it from users in Keycloak first", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Role deleted"),
            @ApiResponse(responseCode = "404", description = "Role not found", content = @Content) })
    public ResponseEntity<Void> deleteRole(@PathVariable("name") String name) {
        adminService.deleteRole(name, username());
        return ResponseEntity.ok().build();
    }

    // ---------------------------------------------------------- denied subjects

    @GetMapping("/denylist")
    @Operation(summary = "List denied token subjects", security = @SecurityRequirement(name = "BearerAuth"))
    public List<BrokerDeniedSubjectResponse> listDeniedSubjects() {
        return adminService.listDeniedSubjects();
    }

    @PostMapping("/denylist")
    @Operation(summary = "Deny a token subject", description = "Upserts by subject. Until expiresAt, the broker rejects the subject's logins; it also disconnects its "
            + "current sessions. To revoke a user, also disable the account in Keycloak, which stops new tokens, and set "
            + "expiresAt later than the expiry of every token already issued.", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Subject denied"),
            @ApiResponse(responseCode = "400", description = "Invalid subject, or expiresAt missing or not in the future", content = @Content),
            @ApiResponse(responseCode = "409", description = "Changed by another request at the same time", content = @Content) })
    public BrokerDeniedSubjectResponse upsertDeniedSubject(@RequestBody BrokerDeniedSubjectRequest request) {
        return adminService.upsertDeniedSubject(request, username());
    }

    @DeleteMapping("/denylist/{id}")
    @Operation(summary = "Remove a subject from the denylist", description = "The subject can connect again with any token that hasn't expired", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Entry deleted"),
            @ApiResponse(responseCode = "404", description = "Entry not found", content = @Content) })
    public ResponseEntity<Void> deleteDeniedSubject(@PathVariable("id") long id) {
        adminService.deleteDeniedSubject(id, username());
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
            @ApiResponse(responseCode = "400", description = "Invalid topic filter or ttlSeconds", content = @Content),
            @ApiResponse(responseCode = "409", description = "Changed by another request at the same time", content = @Content) })
    public BrokerRetainedPolicyResponse upsertRetainedPolicy(@RequestBody BrokerRetainedPolicyRequest request) {
        return adminService.upsertRetainedPolicy(request, username());
    }

    @DeleteMapping("/retained-policies/{id}")
    @Operation(summary = "Delete a retained message policy", description = "Retained messages it covered are kept until another policy applies or they are replaced", security = @SecurityRequirement(name = "BearerAuth"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Policy deleted"),
            @ApiResponse(responseCode = "404", description = "Policy not found", content = @Content) })
    public ResponseEntity<Void> deleteRetainedPolicy(@PathVariable("id") long id) {
        adminService.deleteRetainedPolicy(id, username());
        return ResponseEntity.ok().build();
    }

    /**
     * The service checks names and references before writing, so a unique or
     * foreign key violation means a concurrent request changed them since. Any
     * other violation is a server error.
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<?> handleConstraintViolation(ConstraintViolationException ex) {
        return LOST_RACE_SQL_STATES.contains(String.valueOf(ex.getSQLState())) ? handleLostRace(ex)
                : globalExceptionHandler.handleGenericException(ex);
    }

    /** A concurrent request created, changed or deleted the same records first. */
    @ExceptionHandler(ConcurrencyFailureException.class)
    public ResponseEntity<String> handleLostRace(Exception ex) {
        log.warn("Broker configuration change lost to a concurrent one: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body("another request changed the same configuration at the same time; reload it and try again");
    }

    private String username() {
        return securityContextUtils.getCurrentUsername();
    }
}
