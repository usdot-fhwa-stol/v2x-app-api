package usdot.v2x.app.api.provider.proxy;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.server.ResponseStatusException;

import io.netty.handler.timeout.ReadTimeoutException;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.MqttProviderCredential;
import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialService;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;

/**
 * Forwards app requests to a provider's REST API through an admin-configured
 * allowlist, adding the upstream credentials for the caller's role.
 * <ul>
 * <li>The upstream URL is built only from the provider's base URL and the
 * endpoint's configured path, plus the remaining request path and query, and
 * path traversal is rejected.</li>
 * <li>Only allowlisted request and response headers pass through; the
 * caller's token and cookies are never forwarded.</li>
 * <li>An upstream 401 or 403 means our credentials were rejected, so the app
 * gets a 502. Timeouts return 504 and connection failures 502. Other upstream
 * statuses pass through.</li>
 * </ul>
 */
@Slf4j
@Service
public class RestProxyService {

    static final List<String> REQUEST_HEADERS = List.of(HttpHeaders.ACCEPT, HttpHeaders.ACCEPT_LANGUAGE,
            HttpHeaders.CONTENT_TYPE, HttpHeaders.IF_NONE_MATCH, HttpHeaders.IF_MODIFIED_SINCE);
    static final List<String> RESPONSE_HEADERS = List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.CONTENT_LANGUAGE,
            HttpHeaders.CONTENT_DISPOSITION, HttpHeaders.CACHE_CONTROL, HttpHeaders.ETAG, HttpHeaders.LAST_MODIFIED,
            HttpHeaders.EXPIRES);

    private final MqttProviderRepository providerRepository;
    private final MqttProviderRestEndpointRepository restEndpointRepository;
    private final ProviderCredentialService credentialService;
    private final UpstreamAuthenticator authenticator;
    private final RestProxyProperties properties;
    private final WebClient webClient;

    public RestProxyService(MqttProviderRepository providerRepository,
            MqttProviderRestEndpointRepository restEndpointRepository, ProviderCredentialService credentialService,
            UpstreamAuthenticator authenticator, RestProxyProperties properties, WebClient.Builder webClientBuilder) {
        this.providerRepository = providerRepository;
        this.restEndpointRepository = restEndpointRepository;
        this.credentialService = credentialService;
        this.authenticator = authenticator;
        this.properties = properties;
        this.webClient = webClientBuilder.clone()
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(properties.getMaxResponseBytes()))
                .build();
    }

    /**
     * Forwards one request.
     *
     * @param remainder the raw (still percent-encoded) path after
     *                  {@code /rest/{endpoint}}, or empty
     * @param rawQuery  the raw query string, or {@code null}
     */
    public Mono<ResponseEntity<byte[]>> forward(String key, String endpointName, HttpMethod method, String remainder,
            String rawQuery, HttpHeaders incoming, byte[] body, Set<ProviderRole> callerRoles) {
        MqttProvider provider = providerRepository.findByProviderKeyAndIsActiveTrue(key)
                .filter(found -> Boolean.TRUE.equals(found.getEnabled()) && found.getRestBaseUrl() != null)
                .orElseThrow(() -> new ProviderNotFoundException("Provider '" + key + "' has no REST API"));
        MqttProviderRestEndpoint endpoint = restEndpointRepository
                .findByProviderIdAndName(provider.getId(), endpointName)
                .orElseThrow(() -> new ProviderNotFoundException(
                        "REST endpoint '" + endpointName + "' not found for provider '" + key + "'"));
        if (!ProviderRole.permits(ProviderRole.parseCsv(endpoint.getRoles()), callerRoles)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "REST endpoint '" + endpointName + "' is not available to your role");
        }
        List<String> allowed = Arrays.asList(endpoint.getAllowedMethods().split(","));
        if (!allowed.contains(method.name())) {
            throw new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED,
                    method.name() + " is not allowed for REST endpoint '" + endpointName + "'; allowed: " + allowed);
        }
        URI target = URI.create(provider.getRestBaseUrl() + endpoint.getPath() + validateRemainder(remainder)
                + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery));
        MqttProviderCredential credential = credentialService
                .select(provider, callerRoles, MqttProviderCredential::hasRestCredentials)
                .orElse(null);

        return Mono.defer(() -> authenticator.authenticate(provider, credential))
                .flatMap(auth -> webClient.method(method)
                        .uri(target)
                        .headers(headers -> {
                            copy(incoming, headers, REQUEST_HEADERS);
                            auth.accept(headers);
                        })
                        .body(body == null || body.length == 0
                                ? org.springframework.web.reactive.function.BodyInserters.empty()
                                : org.springframework.web.reactive.function.BodyInserters.fromValue(body))
                        .exchangeToMono(response -> response.bodyToMono(byte[].class)
                                .defaultIfEmpty(new byte[0])
                                .map(bytes -> {
                                    int status = response.statusCode().value();
                                    log.info("REST proxy {} {}/{} -> {}", method, key, endpointName, status);
                                    if (status == 401 || status == 403) {
                                        authenticator.invalidate(provider, credential);
                                        log.warn("Upstream rejected the proxy's credentials for provider '{}' ({})",
                                                key, status);
                                        throw UpstreamAuthenticator.badGateway(
                                                "The provider rejected the server's credentials");
                                    }
                                    HttpHeaders headers = new HttpHeaders();
                                    copy(response.headers().asHttpHeaders(), headers, RESPONSE_HEADERS);
                                    return ResponseEntity.status(status).headers(headers).body(bytes);
                                })))
                .timeout(properties.getTimeout())
                .onErrorMap(RestProxyService::isTimeout, error -> {
                    log.warn("REST proxy {} {}/{} timed out", method, key, endpointName);
                    return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "The provider did not respond in time");
                })
                .onErrorMap(WebClientRequestException.class, error -> {
                    log.warn("REST proxy {} {}/{} failed: {}", method, key, endpointName,
                            error.getMostSpecificCause().getClass().getSimpleName());
                    return UpstreamAuthenticator.badGateway("The provider could not be reached");
                });
    }

    /**
     * Rejects path traversal and ambiguous paths in the part of the request
     * path that is appended to the endpoint's upstream path.
     *
     * @return the remainder unchanged (still percent-encoded)
     */
    static String validateRemainder(String remainder) {
        if (remainder == null || remainder.isEmpty()) {
            return "";
        }
        if (!remainder.startsWith("/") || remainder.contains("\\") || remainder.contains("//")) {
            throw invalidPath();
        }
        String[] segments = remainder.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.isEmpty() && i < segments.length - 1) {
                throw invalidPath();
            }
            String decoded;
            try {
                decoded = URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw invalidPath();
            }
            if (decoded.equals(".") || decoded.equals("..") || decoded.contains("/") || decoded.contains("\\")
                    || decoded.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
                throw invalidPath();
            }
        }
        return remainder;
    }

    private static ResponseStatusException invalidPath() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid REST proxy path");
    }

    private static boolean isTimeout(Throwable error) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof TimeoutException || cause instanceof ReadTimeoutException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static void copy(HttpHeaders from, HttpHeaders to, List<String> names) {
        if (from == null) {
            return;
        }
        for (String name : names) {
            List<String> values = from.get(name);
            if (values != null && !values.isEmpty()) {
                to.put(name, values);
            }
        }
    }
}
