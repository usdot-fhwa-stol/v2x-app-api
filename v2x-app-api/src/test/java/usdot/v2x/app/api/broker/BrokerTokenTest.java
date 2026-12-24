package usdot.v2x.app.api.broker;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.reactive.function.client.WebClient;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import usdot.v2x.app.api.GlobalExceptionHandler;
import usdot.v2x.app.api.keycloak.KeycloakProperties;
import usdot.v2x.app.api.models.dto.broker.BrokerTokenResponse;
import usdot.v2x.app.api.services.ErrorLoggingService;

/** The token endpoint and service against a local stand-in for Keycloak. */
@ExtendWith(OutputCaptureExtension.class)
class BrokerTokenTest {

    private static final String API_TOKEN = "api-token-value";
    private static final Map<String, Object> WITH_ROLE = Map.of("v2x-mb", Map.of("roles", List.of("vehicle")));

    private final ErrorLoggingService errorLog = mock(ErrorLoggingService.class);
    private HttpServer keycloak;
    private KeycloakProperties properties;
    private volatile int status = 200;
    private volatile String contentType = "application/json";
    private volatile String answer;
    private volatile String requestPath;
    private volatile String requestBody;

    @BeforeEach
    void setUp() throws Exception {
        keycloak = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        keycloak.createContext("/", exchange -> {
            requestPath = exchange.getRequestURI().getPath();
            requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(status, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        keycloak.start();
        properties = new KeycloakProperties();
        properties.setRealm("lab");
        properties.setEndpoint("http://127.0.0.1:" + keycloak.getAddress().getPort());
        properties.setBrokerClientSecret("broker-secret");
        signIn(WITH_ROLE);
    }

    @AfterEach
    void tearDown() {
        keycloak.stop(0);
        SecurityContextHolder.clearContext();
    }

    @Test
    void exchangesTheCallersTokenAsTheBrokerClient() throws Exception {
        String brokerToken = brokerToken("jdoe", WITH_ROLE);
        answer = keycloakAnswer(brokerToken);

        call().andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("jdoe"))
                .andExpect(jsonPath("$.token").value(brokerToken))
                .andExpect(jsonPath("$.expiresIn").value(3600))
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"));

        assertEquals("/realms/lab/protocol/openid-connect/token", requestPath);
        assertEquals(Map.of(
                "grant_type", "urn:ietf:params:oauth:grant-type:token-exchange",
                "client_id", "v2x-mb",
                "client_secret", "broker-secret",
                "subject_token", API_TOKEN,
                "subject_token_type", "urn:ietf:params:oauth:token-type:access_token",
                "requested_token_type", "urn:ietf:params:oauth:token-type:access_token"), form(requestBody));
    }

    @Test
    void callersWithoutABrokerRoleAreRefusedWithoutAskingKeycloak() throws Exception {
        for (Object access : Arrays.asList(null, Map.of(), Map.of("account", Map.of("roles", List.of("vehicle"))),
                Map.of("v2x-mb", Map.of("roles", List.of())), "v2x-mb")) {
            signIn(access);
            call().andExpect(status().isForbidden());
        }
        assertNull(requestPath);
    }

    @Test
    void aRoleRemovedAfterSignInIsForbidden() throws Exception {
        answer = keycloakAnswer(brokerToken("jdoe", null));
        call().andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @CsvSource({
            "403, access_denied, Client is not within the token audience, 502",
            "400, invalid_request, Invalid token, 401",
            "400, invalid_token, Token is not active, 401",
            "401, unauthorized_client, Invalid client or Invalid client credentials, 502",
            "400, invalid_request, Standard token exchange is not enabled for the requested client, 502",
            "500, unknown_error, , 502" })
    void keycloakErrorsAreMapped(int keycloakStatus, String error, String description, int expected) throws Exception {
        status = keycloakStatus;
        answer = "{\"error\":\"" + error + "\",\"error_description\":\"" + description + "\"}";
        call().andExpect(status().is(expected));
    }

    @Test
    void unusableAnswersAreBadGateway() throws Exception {
        for (String unusable : List.of("", "not json", "{}", keycloakAnswer("not-a-jwt"),
                keycloakAnswer(brokerToken(null, WITH_ROLE)))) {
            answer = unusable;
            call().andExpect(status().isBadGateway());
        }
        contentType = "text/html";
        answer = "<html></html>";
        call().andExpect(status().isBadGateway());
    }

    @Test
    void anUnreachableKeycloakIsServiceUnavailable() throws Exception {
        keycloak.stop(0);
        call().andExpect(status().isServiceUnavailable());
    }

    @Test
    void aMissingClientSecretIsServiceUnavailable() throws Exception {
        for (String secret : Arrays.asList(null, " ")) {
            properties.setBrokerClientSecret(secret);
            call().andExpect(status().isServiceUnavailable());
        }
        assertNull(requestPath);
    }

    @Test
    void tokensAndSecretsAreNeverLogged(CapturedOutput output) throws Exception {
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        LogLevel before = logging.getLoggerConfiguration("org.springframework.web").getConfiguredLevel();
        logging.setLogLevel("org.springframework.web", LogLevel.DEBUG);
        try {
            assertTokensAndSecretsAreNotLogged(output);
        } finally {
            logging.setLogLevel("org.springframework.web", before);
        }
    }

    private void assertTokensAndSecretsAreNotLogged(CapturedOutput output) throws Exception {
        String brokerToken = brokerToken("jdoe", WITH_ROLE);
        String withoutRole = brokerToken("jdoe", null);
        for (String keycloakAnswer : List.of(keycloakAnswer(brokerToken), keycloakAnswer(withoutRole),
                brokerToken, keycloakAnswer(brokerToken + ".x"))) {
            answer = keycloakAnswer;
            call();
        }
        status = 400;
        answer = "{\"error\":\"invalid_request\",\"error_description\":\"Invalid token\"}";
        call();
        assertTrue(output.getAll().contains("DEBUG"));
        assertTrue(output.getAll().contains("Keycloak refused a broker token exchange"));
        String logged = output.getAll() + mockingDetails(errorLog).printInvocations()
                + new BrokerTokenResponse("jdoe", brokerToken, 3600) + properties;
        for (String secret : List.of(API_TOKEN, "broker-secret", brokerToken.substring(0, 20),
                withoutRole.substring(withoutRole.length() - 20))) {
            assertFalse(logged.contains(secret), secret);
        }
    }

    @Test
    void anonymousCallersAreNotAllowed() throws Exception {
        assertEquals("hasRole('ROLE_ADMIN') || hasRole('ROLE_DEPOSITOR') || hasRole('ROLE_USER')",
                BrokerTokenRestController.class.getMethod("createToken").getAnnotation(PreAuthorize.class).value());
        assertFalse(BrokerTokenService.hasBrokerRole(null));
        assertFalse(BrokerTokenService.hasBrokerRole(new TestingAuthenticationToken("jdoe", "x")));
    }

    /** Error responses must not carry a token either. */
    private ResultActions call() throws Exception {
        BrokerTokenService service = new BrokerTokenService(properties, WebClient.builder());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new BrokerTokenRestController(service))
                .setControllerAdvice(new GlobalExceptionHandler(errorLog)).build();
        MvcResult started = mvc.perform(post("/prd/v3/broker/token")).andReturn();
        return mvc.perform(asyncDispatch(started)).andExpect(content().string(not(containsString(API_TOKEN))));
    }

    private static void signIn(Object resourceAccess) {
        Jwt.Builder jwt = Jwt.withTokenValue(API_TOKEN).header("alg", "RS256").subject("s");
        if (resourceAccess != null) {
            jwt.claim("resource_access", resourceAccess);
        }
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt.build()));
    }

    private static String brokerToken(String username, Map<String, Object> resourceAccess) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .claim("preferred_username", username).claim("resource_access", resourceAccess).build());
        jwt.sign(new MACSigner(new byte[32]));
        return jwt.serialize();
    }

    private static String keycloakAnswer(String token) {
        return "{\"access_token\":\"" + token + "\",\"expires_in\":3600,\"token_type\":\"Bearer\"}";
    }

    private static Map<String, String> form(String body) {
        return Stream.of(body.split("&")).map(pair -> pair.split("=", 2)).collect(Collectors.toMap(
                pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
    }
}
