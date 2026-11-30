package usdot.v2x.app.api.provider.credentials;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import usdot.v2x.app.api.models.provider.ProviderRole;

/**
 * Audit trail for admin access to provider credentials. Records who did what
 * to which provider and role, and when, but never a credential value. Written
 * to the {@code usdot.v2x.app.api.audit.ProviderCredentials} logger so it can
 * be routed separately.
 */
@Component
public class ProviderCredentialAudit {

    private static final Logger AUDIT = LoggerFactory.getLogger("usdot.v2x.app.api.audit.ProviderCredentials");

    public void revealed(String admin, String providerKey, ProviderRole role) {
        AUDIT.info("credential-reveal admin={} provider={} role={} at={}", admin, providerKey, role, Instant.now());
    }

    public void set(String admin, String providerKey, ProviderRole role) {
        AUDIT.info("credential-set admin={} provider={} role={} at={}", admin, providerKey, role, Instant.now());
    }

    public void deleted(String admin, String providerKey, ProviderRole role) {
        AUDIT.info("credential-delete admin={} provider={} role={} at={}", admin, providerKey, role, Instant.now());
    }
}
