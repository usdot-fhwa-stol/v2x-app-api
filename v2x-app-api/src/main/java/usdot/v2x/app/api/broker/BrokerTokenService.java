package usdot.v2x.app.api.broker;

import java.io.IOException;
import java.text.ParseException;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.keycloak.KeycloakProperties;
import usdot.v2x.app.api.models.dto.broker.BrokerTokenResponse;

/**
 * Exchanges a caller's API token for a V2X-MB token, using Keycloak's Standard
 * Token Exchange (RFC 8693) as the {@code v2x-mb} client. The requesting client
 * decides the new token's {@code azp}, lifetime and claims. Neither token is
 * ever logged or put in an error.
 */
@Slf4j
@Service
public class BrokerTokenService {

    /** Keycloak client whose tokens the broker accepts and whose client roles are the broker's roles. */
    public static final String CLIENT_ID = "v2x-mb";

    public static final String TOKEN_PATH = "/prd/v3/broker/token";

    private static final String ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String realm;
    private final String clientSecret;
    private final WebClient webClient;

    public BrokerTokenService(KeycloakProperties properties, WebClient.Builder webClientBuilder) {
        this.realm = properties.getRealm();
        this.clientSecret = properties.getBrokerClientSecret();
        this.webClient = webClientBuilder.clone().baseUrl(properties.getEndpoint()).build();
    }

    /**
     * @return whether the caller's API token carries a {@code v2x-mb} client role
     */
    public static boolean hasBrokerRole(Authentication authentication) {
        return authentication instanceof JwtAuthenticationToken jwt
                && hasBrokerRole(jwt.getToken().getClaims().get("resource_access"));
    }

    private static boolean hasBrokerRole(Object resourceAccess) {
        return resourceAccess instanceof Map<?, ?> clients && clients.get(CLIENT_ID) instanceof Map<?, ?> client
                && client.get("roles") instanceof Collection<?> roles && !roles.isEmpty();
    }

    /**
     * Fails with a {@link ResponseStatusException}: 403 when the caller has no
     * broker role, 401 when Keycloak no longer accepts the caller's token, 502
     * when Keycloak refuses the request for another reason or answers with
     * something unusable, and 503 when Keycloak can't be reached or the client
     * secret isn't configured.
     */
    public Mono<BrokerTokenResponse> exchange(Authentication authentication) {
        if (!hasBrokerRole(authentication)) {
            return Mono.error(noBrokerRole());
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Broker tokens are not configured (KEYCLOAK_BROKER_CLIENT_SECRET)"));
        }
        String apiToken = ((JwtAuthenticationToken) authentication).getToken().getTokenValue();
        return webClient.post()
                .uri("/realms/{realm}/protocol/openid-connect/token", realm)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromFormData("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                        .with("client_id", CLIENT_ID)
                        .with("client_secret", clientSecret)
                        .with("subject_token", apiToken)
                        .with("subject_token_type", ACCESS_TOKEN_TYPE)
                        .with("requested_token_type", ACCESS_TOKEN_TYPE))
                // As bytes, because Spring's JSON decoder logs what it reads at DEBUG level.
                .exchangeToMono(response -> response.bodyToMono(byte[].class)
                        .defaultIfEmpty(new byte[0])
                        .map(body -> response.statusCode().is2xxSuccessful() ? toResponse(parse(body))
                                : fail(response.statusCode(), parse(body))))
                .timeout(TIMEOUT)
                .onErrorMap(error -> !(error instanceof ResponseStatusException), BrokerTokenService::toStatus);
    }

    private static JsonNode parse(byte[] body) {
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            // The exception can quote the token, so it isn't logged or passed on.
            log.warn("Keycloak answered a broker token exchange with something other than JSON");
            throw unusableResponse();
        }
    }

    private static BrokerTokenResponse toResponse(JsonNode body) {
        String token = body.path("access_token").asText();
        long expiresIn = body.path("expires_in").asLong();
        try {
            JWTClaimsSet claims = SignedJWT.parse(token).getJWTClaimsSet();
            if (!hasBrokerRole(claims.getClaim("resource_access"))) {
                // The role was removed after the caller signed in.
                throw noBrokerRole();
            }
            String username = claims.getStringClaim("preferred_username");
            if (username != null && expiresIn > 0) {
                return new BrokerTokenResponse(username, token, expiresIn);
            }
        } catch (ParseException e) {
            // The exception can quote the token, so it isn't logged or passed on.
        }
        log.warn("Keycloak answered a broker token exchange without a usable token");
        throw unusableResponse();
    }

    private static BrokerTokenResponse fail(HttpStatusCode status, JsonNode body) {
        String error = body.path("error").asText();
        String description = body.path("error_description").asText();
        log.warn("Keycloak refused a broker token exchange: {} {} ({})", status, error, description);
        // Keycloak reports an expired session, disabled user or revoked token this way.
        if ("invalid_token".equals(error) || "Invalid token".equals(description)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Keycloak no longer accepts the API token; sign in again");
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Keycloak refused to issue a broker token");
    }

    private static ResponseStatusException toStatus(Throwable error) {
        // Only the type, so that nothing from the exchange can be quoted.
        log.warn("Broker token exchange failed: {}", error.getClass().getSimpleName());
        if (error instanceof WebClientRequestException || error instanceof TimeoutException) {
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Keycloak can't be reached");
        }
        return unusableResponse();
    }

    private static ResponseStatusException unusableResponse() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Keycloak sent an unusable response");
    }

    private static ResponseStatusException noBrokerRole() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN,
                "The API token has no v2x-mb role; if one was assigned recently, sign in again");
    }
}
