package usdot.v2x.app.api.provider.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import usdot.v2x.app.api.config.crypto.CryptoProperties;
import usdot.v2x.app.api.config.provider.MqttTopicProperties;
import usdot.v2x.app.api.crypto.AesGcmEncryptor;
import usdot.v2x.app.api.crypto.CredentialEncryptionUnavailableException;
import usdot.v2x.app.api.models.dto.provider.CredentialRequest;
import usdot.v2x.app.api.models.dto.provider.ProviderRequest;
import usdot.v2x.app.api.models.dto.provider.RestEndpointRequest;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.models.provider.RestAuthType;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.provider.admin.ProviderAdminService;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialAudit;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialService;
import usdot.v2x.app.api.repositories.provider.J2735MessageIdRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderCredentialRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderMessageTopicRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderTopicVariableRepository;

@DataJpaTest
@ActiveProfiles("test")
class RestProxyServiceTest {

    private static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final Set<ProviderRole> USER = EnumSet.of(ProviderRole.USER);
    private static final Set<ProviderRole> DEPOSITOR = EnumSet.of(ProviderRole.DEPOSITOR);

    @Autowired
    private MqttProviderRepository providerRepository;
    @Autowired
    private MqttProviderAclRuleRepository aclRuleRepository;
    @Autowired
    private MqttProviderTopicVariableRepository topicVariableRepository;
    @Autowired
    private MqttProviderRestEndpointRepository restEndpointRepository;
    @Autowired
    private MqttProviderCredentialRepository credentialRepository;
    @Autowired
    private MqttProviderMessageTopicRepository messageTopicRepository;
    @Autowired
    private J2735MessageIdRepository j2735MessageIdRepository;

    private HttpServer upstream;
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private volatile Function<HttpExchange, Reply> handler;
    private final AtomicInteger tokensIssued = new AtomicInteger();

    private ProviderAdminService admin;
    private ProviderCredentialService credentials;
    private RestProxyProperties properties;
    private UpstreamAuthenticator authenticator;
    private RestProxyService proxy;

    @BeforeEach
    void setUp() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            requests.add(new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders(), new String(body, StandardCharsets.UTF_8)));
            Reply reply = exchange.getRequestURI().getPath().equals("/oauth/token")
                    ? new Reply(200, "{\"access_token\":\"token-" + tokensIssued.incrementAndGet()
                            + "\",\"expires_in\":3600}", Map.of("Content-Type", "application/json"), 0)
                    : handler.apply(exchange);
            if (reply.delayMillis() > 0) {
                try {
                    Thread.sleep(reply.delayMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            reply.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                exchange.getResponseBody().write(out);
            }
            exchange.close();
        });
        upstream.start();
        handler = exchange -> new Reply(200, "[{\"id\":1}]",
                Map.of("Content-Type", "application/json", "Set-Cookie", "session=upstream", "ETag", "\"v1\""), 0);

        admin = new ProviderAdminService(providerRepository, aclRuleRepository, topicVariableRepository,
                restEndpointRepository, messageTopicRepository, j2735MessageIdRepository,
                new TopicVariableService(new MqttTopicProperties(), topicVariableRepository));
        CryptoProperties crypto = new CryptoProperties();
        crypto.setEncryptionKey(KEY);
        credentials = new ProviderCredentialService(credentialRepository, providerRepository, admin,
                new AesGcmEncryptor(crypto), mock(ProviderCredentialAudit.class));
        properties = new RestProxyProperties();
        properties.setTimeout(Duration.ofMillis(800));
        rebuildProxy();

        configureAv(RestAuthType.BASIC);
        admin.upsertRestEndpoint("av", endpoint("tim", "/tims", List.of("GET", "POST"), List.of()), "admin");
        admin.upsertRestEndpoint("av", endpoint("deposit", "/deposits", List.of("POST"), List.of("DEPOSITOR")),
                "admin");
        CredentialRequest userRest = new CredentialRequest();
        userRest.setRestUsername("av-rest-user");
        userRest.setRestSecret("user-rest-secret");
        credentials.set("av", "USER", userRest, "admin");
    }

    @AfterEach
    void tearDown() {
        upstream.stop(0);
    }

    @Test
    void forwardsPathQueryAndAllowlistedHeadersWithBasicAuth() {
        HttpHeaders incoming = new HttpHeaders();
        incoming.setBearerAuth("caller-keycloak-token");
        incoming.add(HttpHeaders.COOKIE, "app=1");
        incoming.add(HttpHeaders.ACCEPT, "application/json");
        incoming.add("X-Forwarded-For", "10.0.0.1");

        ResponseEntity<byte[]> response = proxy
                .forward("av", "tim", HttpMethod.GET, "/active/42", "since=2026-11-01&x=a%20b", incoming, null, USER)
                .block();

        assertEquals(200, response.getStatusCode().value());
        assertEquals("[{\"id\":1}]", new String(response.getBody(), StandardCharsets.UTF_8));
        assertEquals("application/json", response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE));
        assertEquals("\"v1\"", response.getHeaders().getETag());
        assertNull(response.getHeaders().getFirst(HttpHeaders.SET_COOKIE), "upstream cookies must not reach the app");

        Recorded sent = requests.get(0);
        assertEquals("GET", sent.method());
        assertEquals("/api/tims/active/42?since=2026-11-01&x=a%20b", sent.uri());
        assertEquals("Basic " + base64("av-rest-user:user-rest-secret"), sent.headers().getFirst("Authorization"));
        assertNull(sent.headers().getFirst("Cookie"));
        assertNull(sent.headers().getFirst("X-forwarded-for"));
        assertEquals("application/json", sent.headers().getFirst("Accept"));
    }

    @Test
    void forwardsRequestBodies() {
        HttpHeaders incoming = new HttpHeaders();
        incoming.add(HttpHeaders.CONTENT_TYPE, "application/json");
        proxy.forward("av", "tim", HttpMethod.POST, "", null, incoming, "{\"a\":1}".getBytes(StandardCharsets.UTF_8),
                USER).block();

        assertEquals("POST", requests.get(0).method());
        assertEquals("/api/tims", requests.get(0).uri());
        assertEquals("{\"a\":1}", requests.get(0).body());
        assertEquals("application/json", requests.get(0).headers().getFirst("Content-Type"));
    }

    @Test
    void apiKeyAndBearerAuth() {
        configureAv(RestAuthType.API_KEY);
        proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block();
        assertEquals("user-rest-secret", requests.get(0).headers().getFirst("X-api-key"));
        assertNull(requests.get(0).headers().getFirst("Authorization"));

        configureAv(RestAuthType.BEARER);
        proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block();
        assertEquals("Bearer user-rest-secret", requests.get(1).headers().getFirst("Authorization"));
    }

    @Test
    void noAuthTypeSendsNoCredentials() {
        configureAv(null);
        proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block();
        assertNull(requests.get(0).headers().getFirst("Authorization"));
    }

    @Test
    void oauth2TokensAreFetchedOnceCachedAndDroppedWhenRejected() {
        configureAv(RestAuthType.OAUTH2_CLIENT_CREDENTIALS);
        CredentialRequest oauth = new CredentialRequest();
        oauth.setRestClientId("client id");
        oauth.setRestSecret("client:secret");
        oauth.setRestTokenUrl("http://127.0.0.1:" + upstream.getAddress().getPort() + "/oauth/token");
        oauth.setRestScope("tim.read");
        credentials.set("av", "USER", oauth, "admin");

        proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block();
        proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block();

        List<Recorded> tokenCalls = requests.stream().filter(r -> r.uri().equals("/oauth/token")).toList();
        assertEquals(1, tokenCalls.size());
        assertEquals("POST", tokenCalls.get(0).method());
        assertEquals("Basic " + base64("client+id:client%3Asecret"), tokenCalls.get(0).headers().getFirst("Authorization"));
        assertTrue(tokenCalls.get(0).body().contains("grant_type=client_credentials"));
        assertTrue(tokenCalls.get(0).body().contains("scope=tim.read"));
        assertEquals("Bearer token-1", requests.get(1).headers().getFirst("Authorization"));
        assertEquals("Bearer token-1", requests.get(2).headers().getFirst("Authorization"));

        handler = exchange -> new Reply(401, "", Map.of(), 0);
        ResponseStatusException rejected = assertThrows(ResponseStatusException.class,
                () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block());
        assertEquals(502, rejected.getStatusCode().value());
        assertEquals(0, authenticator.cachedTokenCount());

        handler = exchange -> new Reply(200, "ok", Map.of(), 0);
        proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block();
        assertEquals("Bearer token-2", requests.get(requests.size() - 1).headers().getFirst("Authorization"));
    }

    @Test
    void upstreamAuthFailuresAre502AndOtherStatusesPassThrough() {
        for (int status : List.of(401, 403)) {
            handler = exchange -> new Reply(status, "denied", Map.of(), 0);
            ResponseStatusException error = assertThrows(ResponseStatusException.class,
                    () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block());
            assertEquals(502, error.getStatusCode().value());
        }
        for (int status : List.of(404, 409, 500)) {
            handler = exchange -> new Reply(status, "upstream " + status, Map.of(), 0);
            ResponseEntity<byte[]> response = proxy
                    .forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block();
            assertEquals(status, response.getStatusCode().value());
            assertEquals("upstream " + status, new String(response.getBody(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void slowUpstreamIs504AndUnreachableUpstreamIs502() {
        handler = exchange -> new Reply(200, "late", Map.of(), 2000);
        ResponseStatusException timeout = assertThrows(ResponseStatusException.class,
                () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block());
        assertEquals(504, timeout.getStatusCode().value());

        upstream.stop(0);
        ResponseStatusException unreachable = assertThrows(ResponseStatusException.class,
                () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block());
        assertEquals(502, unreachable.getStatusCode().value());
    }

    @Test
    void allowlistMethodAndRoleChecks() {
        assertStatus(404, () -> proxy.forward("av", "unknown", HttpMethod.GET, "", null, new HttpHeaders(), null, USER));
        assertStatus(405, () -> proxy.forward("av", "tim", HttpMethod.DELETE, "", null, new HttpHeaders(), null, USER));
        assertStatus(403, () -> proxy.forward("av", "deposit", HttpMethod.POST, "", null, new HttpHeaders(), null, USER));
        assertStatus(404, () -> proxy.forward("missing", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER));

        admin.setEnabled("av", false, "admin");
        assertStatus(404, () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER));
        assertTrue(requests.isEmpty(), "nothing may reach the upstream");
    }

    @Test
    void providerWithoutRestBaseUrlHasNoProxy() {
        ProviderRequest request = avRequest(RestAuthType.BASIC);
        request.setRestBaseUrl(null);
        admin.upsertProvider(request, "admin");
        assertThrows(ProviderNotFoundException.class,
                () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER));
    }

    @Test
    void missingCredentialsForTheRoleIs502() {
        credentials.delete("av", "USER", "admin");
        assertStatus(502, () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER));
        assertTrue(requests.isEmpty());
    }

    @Test
    void depositorFallsBackToUserRestCredentials() {
        proxy.forward("av", "deposit", HttpMethod.POST, "", null, new HttpHeaders(), null, DEPOSITOR).block();
        assertEquals("Basic " + base64("av-rest-user:user-rest-secret"), requests.get(0).headers().getFirst("Authorization"));
    }

    @Test
    void missingEncryptionKeyIs503() {
        CryptoProperties noKey = new CryptoProperties();
        credentials = new ProviderCredentialService(credentialRepository, providerRepository, admin,
                new AesGcmEncryptor(noKey), mock(ProviderCredentialAudit.class));
        rebuildProxy();
        assertThrows(CredentialEncryptionUnavailableException.class,
                () -> proxy.forward("av", "tim", HttpMethod.GET, "", null, new HttpHeaders(), null, USER).block());
        assertTrue(requests.isEmpty());
    }

    @Test
    void rejectsPathTraversal() {
        for (String remainder : List.of("/..", "/a/../b", "/%2e%2e/x", "/%2E%2E", "/.", "/a%2Fb", "/a%5Cb", "/a\\b",
                "//evil", "/a//b", "/%00", "/%zz", "x")) {
            assertStatus(400, () -> proxy.forward("av", "tim", HttpMethod.GET, remainder, null, new HttpHeaders(),
                    null, USER));
        }
        assertEquals("/a/b%20c/", RestProxyService.validateRemainder("/a/b%20c/"));
        assertEquals("", RestProxyService.validateRemainder(""));
        assertTrue(requests.isEmpty());
    }

    // ------------------------------------------------------------------ helpers

    private void rebuildProxy() {
        authenticator = new UpstreamAuthenticator(credentials, properties, WebClient.builder());
        proxy = new RestProxyService(providerRepository, restEndpointRepository, credentials, authenticator,
                properties, WebClient.builder());
    }

    private void configureAv(RestAuthType authType) {
        admin.upsertProvider(avRequest(authType), "admin");
    }

    private ProviderRequest avRequest(RestAuthType authType) {
        ProviderRequest request = new ProviderRequest();
        request.setKey("av");
        request.setDisplayName("AV");
        request.setType("AV");
        request.setMqttHost("v2x.aitoms.net");
        request.setMqttProtocol("tcp");
        request.setMqttPort(1883);
        request.setPayloadFormat(PayloadFormat.UNSIGNED_UPER);
        request.setRestBaseUrl("http://127.0.0.1:" + upstream.getAddress().getPort() + "/api");
        request.setRestAuthType(authType);
        return request;
    }

    private static RestEndpointRequest endpoint(String name, String path, List<String> methods, List<String> roles) {
        RestEndpointRequest request = new RestEndpointRequest();
        request.setName(name);
        request.setPath(path);
        request.setAllowedMethods(methods);
        request.setRoles(roles);
        return request;
    }

    private static void assertStatus(int status, java.util.function.Supplier<reactor.core.publisher.Mono<?>> call) {
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> call.get().block());
        assertEquals(status, error.getStatusCode().value());
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    /** A request the stub upstream received (a record, so it has no body). */
    private record Recorded(String method, String uri, com.sun.net.httpserver.Headers headers, String body) {
    }

    /** What the stub upstream sends back, after an optional delay (a record, so it has no body). */
    private record Reply(int status, String body, Map<String, String> headers, long delayMillis) {
    }
}
