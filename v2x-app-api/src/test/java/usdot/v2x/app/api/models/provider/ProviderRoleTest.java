package usdot.v2x.app.api.models.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;

class ProviderRoleTest {

    @Test
    void credentialPrecedenceIsAdminThenDepositorThenUser() {
        assertEquals(List.of(ProviderRole.ADMIN, ProviderRole.DEPOSITOR, ProviderRole.USER),
                ProviderRole.CREDENTIAL_PRECEDENCE);
    }

    @Test
    void readsRolesFromAuthorities() {
        var auth = new TestingAuthenticationToken("u", "p", "ROLE_DEPOSITOR", "ROLE_USER", "ROLE_OTHER", "USER");
        assertEquals(EnumSet.of(ProviderRole.USER, ProviderRole.DEPOSITOR), ProviderRole.of(auth));
        assertTrue(ProviderRole.of(null).isEmpty());
    }

    @Test
    void csvRoundTripUsesDeclarationOrderAndNullForEveryRole() {
        assertEquals("USER,ADMIN", ProviderRole.toCsv(List.of(ProviderRole.ADMIN, ProviderRole.USER)));
        assertNull(ProviderRole.toCsv(Set.of()));
        assertEquals(EnumSet.of(ProviderRole.USER, ProviderRole.ADMIN), ProviderRole.parseCsv("USER,ADMIN"));
        assertTrue(ProviderRole.parseCsv(null).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> ProviderRole.parse("OWNER"));
        assertEquals(ProviderRole.DEPOSITOR, ProviderRole.parse(" depositor "));
    }

    @Test
    void emptyScopePermitsEveryoneAndOtherwiseNeedsAMatchingRole() {
        assertTrue(ProviderRole.permits(Set.of(), Set.of()));
        assertTrue(ProviderRole.permits(EnumSet.of(ProviderRole.DEPOSITOR), EnumSet.of(ProviderRole.DEPOSITOR)));
        assertFalse(ProviderRole.permits(EnumSet.of(ProviderRole.DEPOSITOR), EnumSet.of(ProviderRole.USER)));
    }
}
