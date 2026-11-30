package usdot.v2x.app.api.provider.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;

class RestProxyControllerTest {

    @Test
    void proxyIsOpenToEveryAppRole() throws NoSuchMethodException {
        PreAuthorize authorization = RestProxyController.class.getMethod("proxy", String.class, String.class,
                jakarta.servlet.http.HttpServletRequest.class, byte[].class).getAnnotation(PreAuthorize.class);
        assertEquals("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')",
                authorization.value());
    }

    @Test
    void remainderIsTheRawPathAfterTheEndpointName() {
        assertEquals("", RestProxyController.remainder(request("/prd/v3/providers/av/rest/tim")));
        assertEquals("/", RestProxyController.remainder(request("/prd/v3/providers/av/rest/tim/")));
        assertEquals("/active/a%20b", RestProxyController.remainder(request("/prd/v3/providers/av/rest/tim/active/a%20b")));
        MockHttpServletRequest withContext = request("/ctx/prd/v3/providers/av/rest/tim/x");
        withContext.setContextPath("/ctx");
        assertEquals("/x", RestProxyController.remainder(withContext));
    }

    private static MockHttpServletRequest request(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRequestURI(uri);
        return request;
    }
}
