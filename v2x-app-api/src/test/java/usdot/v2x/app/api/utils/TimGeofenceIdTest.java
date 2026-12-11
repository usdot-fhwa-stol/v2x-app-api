package usdot.v2x.app.api.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;

import org.junit.jupiter.api.Test;

class TimGeofenceIdTest {

    @Test
    void packetIdIsRecoveredFromGeneratedId() {
        String id = TimGeofenceId.of("ABFFF1CEC94C28AF8D", 127);

        assertEquals("ABFFF1CEC94C28AF8D_127", id);
        assertEquals(Optional.of("ABFFF1CEC94C28AF8D"), TimGeofenceId.packetId(id));
    }

    @Test
    void idsWithoutMsgCntHaveNoPacketId() {
        assertEquals(Optional.empty(), TimGeofenceId.packetId("12345"));
        assertEquals(Optional.empty(), TimGeofenceId.packetId("_1"));
        assertEquals(Optional.empty(), TimGeofenceId.packetId(null));
    }
}
