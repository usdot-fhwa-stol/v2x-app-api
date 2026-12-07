package usdot.v2x.app.api.provider.credentials;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import usdot.v2x.app.api.crypto.AesGcmEncryptor;
import usdot.v2x.app.api.models.dto.provider.CredentialAdminResponse;
import usdot.v2x.app.api.models.dto.provider.CredentialRequest;
import usdot.v2x.app.api.models.dto.provider.MobileCredentialsResponse;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderCredential;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.admin.ProviderAdminService;
import usdot.v2x.app.api.repositories.provider.MqttProviderCredentialRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;

/**
 * Stores, masks, reveals and selects per-role provider credential sets.
 * <p>
 * Secrets are encrypted here, not with a JPA converter, so that masked
 * listings never decrypt and still work when a value was written with an older
 * key. A caller gets the set for the highest role they hold, falling back down
 * the chain {@code ADMIN -> DEPOSITOR -> USER}; MQTT and REST credentials are
 * selected independently.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderCredentialService {

    private static final Pattern HEADER_NAME = Pattern.compile("^[A-Za-z0-9-]{1,255}$");

    private final MqttProviderCredentialRepository credentialRepository;
    private final MqttProviderRepository providerRepository;
    private final ProviderAdminService adminService;
    private final AesGcmEncryptor encryptor;
    private final ProviderCredentialAudit audit;

    // -------------------------------------------------------------------- admin

    /**
     * @return every credential set for the provider, secrets masked
     */
    public List<CredentialAdminResponse> list(String key) {
        MqttProvider provider = adminService.getProvider(key);
        return credentialRepository.findAllByProviderIdOrderByCredentialRoleAsc(provider.getId()).stream()
                .map(credential -> toAdminResponse(credential, false))
                .toList();
    }

    /**
     * @param reveal when true, secrets are decrypted and an audit entry is
     *               written
     */
    public CredentialAdminResponse get(String key, String roleName, boolean reveal, String admin) {
        MqttProvider provider = adminService.getProvider(key);
        ProviderRole role = ProviderRole.parse(roleName);
        MqttProviderCredential credential = find(provider, role);
        CredentialAdminResponse response = toAdminResponse(credential, reveal);
        if (reveal) {
            audit.revealed(admin, key, role);
        }
        return response;
    }

    /**
     * Sets or rotates one role's credential set, replacing every field.
     */
    @Transactional
    public CredentialAdminResponse set(String key, String roleName, CredentialRequest request, String admin) {
        MqttProvider provider = adminService.getProvider(key);
        ProviderRole role = ProviderRole.parse(roleName);
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String mqttUsername = optional("mqttUsername", request.getMqttUsername(), 255);
        String mqttPassword = request.getMqttPassword() == null || request.getMqttPassword().isEmpty()
                ? null : request.getMqttPassword();
        String restUsername = optional("restUsername", request.getRestUsername(), 255);
        String restClientId = optional("restClientId", request.getRestClientId(), 255);
        String restSecret = request.getRestSecret() == null || request.getRestSecret().isEmpty()
                ? null : request.getRestSecret();
        String apiKeyHeader = optional("restApiKeyHeader", request.getRestApiKeyHeader(), 255);
        String tokenUrl = ProviderAdminService.normalizeHttpUrl("restTokenUrl", request.getRestTokenUrl());
        String scope = optional("restScope", request.getRestScope(), 1024);

        if (mqttPassword != null && mqttUsername == null) {
            throw new IllegalArgumentException("mqttPassword needs an mqttUsername");
        }
        if (apiKeyHeader != null && !HEADER_NAME.matcher(apiKeyHeader).matches()) {
            throw new IllegalArgumentException("restApiKeyHeader must be a header name (letters, digits and '-')");
        }
        if (mqttUsername == null && restUsername == null && restClientId == null && restSecret == null) {
            throw new IllegalArgumentException("a credential set needs MQTT credentials, REST credentials, or both");
        }

        MqttProviderCredential credential = credentialRepository
                .findByProviderIdAndCredentialRole(provider.getId(), role)
                .orElseGet(() -> {
                    MqttProviderCredential created = new MqttProviderCredential();
                    created.setProviderId(provider.getId());
                    created.setCredentialRole(role);
                    created.setCreatedBy(admin);
                    return created;
                });
        credential.setMqttUsername(mqttUsername);
        credential.setMqttPasswordEnc(encryptor.encrypt(mqttPassword));
        credential.setRestUsername(restUsername);
        credential.setRestClientId(restClientId);
        credential.setRestSecretEnc(encryptor.encrypt(restSecret));
        credential.setRestApiKeyHeader(apiKeyHeader);
        credential.setRestTokenUrl(tokenUrl);
        credential.setRestScope(scope);
        credential.setKeyVersion(encryptor.getKeyVersion());
        credential.setUpdatedBy(admin);
        MqttProviderCredential saved = credentialRepository.save(credential);
        audit.set(admin, key, role);
        return toAdminResponse(saved, false);
    }

    @Transactional
    public void delete(String key, String roleName, String admin) {
        MqttProvider provider = adminService.getProvider(key);
        ProviderRole role = ProviderRole.parse(roleName);
        credentialRepository.delete(find(provider, role));
        audit.deleted(admin, key, role);
    }

    // ------------------------------------------------------------------- mobile

    /**
     * @return the caller's MQTT credentials for an enabled provider
     * @throws ProviderNotFoundException if the provider is missing or disabled,
     *                                   or no MQTT credentials apply to the
     *                                   caller's roles
     */
    public MobileCredentialsResponse mobileCredentials(String key, Set<ProviderRole> callerRoles) {
        MqttProvider provider = enabledProvider(key);
        MqttProviderCredential credential = select(provider, callerRoles, MqttProviderCredential::hasMqttCredentials)
                .orElseThrow(() -> {
                    log.warn("No MQTT credentials for provider '{}' and roles {}", key, callerRoles);
                    return new ProviderNotFoundException("No MQTT credentials for provider '" + key + "'");
                });
        return new MobileCredentialsResponse(key, credential.getCredentialRole().name(),
                new MobileCredentialsResponse.Mqtt(credential.getMqttUsername(),
                        encryptor.decrypt(credential.getMqttPasswordEnc())),
                credential.getUpdatedAt());
    }

    /**
     * @return true when MQTT credentials apply to the caller; never decrypts
     */
    public boolean hasMqttCredentials(MqttProvider provider, Set<ProviderRole> callerRoles) {
        return select(provider, callerRoles, MqttProviderCredential::hasMqttCredentials).isPresent();
    }

    /**
     * Selects the credential set for the caller: the first set, starting at the
     * highest role the caller holds and working down
     * {@link ProviderRole#CREDENTIAL_PRECEDENCE}, that satisfies {@code usable}.
     */
    public Optional<MqttProviderCredential> select(MqttProvider provider, Set<ProviderRole> callerRoles,
            Predicate<MqttProviderCredential> usable) {
        List<ProviderRole> chain = fallbackChain(callerRoles);
        if (chain.isEmpty()) {
            return Optional.empty();
        }
        Map<ProviderRole, MqttProviderCredential> byRole = new EnumMap<>(ProviderRole.class);
        for (MqttProviderCredential credential : credentialRepository
                .findAllByProviderIdOrderByCredentialRoleAsc(provider.getId())) {
            byRole.put(credential.getCredentialRole(), credential);
        }
        for (ProviderRole role : chain) {
            MqttProviderCredential credential = byRole.get(role);
            if (credential != null && usable.test(credential)) {
                return Optional.of(credential);
            }
        }
        return Optional.empty();
    }

    /**
     * @return the decrypted value of a stored secret
     */
    public String decrypt(String encrypted) {
        return encryptor.decrypt(encrypted);
    }

    /**
     * @return the roles whose credential sets the caller may use, best first:
     *         the highest role they hold and every role below it
     */
    static List<ProviderRole> fallbackChain(Set<ProviderRole> callerRoles) {
        List<ProviderRole> precedence = ProviderRole.CREDENTIAL_PRECEDENCE;
        for (int i = 0; i < precedence.size(); i++) {
            if (callerRoles != null && callerRoles.contains(precedence.get(i))) {
                return precedence.subList(i, precedence.size());
            }
        }
        return List.of();
    }

    // ------------------------------------------------------------------ helpers

    MqttProvider enabledProvider(String key) {
        return providerRepository.findByProviderKeyAndIsActiveTrue(key)
                .filter(provider -> Boolean.TRUE.equals(provider.getEnabled()))
                .orElseThrow(() -> new ProviderNotFoundException("Provider '" + key + "' not found"));
    }

    private MqttProviderCredential find(MqttProvider provider, ProviderRole role) {
        return credentialRepository.findByProviderIdAndCredentialRole(provider.getId(), role)
                .orElseThrow(() -> new ProviderNotFoundException(
                        "No " + role + " credentials for provider '" + provider.getProviderKey() + "'"));
    }

    private CredentialAdminResponse toAdminResponse(MqttProviderCredential credential, boolean reveal) {
        CredentialAdminResponse response = new CredentialAdminResponse();
        response.setRole(credential.getCredentialRole().name());
        response.setMqttUsername(credential.getMqttUsername());
        response.setRestUsername(credential.getRestUsername());
        response.setRestClientId(credential.getRestClientId());
        response.setRestApiKeyHeader(credential.getRestApiKeyHeader());
        response.setRestTokenUrl(credential.getRestTokenUrl());
        response.setRestScope(credential.getRestScope());
        response.setKeyVersion(credential.getKeyVersion());
        response.setStaleKey(credential.getKeyVersion() == null
                || credential.getKeyVersion() != encryptor.getKeyVersion());
        response.setRevealed(reveal);
        response.setUpdatedAt(credential.getUpdatedAt());
        response.setUpdatedBy(credential.getUpdatedBy());
        if (reveal) {
            response.setMqttPassword(encryptor.decrypt(credential.getMqttPasswordEnc()));
            response.setRestSecret(encryptor.decrypt(credential.getRestSecretEnc()));
        } else {
            response.setMqttPassword(credential.getMqttPasswordEnc() == null ? null : CredentialAdminResponse.MASK);
            response.setRestSecret(credential.getRestSecretEnc() == null ? null : CredentialAdminResponse.MASK);
        }
        return response;
    }

    private static String optional(String field, String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.length() > maxLength) {
            throw new IllegalArgumentException(field + " must be at most " + maxLength + " characters");
        }
        return stripped;
    }
}
