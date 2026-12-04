package usdot.v2x.app.api.models.provider;

/**
 * Where the mobile app gets a provider's MQTT broker address. In both cases
 * the app gets it from this API over REST; the difference is whether the
 * address is fixed or issued per device.
 */
public enum ConnectionSource {
    /**
     * One fixed broker for every device: host, protocol, port and TLS are
     * stored on the provider and returned in {@code GET /prd/v3/providers}
     * (NMI and AV).
     */
    STATIC,
    /**
     * The broker URL is issued per device by ETX (Thingspace), so it can't be
     * stored here. The app asks for it with the ETX connection endpoint,
     * which passes the device's location and network to Thingspace and
     * returns the MQTT URL ({@code POST /prd/v3/providers/etx/connection},
     * or {@code POST /prd/v2/connection} for older app builds).
     */
    ETX_CONNECTION
}
