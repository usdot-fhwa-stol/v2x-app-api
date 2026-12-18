package usdot.v2x.app.api.utils;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Format of the geofence IDs assigned to TIM deployments:
 * {@code <packetID>_<msgCnt>}. Deployments that share a packetID are revisions of
 * the same TIM, and only the most recently deposited one should be active.
 */
public final class TimGeofenceId {

    /**
     * SQL expression for the packetID of a {@code geofence_deployments gd} row.
     * Must stay consistent with {@link #packetId(String)}; only meaningful for
     * rows whose {@code msg_type} is {@link #MSG_TYPE}.
     */
    public static final String PACKET_ID_SQL = "regexp_replace(gd.geofence_id, '_[0-9]+$', '')";

    /** {@code msg_type} code of TIM deployments. */
    public static final String MSG_TYPE = "TIM";

    private static final Pattern FORMAT = Pattern.compile("(.+)_[0-9]+");

    private TimGeofenceId() {
    }

    public static String of(String packetId, long msgCnt) {
        return packetId + "_" + msgCnt;
    }

    /**
     * @return the packetID portion of the ID, or empty if it is not in TIM format
     */
    public static Optional<String> packetId(String geofenceId) {
        if (geofenceId == null) {
            return Optional.empty();
        }
        Matcher matcher = FORMAT.matcher(geofenceId);
        return matcher.matches() ? Optional.of(matcher.group(1)) : Optional.empty();
    }
}
