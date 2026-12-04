package usdot.v2x.app.api.provider.mobile;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

class MobileProviderRestControllerTest {

    private static final String APP_ROLES = "hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')";

    @Test
    void endpointsAreOpenToEveryAppRole() throws NoSuchMethodException {
        assertEquals(APP_ROLES, MobileProviderRestController.class.getMethod("listAvailableProviders")
                .getAnnotation(PreAuthorize.class).value());
        assertEquals(APP_ROLES, MobileProviderRestController.class.getMethod("getAclRules", String.class)
                .getAnnotation(PreAuthorize.class).value());
        assertEquals(APP_ROLES, MobileProviderRestController.class.getMethod("getMessageTopics", String.class)
                .getAnnotation(PreAuthorize.class).value());
    }
}
