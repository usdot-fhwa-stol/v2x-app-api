package usdot.v2x.app.api.broker;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;
import usdot.v2x.app.api.broker.BrokerCertificates.ParsedCertificate;
import usdot.v2x.app.api.models.broker.BrokerAclPermission;
import usdot.v2x.app.api.models.broker.MqttBrokerAclRule;
import usdot.v2x.app.api.models.broker.MqttBrokerClientCertificate;
import usdot.v2x.app.api.models.broker.MqttBrokerRetainedPolicy;
import usdot.v2x.app.api.models.broker.MqttBrokerRole;
import usdot.v2x.app.api.models.broker.MqttBrokerTrustedCa;
import usdot.v2x.app.api.models.broker.MqttBrokerUser;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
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
import usdot.v2x.app.api.repositories.broker.MqttBrokerClientCertificateRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRetainedPolicyRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRoleRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerTrustedCaRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerUserRepository;

/**
 * Admin operations on the MQTT broker's configuration: roles and their ACL
 * rules, users, pinned client certificates, trusted client CAs and retained
 * message policies. Every change is written to Postgres, whose triggers notify
 * the broker, which reloads within a second.
 * <p>
 * Validation failures throw {@link IllegalArgumentException} (HTTP 400);
 * missing records throw {@link BrokerNotFoundException} (404); conflicts
 * throw {@link BrokerConflictException} (409).
 */
@Slf4j
@Service
public class BrokerAdminService {

    static final Pattern ROLE_NAME = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_.@:-]{1,128}$");
    static final Pattern CA_NAME = ROLE_NAME;
    static final int MAX_DESCRIPTION_LENGTH = 1024;
    static final int MAX_RULES_PER_ROLE = 1000;
    static final int MAX_ROLES_PER_USER = 100;
    static final int MAX_CERTIFICATES_PER_USER = 100;
    /** bcrypt only uses the first 72 bytes of a password. */
    static final int MAX_PASSWORD_BYTES = 72;
    static final long MAX_TTL_SECONDS = 315_360_000L;

    private final MqttBrokerRoleRepository roleRepository;
    private final MqttBrokerUserRepository userRepository;
    private final MqttBrokerClientCertificateRepository certificateRepository;
    private final MqttBrokerTrustedCaRepository trustedCaRepository;
    private final MqttBrokerRetainedPolicyRepository policyRepository;
    private final BrokerProperties properties;
    private final BCryptPasswordEncoder passwordEncoder;
    private Clock clock = Clock.systemUTC();

    public BrokerAdminService(MqttBrokerRoleRepository roleRepository, MqttBrokerUserRepository userRepository,
            MqttBrokerClientCertificateRepository certificateRepository,
            MqttBrokerTrustedCaRepository trustedCaRepository, MqttBrokerRetainedPolicyRepository policyRepository,
            BrokerProperties properties) {
        this.roleRepository = roleRepository;
        this.userRepository = userRepository;
        this.certificateRepository = certificateRepository;
        this.trustedCaRepository = trustedCaRepository;
        this.policyRepository = policyRepository;
        this.properties = properties;
        this.passwordEncoder = new BCryptPasswordEncoder(properties.getBcryptStrength());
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
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String name = request.getName();
        if (name == null || !ROLE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("name must be 1-64 letters, digits, '_', '.' or '-'");
        }
        String description = description(request.getDescription());
        List<BrokerAclRuleDto> rules = validateRules(request.getRules());

        MqttBrokerRole role = roleRepository.findByName(name).orElse(null);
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
     * Deletes a role.
     *
     * @throws BrokerConflictException when users still have the role
     */
    @Transactional
    public void deleteRole(String name, String username) {
        MqttBrokerRole role = findRole(name);
        List<String> users = userRepository.findAllByRoles_NameOrderByUsernameAsc(name).stream()
                .map(MqttBrokerUser::getUsername).toList();
        if (!users.isEmpty()) {
            throw new BrokerConflictException("role '" + name + "' is assigned to " + users.size()
                    + " user(s), e.g. '" + users.get(0) + "'; remove it from them first");
        }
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
        return roleRepository.findByName(name)
                .orElseThrow(() -> new BrokerNotFoundException("broker role '" + name + "' not found"));
    }

    // -------------------------------------------------------------------- users

    @Transactional(readOnly = true)
    public List<BrokerUserResponse> listUsers(String role) {
        List<MqttBrokerUser> users = role == null || role.isBlank() ? userRepository.findAllByOrderByUsernameAsc()
                : userRepository.findAllByRoles_NameOrderByUsernameAsc(role);
        return users.stream().map(u -> BrokerUserResponse.from(u, certificateRepository.countByUserId(u.getId())))
                .toList();
    }

    @Transactional(readOnly = true)
    public BrokerUserResponse getUser(String username) {
        MqttBrokerUser user = findUser(username);
        return BrokerUserResponse.from(user, certificateRepository.countByUserId(user.getId()));
    }

    /**
     * Creates a user, or replaces an existing user's settings. A password
     * change, disabling the user, or removing its roles takes effect at once:
     * the broker disconnects the user's clients on credential changes and
     * applies role changes to the next publish or delivery.
     */
    @Transactional
    public BrokerUserResponse upsertUser(BrokerUserRequest request, String adminUsername) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String name = request.getUsername();
        if (name == null || !USERNAME.matcher(name).matches()) {
            throw new IllegalArgumentException("username must be 1-128 letters, digits, '_', '.', '@', ':' or '-'");
        }
        String description = description(request.getDescription());
        Set<MqttBrokerRole> roles = resolveRoles(request.getRoles());
        String passwordHash = request.getPassword() == null ? null : hashPassword(request.getPassword());

        MqttBrokerUser user = userRepository.findByUsername(name).orElse(null);
        if (user == null) {
            user = new MqttBrokerUser();
            user.setUsername(name);
            user.setCreatedBy(adminUsername);
        }
        if (passwordHash != null) {
            user.setPasswordHash(passwordHash);
        }
        user.setEnabled(request.getEnabled() == null || request.getEnabled());
        user.setDescription(description);
        user.getRoles().clear();
        user.getRoles().addAll(roles);
        user.setUpdatedBy(adminUsername);
        MqttBrokerUser saved = userRepository.saveAndFlush(user);
        log.info("Broker user '{}' saved by {} (enabled={}, roles={}, password {})", name, adminUsername,
                saved.isEnabled(), roles.stream().map(MqttBrokerRole::getName).toList(),
                passwordHash != null ? "changed" : "unchanged");
        return BrokerUserResponse.from(saved, certificateRepository.countByUserId(saved.getId()));
    }

    /** Removes a user's password: from then on it can only log in with a client certificate. */
    @Transactional
    public BrokerUserResponse clearPassword(String username, String adminUsername) {
        MqttBrokerUser user = findUser(username);
        user.setPasswordHash(null);
        user.setUpdatedBy(adminUsername);
        MqttBrokerUser saved = userRepository.saveAndFlush(user);
        log.info("Broker user '{}' password removed by {}", username, adminUsername);
        return BrokerUserResponse.from(saved, certificateRepository.countByUserId(saved.getId()));
    }

    /** Deletes a user and its client certificates. The broker disconnects its clients. */
    @Transactional
    public void deleteUser(String username, String adminUsername) {
        MqttBrokerUser user = findUser(username);
        certificateRepository.deleteAllByUserId(user.getId());
        userRepository.delete(user);
        log.info("Broker user '{}' deleted by {}", username, adminUsername);
    }

    private Set<MqttBrokerRole> resolveRoles(List<String> names) {
        if (names == null || names.isEmpty()) {
            return Set.of();
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String n : names) {
            if (n == null || n.isBlank()) {
                throw new IllegalArgumentException("roles can't contain empty names");
            }
            wanted.add(n);
        }
        if (wanted.size() > MAX_ROLES_PER_USER) {
            throw new IllegalArgumentException("a user can have at most " + MAX_ROLES_PER_USER + " roles");
        }
        List<MqttBrokerRole> found = roleRepository.findAllByNameIn(wanted);
        if (found.size() != wanted.size()) {
            Set<String> missing = new TreeSet<>(wanted);
            found.forEach(r -> missing.remove(r.getName()));
            throw new IllegalArgumentException("unknown broker role(s): " + String.join(", ", missing));
        }
        return new LinkedHashSet<>(found);
    }

    private String hashPassword(String password) {
        if (password.length() < properties.getMinPasswordLength()) {
            throw new IllegalArgumentException("password must be at least " + properties.getMinPasswordLength()
                    + " characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new IllegalArgumentException("password must be at most " + MAX_PASSWORD_BYTES + " bytes in UTF-8");
        }
        return passwordEncoder.encode(password);
    }

    private MqttBrokerUser findUser(String username) {
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new BrokerNotFoundException("broker user '" + username + "' not found"));
    }

    // ------------------------------------------------------ client certificates

    @Transactional(readOnly = true)
    public List<BrokerCertificateResponse> listCertificates(String username) {
        MqttBrokerUser user = findUser(username);
        return certificateRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(user.getId()).stream()
                .map(BrokerCertificateResponse::from).toList();
    }

    /**
     * Pins a client certificate to a user: a client presenting it logs in as
     * the user.
     *
     * @throws BrokerConflictException when the certificate is already pinned
     */
    @Transactional
    public BrokerCertificateResponse addCertificate(String username, BrokerCertificateRequest request,
            String adminUsername) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        MqttBrokerUser user = findUser(username);
        ParsedCertificate parsed = BrokerCertificates.parseClientCertificate(request.getCertificatePem(), clock);
        String description = description(request.getDescription());
        certificateRepository.findByFingerprintSha256(parsed.fingerprintSha256()).ifPresent(existing -> {
            String owner = userRepository.findById(existing.getUserId()).map(MqttBrokerUser::getUsername)
                    .orElse("another user");
            throw new BrokerConflictException("certificate " + parsed.fingerprintSha256()
                    + " is already pinned to '" + owner + "'");
        });
        if (certificateRepository.countByUserId(user.getId()) >= MAX_CERTIFICATES_PER_USER) {
            throw new IllegalArgumentException("a user can have at most " + MAX_CERTIFICATES_PER_USER
                    + " certificates");
        }
        MqttBrokerClientCertificate cert = new MqttBrokerClientCertificate();
        cert.setUserId(user.getId());
        cert.setFingerprintSha256(parsed.fingerprintSha256());
        cert.setCertificatePem(parsed.pem());
        cert.setSubject(parsed.subject());
        cert.setIssuer(parsed.issuer());
        cert.setSerialNumber(parsed.serialNumber());
        cert.setNotBefore(parsed.notBefore());
        cert.setNotAfter(parsed.notAfter());
        cert.setDescription(description);
        cert.setCreatedBy(adminUsername);
        MqttBrokerClientCertificate saved = certificateRepository.saveAndFlush(cert);
        log.info("Certificate {} ({}) pinned to broker user '{}' by {}", saved.getFingerprintSha256(),
                saved.getSubject(), username, adminUsername);
        return BrokerCertificateResponse.from(saved);
    }

    /** Unpins a client certificate. The broker disconnects clients that logged in with it. */
    @Transactional
    public void deleteCertificate(String username, String fingerprint, String adminUsername) {
        MqttBrokerUser user = findUser(username);
        String normalized = BrokerCertificates.normalizeFingerprint(fingerprint);
        MqttBrokerClientCertificate cert = certificateRepository.findByFingerprintSha256(normalized)
                .filter(c -> c.getUserId().equals(user.getId()))
                .orElseThrow(() -> new BrokerNotFoundException("certificate " + normalized
                        + " is not pinned to broker user '" + username + "'"));
        certificateRepository.delete(cert);
        log.info("Certificate {} unpinned from broker user '{}' by {}", normalized, username, adminUsername);
    }

    // -------------------------------------------------------------- trusted CAs

    @Transactional(readOnly = true)
    public List<BrokerTrustedCaResponse> listTrustedCas() {
        return trustedCaRepository.findAllByOrderByNameAsc().stream().map(BrokerTrustedCaResponse::from).toList();
    }

    /**
     * Creates or replaces a trusted client CA, by name.
     *
     * @throws BrokerConflictException when the same certificate is trusted
     *                                 under another name
     */
    @Transactional
    public BrokerTrustedCaResponse upsertTrustedCa(BrokerTrustedCaRequest request, String adminUsername) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String name = request.getName();
        if (name == null || !CA_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("name must be 1-64 letters, digits, '_', '.' or '-'");
        }
        ParsedCertificate parsed = BrokerCertificates.parseCaCertificate(request.getCertificatePem(), clock);
        String description = description(request.getDescription());
        trustedCaRepository.findByFingerprintSha256(parsed.fingerprintSha256())
                .filter(other -> !other.getName().equals(name))
                .ifPresent(other -> {
                    throw new BrokerConflictException("this CA certificate is already trusted as '" + other.getName()
                            + "'");
                });
        MqttBrokerTrustedCa ca = trustedCaRepository.findByName(name).orElse(null);
        if (ca == null) {
            ca = new MqttBrokerTrustedCa();
            ca.setName(name);
            ca.setCreatedBy(adminUsername);
        }
        ca.setFingerprintSha256(parsed.fingerprintSha256());
        ca.setCertificatePem(parsed.pem());
        ca.setSubject(parsed.subject());
        ca.setNotAfter(parsed.notAfter());
        ca.setEnabled(request.getEnabled() == null || request.getEnabled());
        ca.setDescription(description);
        ca.setUpdatedBy(adminUsername);
        MqttBrokerTrustedCa saved = trustedCaRepository.saveAndFlush(ca);
        log.info("Broker trusted CA '{}' ({}) saved by {}", name, saved.getSubject(), adminUsername);
        return BrokerTrustedCaResponse.from(saved);
    }

    @Transactional
    public void deleteTrustedCa(String name, String adminUsername) {
        MqttBrokerTrustedCa ca = trustedCaRepository.findByName(name)
                .orElseThrow(() -> new BrokerNotFoundException("broker trusted CA '" + name + "' not found"));
        trustedCaRepository.delete(ca);
        log.info("Broker trusted CA '{}' deleted by {}", name, adminUsername);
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
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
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
