package usdot.v2x.app.api;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authorization.AuthorizationDeniedException;

import usdot.v2x.app.api.broker.BrokerUnavailableException;
import usdot.v2x.app.api.services.ErrorLoggingService;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith({ MockitoExtension.class, OutputCaptureExtension.class })
class GlobalExceptionHandlerTest {

    @Mock
    private ErrorLoggingService errorLoggingService;

    private GlobalExceptionHandler globalExceptionHandler;

    @BeforeEach
    void setUp() {
        globalExceptionHandler = new GlobalExceptionHandler(errorLoggingService);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void handleHttpMessageNotReadable_ShouldNotQuoteBodiesOfSensitiveRequests(CapturedOutput output) {
        // Arrange, Act
        String response = handleMalformedJson("/prd/v3/admin/providers/av/credentials/USER");

        // Assert: without a database, the error log row is written to the output
        assertTrue(output.getAll().contains("errorType=HTTP_MESSAGE_NOT_READABLE"));
        assertFalse(output.getAll().contains("Sup3rSecret"));
        assertFalse(response.contains("Sup3rSecret"));
    }

    @Test
    void handleHttpMessageNotReadable_ShouldQuoteBodiesOfOtherRequests() {
        assertTrue(handleMalformedJson("/prd/v3/admin/broker/roles").contains("Sup3rSecret"));
    }

    private static String handleMalformedJson(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        JsonParseException cause = assertThrows(JsonParseException.class,
                () -> new ObjectMapper().readTree("{\"password\":Sup3rSecret}"));
        HttpMessageNotReadableException ex = new HttpMessageNotReadableException(
                "JSON parse error: " + cause.getOriginalMessage(), cause, new MockHttpInputMessage(new byte[0]));
        return String.valueOf(new GlobalExceptionHandler(new ErrorLoggingService())
                .handleHttpMessageNotReadable(ex, request).getBody());
    }

    @Test
    void handleAuthorizationDeniedException_ShouldReturn403Forbidden() {
        // Arrange
        AuthorizationDeniedException ex = mock(AuthorizationDeniedException.class);
        when(ex.getMessage()).thenReturn("Access denied");

        // Act
        ResponseEntity<Object> response = globalExceptionHandler.handleAuthorizationDeniedException(ex);

        // Assert
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(errorLoggingService).logErrorFromRequest(eq("AUTHORIZATION_DENIED"), eq(ex), any());
    }

    @Test
    void handleAccessDeniedException_ShouldReturn403Forbidden() {
        // Arrange
        AccessDeniedException ex = new AccessDeniedException("Access denied");

        // Act
        ResponseEntity<Object> response = globalExceptionHandler.handleAccessDeniedException(ex);

        // Assert
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(errorLoggingService).logErrorFromRequest(eq("ACCESS_DENIED"), eq(ex), any());
    }

    @Test
    void handleAuthenticationCredentialsNotFoundException_ShouldReturn401Unauthorized() {
        // Arrange
        AuthenticationCredentialsNotFoundException ex = new AuthenticationCredentialsNotFoundException(
                "Authentication required");

        // Act
        ResponseEntity<Object> response = globalExceptionHandler.handleAuthenticationCredentialsNotFoundException(ex);

        // Assert
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(errorLoggingService).logErrorFromRequest(eq("AUTHENTICATION_REQUIRED"), eq(ex), any());
    }

    @Test
    void handleBadCredentialsException_ShouldReturn401Unauthorized() {
        // Arrange
        BadCredentialsException ex = new BadCredentialsException("Invalid credentials");

        // Act
        ResponseEntity<Object> response = globalExceptionHandler.handleBadCredentialsException(ex);

        // Assert
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(errorLoggingService).logErrorFromRequest(eq("BAD_CREDENTIALS"), eq(ex), any());
    }

    @Test
    void handleBrokerUnavailableException_ShouldSkipTheErrorLogTable() {
        // Arrange
        BrokerUnavailableException ex = new BrokerUnavailableException(HttpStatus.SERVICE_UNAVAILABLE, "unreachable");

        // Act
        ResponseEntity<Object> response = globalExceptionHandler.handleBrokerUnavailableException(ex);

        // Assert
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("unreachable", response.getBody());
        verifyNoInteractions(errorLoggingService);
    }
}
