package usdot.v2x.app.api.models.provider;

/**
 * How the mobile app authenticates to a provider's MQTT broker. A provider
 * with no auth type connects anonymously.
 */
public enum MqttAuthType {
    /** Username and password from {@code /prd/v3/providers/{key}/credentials}. */
    USERNAME_PASSWORD,
    /** Client certificate from the ETX connection endpoint. */
    ETX_CERT
}
