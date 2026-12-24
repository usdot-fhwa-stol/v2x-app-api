package usdot.v2x.app.api.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import usdot.v2x.app.api.config.RequestBodyCaptureFilter;
import usdot.v2x.app.api.config.SensitiveRequestPaths;

class ErrorLoggingServiceRedactionTest {

    private static final String SECRET_BODY = "{\"mqttUsername\":\"av-user\",\"mqttPassword\":\"hunter2\"}";

    @AfterEach
    void reset() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void credentialRequestBodiesAreRedactedInTheErrorLog() throws Exception {
        Object[] row = logErrorFor("PUT", "/prd/v3/admin/providers/av/credentials/USER", SECRET_BODY);
        assertEquals(SensitiveRequestPaths.REDACTED, row[6]);
        for (Object value : row) {
            assertFalse(String.valueOf(value).contains("hunter2"));
        }
    }

    @Test
    void otherRequestBodiesAreStillLogged() throws Exception {
        Object[] row = logErrorFor("POST", "/prd/v3/admin/providers", "{\"key\":\"av\"}");
        assertEquals("{\"key\":\"av\"}", row[6]);
    }

    @Test
    void captureFilterNeverCachesCredentialRequestBodies() throws Exception {
        assertSame(MockHttpServletRequest.class,
                filteredRequestType("PUT", "/prd/v3/admin/providers/av/credentials/USER"));
        assertEquals(RequestBodyCaptureFilter.CachedBodyHttpServletRequest.class,
                filteredRequestType("PUT", "/prd/v3/admin/providers/av/topic-variables/x"));
    }

    @Test
    void onlyCredentialAndTokenPathsAreSensitive() {
        assertEquals(true, SensitiveRequestPaths.isSensitive("/prd/v3/admin/providers/av/credentials"));
        assertEquals(true, SensitiveRequestPaths.isSensitive("/prd/v3/admin/providers/av/credentials/USER"));
        assertEquals(true, SensitiveRequestPaths.isSensitive("/prd/v3/broker/token"));
        assertEquals(false, SensitiveRequestPaths.isSensitive("/prd/v3/admin/providers/av"));
        assertEquals(false, SensitiveRequestPaths.isSensitive("/prd/v3/admin/providers/av/credentialsX"));
        assertEquals(false, SensitiveRequestPaths.isSensitive(null));
    }

    @Test
    void otherSpellingsOfASensitivePathAreSensitive() {
        for (String path : List.of("/prd/v3/admin/providers/av/credentials/", "/prd/v3/admin/providers/av/credentials;a=b",
                "/prd/v3/admin;a=b/providers/av/credentials", "/prd/v3/%61dmin/providers/av/%63redentials/USER")) {
            assertEquals(true, SensitiveRequestPaths.isSensitive(path), path);
        }
    }

    private static Object[] logErrorFor(String method, String path, String body) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        ErrorLoggingService service = new ErrorLoggingService();
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        Field field = ErrorLoggingService.class.getDeclaredField("jdbcTemplate");
        field.setAccessible(true);
        field.set(service, jdbcTemplate);

        service.logErrorFromRequest("TEST", "boom", null, ErrorLoggingService.ErrorSeverity.LOW);

        ArgumentCaptor<Object> args = ArgumentCaptor.forClass(Object.class);
        verify(jdbcTemplate).update(anyString(), args.capture(), args.capture(), args.capture(), args.capture(),
                args.capture(), args.capture(), args.capture(), args.capture(), args.capture(), args.capture());
        return args.getAllValues().toArray();
    }

    private static Class<?> filteredRequestType(String method, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));
        AtomicReference<ServletRequest> seen = new AtomicReference<>();
        new RequestBodyCaptureFilter().doFilter(request, new MockHttpServletResponse(),
                (req, res) -> seen.set(req));
        HttpServletRequest passed = (HttpServletRequest) seen.get();
        return passed.getClass();
    }
}
