package usdot.v2x.app.api.models.provider;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

/**
 * Application roles that provider configuration can be scoped to: ACL rules,
 * REST proxy endpoints and credential sets.
 */
public enum ProviderRole {
    USER,
    DEPOSITOR,
    ADMIN;

    /**
     * Order in which credential sets are chosen for a caller: the first role in
     * this list that the caller holds and that has a set wins.
     */
    public static final List<ProviderRole> CREDENTIAL_PRECEDENCE = List.of(ADMIN, DEPOSITOR, USER);

    /**
     * @return the Spring Security authority for this role, e.g. {@code ROLE_ADMIN}
     */
    public String authority() {
        return "ROLE_" + name();
    }

    /**
     * @return the provider roles held by the authenticated caller
     */
    public static Set<ProviderRole> of(Authentication authentication) {
        Set<ProviderRole> roles = EnumSet.noneOf(ProviderRole.class);
        if (authentication == null || authentication.getAuthorities() == null) {
            return roles;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            for (ProviderRole role : values()) {
                if (role.authority().equals(authority.getAuthority())) {
                    roles.add(role);
                }
            }
        }
        return roles;
    }

    /**
     * Parses a role name, case-insensitively.
     *
     * @throws IllegalArgumentException if the name is not a provider role
     */
    public static ProviderRole parse(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("role must not be blank");
        }
        try {
            return valueOf(name.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("unknown role '" + name + "'; expected USER, DEPOSITOR or ADMIN", e);
        }
    }

    /**
     * Parses a stored comma-separated role list. {@code null} or blank means
     * every role and is returned as an empty set.
     */
    public static Set<ProviderRole> parseCsv(String csv) {
        Set<ProviderRole> roles = EnumSet.noneOf(ProviderRole.class);
        if (csv == null || csv.isBlank()) {
            return roles;
        }
        for (String part : csv.split(",")) {
            roles.add(parse(part));
        }
        return roles;
    }

    /**
     * Formats roles for storage in declaration order. An empty or null
     * collection means every role and is stored as {@code null}.
     */
    public static String toCsv(Collection<ProviderRole> roles) {
        if (roles == null || roles.isEmpty()) {
            return null;
        }
        return EnumSet.copyOf(roles).stream().map(Enum::name).collect(Collectors.joining(","));
    }

    /**
     * @return the roles as names, or an empty list for every role
     */
    public static List<String> names(Collection<ProviderRole> roles) {
        List<String> names = new ArrayList<>();
        if (roles != null && !roles.isEmpty()) {
            EnumSet.copyOf(roles).forEach(role -> names.add(role.name()));
        }
        return names;
    }

    /**
     * @param allowed roles a record is scoped to; empty means every role
     * @param caller  roles the caller holds
     * @return true when the caller may use the record
     */
    public static boolean permits(Set<ProviderRole> allowed, Set<ProviderRole> caller) {
        if (allowed == null || allowed.isEmpty()) {
            return true;
        }
        for (ProviderRole role : caller) {
            if (allowed.contains(role)) {
                return true;
            }
        }
        return false;
    }
}
