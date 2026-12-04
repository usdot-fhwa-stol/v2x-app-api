package usdot.v2x.app.api.models.provider;

/**
 * How a message's encoded bytes (for example UPER) are written to the MQTT
 * payload.
 */
public enum PayloadEncoding {
    /** The encoded bytes as-is. */
    BINARY,
    /** The encoded bytes as a hexadecimal string. */
    HEX
}
