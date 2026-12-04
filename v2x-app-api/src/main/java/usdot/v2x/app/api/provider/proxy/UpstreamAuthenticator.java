package usdot.v2x.app.api.provider.proxy;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderCredential;
import usdot.v2x.app.api.models.provider.RestAuthType;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialService;

/**
 * Adds the provider's upstream credentials to a proxied request: HTTP Basic,
 * an API key header, a static bearer token, or an OAuth2 client credentials
 * token, which is cached until shortly before it expires. Credential values
 * and auth headers are never logged.
 */
@Slf4j
@Component
public class UpstreamAuthenticator {

    static final String DEFAULT_API_KEY_HEADER = "X-API-Key";

    private final ProviderCredentialService credentialService;
    private final RestProxyProperties properties;
    private final WebClient webClient;
    private final Clock clock;
    private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();

    @Autowired
    public UpstreamAuthenticator(ProviderCredentialService credentialService, RestProxyProperties properties,
            WebClient.Builder webClientBuilder) {
        this(credentialService, properties, webClientBuilder.build(), Clock.systemUTC());
    }

    UpstreamAuthenticator(ProviderCredentialService credentialService, RestProxyProperties properties,
            WebClient webClient, Clock clock) {
        this.credentialService = credentialService;
        this.properties = properties;
        this.webClient = webClient;
        this.clock = clock;
    }

    /**
     * @param credential the caller's REST credential set, or {@code null} when
     *                   none applies
     * @return a mutator that adds the upstream auth headers
     * @throws ResponseStatusException 502 when the provider needs credentials
     *                                 but none apply to the caller
     */
    public Mono<Consumer<HttpHeaders>> authenticate(MqttProvider provider, MqttProviderCredential credential) {
        RestAuthType type = provider.getRestAuthType();
        if (type == null) {
            return Mono.just(headers -> {
            });
        }
        if (credential == null) {
            log.warn("No REST credentials for provider '{}' and the caller's role", provider.getProviderKey());
            return Mono.error(badGateway("No upstream credentials are configured for this role"));
        }
        return switch (type) {
            case BASIC -> {
                String user = require(credential.getRestUsername(), "restUsername", provider);
                String secret = secret(credential, provider);
                String token = Base64.getEncoder()
                        .encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8));
                yield Mono.just(headers -> headers.set(HttpHeaders.AUTHORIZATION, "Basic " + token));
            }
            case API_KEY -> {
                String header = credential.getRestApiKeyHeader() == null ? DEFAULT_API_KEY_HEADER
                        : credential.getRestApiKeyHeader();
                String secret = secret(credential, provider);
                yield Mono.just(headers -> headers.set(header, secret));
            }
            case BEARER -> {
                String secret = secret(credential, provider);
                yield Mono.just(headers -> headers.setBearerAuth(secret));
            }
            case OAUTH2_CLIENT_CREDENTIALS -> oauth2Token(provider, credential)
                    .map(token -> headers -> headers.setBearerAuth(token));
        };
    }

    /**
     * Forgets a cached OAuth2 token, e.g. after the upstream rejected it.
     */
    public void invalidate(MqttProvider provider, MqttProviderCredential credential) {
        if (credential != null) {
            tokens.remove(cacheKey(provider, credential));
        }
    }

    private Mono<String> oauth2Token(MqttProvider provider, MqttProviderCredential credential) {
        String key = cacheKey(provider, credential);
        CachedToken cached = tokens.get(key);
        if (cached != null && cached.expiresAt().isAfter(clock.instant())) {
            return Mono.just(cached.value());
        }
        String tokenUrl = require(credential.getRestTokenUrl(), "restTokenUrl", provider);
        String clientId = require(credential.getRestClientId(), "restClientId", provider);
        String secret = secret(credential, provider);

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        if (credential.getRestScope() != null) {
            form.add("scope", credential.getRestScope());
        }
        String basic = Base64.getEncoder().encodeToString((urlEncode(clientId) + ":" + urlEncode(secret))
                .getBytes(StandardCharsets.UTF_8));
        return webClient.post()
                .uri(tokenUrl)
                .header(HttpHeaders.AUTHORIZATION, "Basic " + basic)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .bodyToMono(JsonNode.class)
                .timeout(properties.getTimeout())
                .onErrorMap(error -> !(error instanceof ResponseStatusException), error -> {
                    log.warn("OAuth2 token request for provider '{}' failed: {}", provider.getProviderKey(),
                            error.getClass().getSimpleName());
                    return badGateway("Could not obtain an upstream access token");
                })
                .flatMap(body -> {
                    JsonNode accessToken = body.get("access_token");
                    if (accessToken == null || accessToken.asText().isBlank()) {
                        log.warn("OAuth2 token response for provider '{}' has no access_token",
                                provider.getProviderKey());
                        return Mono.error(badGateway("Could not obtain an upstream access token"));
                    }
                    long expiresIn = body.hasNonNull("expires_in") ? body.get("expires_in").asLong() : 300;
                    Instant expiresAt = clock.instant().plusSeconds(expiresIn)
                            .minus(properties.getTokenRefreshMargin());
                    tokens.put(key, new CachedToken(accessToken.asText(), expiresAt));
                    return Mono.just(accessToken.asText());
                });
    }

    private String secret(MqttProviderCredential credential, MqttProvider provider) {
        require(credential.getRestSecretEnc(), "restSecret", provider);
        return credentialService.decrypt(credential.getRestSecretEnc());
    }

    private static String require(String value, String field, MqttProvider provider) {
        if (value == null) {
            log.warn("REST credentials for provider '{}' have no {}", provider.getProviderKey(), field);
            throw badGateway("Upstream credentials are incomplete");
        }
        return value;
    }

    private static String cacheKey(MqttProvider provider, MqttProviderCredential credential) {
        return provider.getId() + ":" + credential.getCredentialRole() + ":" + credential.getUpdatedAt();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static ResponseStatusException badGateway(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, reason);
    }

    private record CachedToken(String value, Instant expiresAt) {
    }

    /** Visible for tests. */
    int cachedTokenCount() {
        return tokens.size();
    }
}
