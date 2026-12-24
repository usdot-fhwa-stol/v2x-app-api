package usdot.v2x.app.api.broker;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.broker.MqttBrokerAclRule;
import usdot.v2x.app.api.models.broker.MqttBrokerDeniedSubject;
import usdot.v2x.app.api.models.broker.MqttBrokerRetainedPolicy;
import usdot.v2x.app.api.models.broker.MqttBrokerRole;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyResponse;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleResponse;
import usdot.v2x.app.api.repositories.broker.MqttBrokerDeniedSubjectRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRetainedPolicyRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRoleRepository;

/**
 * Admin operations on the MQTT broker's configuration: roles and their ACL
 * rules, denied token subjects and retained message policies. Every change is
 * written to Postgres, whose triggers notify the broker, which reloads within a
 * second. Users and the roles they hold are managed in Keycloak.
 * <p>
 * Validation failures throw {@link IllegalArgumentException} (HTTP 400);
 * missing records throw {@link BrokerNotFoundException} (404).
 */
@Slf4j
@Service
public class BrokerAdminService {

    // Names are used in URL paths, where "." and ".." can't be addressed.
    static final Pattern ROLE_NAME = Pattern.compile("^(?!\\.{1,2}$)[A-Za-z0-9_.-]{1,64}$");
    /** OpenID Connect limits {@code sub} to 255 ASCII characters. */
    static final Pattern SUBJECT = Pattern.compile("^[\\x20-\\x7E]{1,255}$");
    static final int MAX_DESCRIPTION_LENGTH = 1024;
    static final int MAX_RULES_PER_ROLE = 1000;
    static final long MAX_TTL_SECONDS = 315_360_000L;

    private final MqttBrokerRoleRepository roleRepository;
    private final MqttBrokerDeniedSubjectRepository deniedSubjectRepository;
    private final MqttBrokerRetainedPolicyRepository policyRepository;
    private Clock clock = Clock.systemUTC();

    public BrokerAdminService(MqttBrokerRoleRepository roleRepository,
            MqttBrokerDeniedSubjectRepository deniedSubjectRepository,
            MqttBrokerRetainedPolicyRepository policyRepository) {
        this.roleRepository = roleRepository;
        this.deniedSubjectRepository = deniedSubjectRepository;
        this.policyRepository = policyRepository;
    }

    /** For tests. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    // -------------------------------------------------------------------- roles

    @Transactional(readOnly = true)
    public List<BrokerRoleResponse> listRoles() {
        return roleRepository.findAllByOrderByNameAsc().stream().map(BrokerRoleResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public BrokerRoleResponse getRole(String name) {
        return BrokerRoleResponse.from(findRole(name));
    }

    /**
     * Creates a role, or replaces an existing role's description and rules.
     * Connected clients get the new rules on their next publish or delivery.
     */
    @Transactional
    public BrokerRoleResponse upsertRole(BrokerRoleRequest request, String username) {
        String name = request.getName();
        if (name == null || !ROLE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("name must be 1-64 letters, digits, '_', '.' or '-', "
                    + "and not '.' or '..'");
        }
        String description = description(request.getDescription());
        List<BrokerAclRuleDto> rules = validateRules(request.getRules());

        MqttBrokerRole role = roleRepository.findForUpdateByName(name).orElse(null);
        if (role == null) {
            role = new MqttBrokerRole();
            role.setName(name);
            role.setCreatedBy(username);
        } else if (!role.getRules().isEmpty()) {
            // Delete the old rules before inserting the new ones, so a rule kept
            // as is doesn't hit the (role, filter, action) unique constraint.
            role.getRules().clear();
            roleRepository.saveAndFlush(role);
        }
        role.setDescription(description);
        role.setUpdatedBy(username);
        // Changing only the rules doesn't update the role's row by itself.
        role.setUpdatedAt(clock.instant());
        int order = 0;
        for (BrokerAclRuleDto dto : rules) {
            MqttBrokerAclRule rule = new MqttBrokerAclRule();
            rule.setRole(role);
            rule.setTopicFilter(dto.getTopicFilter());
            rule.setAction(dto.getAction());
            rule.setPermission(dto.getPermission());
            rule.setRuleOrder(order++);
            role.getRules().add(rule);
        }
        MqttBrokerRole saved = roleRepository.saveAndFlush(role);
        log.info("Broker role '{}' saved by {} with {} rules", name, username, rules.size());
        return BrokerRoleResponse.from(saved);
    }

    /**
     * Deletes a role. The broker rejects logins with a token that still carries
     * it, so remove the client role from users in Keycloak first.
     */
    @Transactional
    public void deleteRole(String name, String username) {
        MqttBrokerRole role = roleRepository.findForUpdateByName(name).orElseThrow(() -> roleNotFound(name));
        roleRepository.delete(role);
        log.info("Broker role '{}' deleted by {}", name, username);
    }

    private List<BrokerAclRuleDto> validateRules(List<BrokerAclRuleDto> rules) {
        if (rules == null) {
            return List.of();
        }
        if (rules.size() > MAX_RULES_PER_ROLE) {
            throw new IllegalArgumentException("a role can have at most " + MAX_RULES_PER_ROLE + " rules");
        }
        List<BrokerAclRuleDto> result = new ArrayList<>(rules.size());
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rules.size(); i++) {
            BrokerAclRuleDto rule = rules.get(i);
            if (rule == null) {
                throw new IllegalArgumentException("rules[" + i + "] is null");
            }
            String filter;
            try {
                filter = BrokerTopicFilters.validateAclFilter(rule.getTopicFilter());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("rules[" + i + "]: " + e.getMessage());
            }
            if (rule.getAction() == null) {
                throw new IllegalArgumentException("rules[" + i + "]: action is required (PUBLISH, SUBSCRIBE or ALL)");
            }
            BrokerAclPermission permission = rule.getPermission() == null ? BrokerAclPermission.ALLOW
                    : rule.getPermission();
            if (!seen.add(filter + '\u0000' + rule.getAction())) {
                throw new IllegalArgumentException("rules[" + i + "]: duplicate rule for '" + filter + "' and "
                        + rule.getAction());
            }
            result.add(new BrokerAclRuleDto(filter, rule.getAction(), permission));
        }
        return result;
    }

    private MqttBrokerRole findRole(String name) {
        return roleRepository.findByName(name).orElseThrow(() -> roleNotFound(name));
    }

    private static BrokerNotFoundException roleNotFound(String name) {
        return new BrokerNotFoundException("broker role '" + name + "' not found");
    }

    // ---------------------------------------------------------- denied subjects

    @Transactional(readOnly = true)
    public List<BrokerDeniedSubjectResponse> listDeniedSubjects() {
        return deniedSubjectRepository.findAllByOrderBySubjectAsc().stream().map(BrokerDeniedSubjectResponse::from)
                .toList();
    }

    /**
     * Denies a token subject until a given time, or replaces its current entry.
     * The broker disconnects the subject's sessions and rejects its logins.
     */
    @Transactional
    public BrokerDeniedSubjectResponse upsertDeniedSubject(BrokerDeniedSubjectRequest request, String adminUsername) {
        String subject = request.getSubject() == null ? "" : request.getSubject().strip();
        if (!SUBJECT.matcher(subject).matches()) {
            throw new IllegalArgumentException("subject must be 1-255 printable ASCII characters");
        }
        Instant expiresAt = request.getExpiresAt();
        if (expiresAt == null || !expiresAt.isAfter(clock.instant())) {
            throw new IllegalArgumentException("expiresAt is required and must be in the future");
        }
        String description = description(request.getDescription());
        MqttBrokerDeniedSubject denied = deniedSubjectRepository.findBySubject(subject).orElse(null);
        if (denied == null) {
            denied = new MqttBrokerDeniedSubject();
            denied.setSubject(subject);
            denied.setCreatedBy(adminUsername);
        }
        denied.setExpiresAt(expiresAt);
        denied.setDescription(description);
        denied.setUpdatedBy(adminUsername);
        MqttBrokerDeniedSubject saved = deniedSubjectRepository.saveAndFlush(denied);
        log.info("Broker subject '{}' denied until {} by {}", subject, expiresAt, adminUsername);
        return BrokerDeniedSubjectResponse.from(saved);
    }

    @Transactional
    public void deleteDeniedSubject(long id, String adminUsername) {
        MqttBrokerDeniedSubject denied = deniedSubjectRepository.findById(id)
                .orElseThrow(() -> new BrokerNotFoundException("broker denylist entry " + id + " not found"));
        deniedSubjectRepository.delete(denied);
        log.info("Broker subject '{}' removed from the denylist by {}", denied.getSubject(), adminUsername);
    }

    // ------------------------------------------------------ retained policies

    @Transactional(readOnly = true)
    public List<BrokerRetainedPolicyResponse> listRetainedPolicies() {
        return policyRepository.findAllByOrderByTopicFilterAsc().stream().map(BrokerRetainedPolicyResponse::from)
                .toList();
    }

    /**
     * Creates or replaces a retained message policy, by topic filter. The
     * broker applies it to retained messages already stored too, counting from
     * when each was published.
     */
    @Transactional
    public BrokerRetainedPolicyResponse upsertRetainedPolicy(BrokerRetainedPolicyRequest request,
            String adminUsername) {
        String filter = BrokerTopicFilters.validatePolicyFilter(request.getTopicFilter());
        Long ttl = request.getTtlSeconds();
        if (ttl == null || ttl < 1 || ttl > MAX_TTL_SECONDS) {
            throw new IllegalArgumentException("ttlSeconds must be between 1 and " + MAX_TTL_SECONDS);
        }
        String description = description(request.getDescription());
        MqttBrokerRetainedPolicy policy = policyRepository.findByTopicFilter(filter).orElse(null);
        if (policy == null) {
            policy = new MqttBrokerRetainedPolicy();
            policy.setTopicFilter(filter);
            policy.setCreatedBy(adminUsername);
        }
        policy.setTtlSeconds(ttl);
        policy.setDescription(description);
        policy.setUpdatedBy(adminUsername);
        MqttBrokerRetainedPolicy saved = policyRepository.saveAndFlush(policy);
        log.info("Broker retained policy '{}' ({}s) saved by {}", filter, ttl, adminUsername);
        return BrokerRetainedPolicyResponse.from(saved);
    }

    @Transactional
    public void deleteRetainedPolicy(long id, String adminUsername) {
        MqttBrokerRetainedPolicy policy = policyRepository.findById(id)
                .orElseThrow(() -> new BrokerNotFoundException("broker retained policy " + id + " not found"));
        policyRepository.delete(policy);
        log.info("Broker retained policy '{}' deleted by {}", policy.getTopicFilter(), adminUsername);
    }

    // ------------------------------------------------------------------ helpers

    private static String description(String description) {
        if (description != null && description.length() > MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("description is longer than " + MAX_DESCRIPTION_LENGTH
                    + " characters");
        }
        return description == null || description.isBlank() ? null : description;
    }
}
