package usdot.v2x.app.api.models.provider;

/**
 * How the mobile app authenticates to a provider's MQTT broker.
 */
public enum MqttAuthType {
    /** No authentication: the broker accepts anonymous clients (NMI). */
    NONE,
    /** Username and password from {@code /prd/v3/providers/{key}/credentials}. */
    USERNAME_PASSWORD,
    /**
     * An X.509 client certificate presented in the TLS handshake. Not tied to
     * a provider: today only ETX uses it, and its devices get their
     * certificate by registering with ETX
     * ({@code POST /prd/v3/providers/etx/registration}, or
     * {@code POST /prd/v2/registration} for older app builds).
     * Serving a certificate for other providers is not supported yet.
     */
    CLIENT_CERT,
    /**
     * A short-lived Keycloak token from {@code POST /prd/v3/broker/token}, sent
     * as the MQTT password (V2X-MB). Only callers with a {@code v2x-mb} client
     * role can get one.
     */
    KEYCLOAK_JWT
}
