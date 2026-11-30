package usdot.v2x.app.api.models.provider;

/**
 * Where the mobile app gets a provider's MQTT connection details.
 */
public enum ConnectionSource {
    /** Host, protocol and port are stored on the provider. */
    STATIC,
    /** The app keeps using {@code POST /prd/v2/connection} (ETX). */
    ETX_CONNECTION
}
