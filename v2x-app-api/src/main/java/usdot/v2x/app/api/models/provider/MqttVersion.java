package usdot.v2x.app.api.models.provider;

/**
 * MQTT protocol version a provider's broker is used with by the server-side
 * publisher (jpo-mec-deposit). Only {@link #V5} supports retained messages
 * with a message expiry.
 */
public enum MqttVersion {
    /** MQTT 3.1.1, the default. ETX ({@code ETX_CONNECTION}) is always 3.1.1. */
    V3_1_1,
    /** MQTT 5. Required for retained message topics and message expiry. */
    V5
}
