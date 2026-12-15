package freshness

import (
	"time"

	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"
)

// Hook checks incoming J2735 messages before Mochi retains or routes them.
type Hook struct {
	mqtt.HookBase
	server *mqtt.Server
	limits Limits
	now    func() time.Time
}

func NewHook(server *mqtt.Server, limits Limits) *Hook {
	return &Hook{server: server, limits: limits, now: time.Now}
}

const HookID = "j2735-freshness"

func (h *Hook) ID() string { return HookID }

func (h *Hook) Provides(b byte) bool { return b == mqtt.OnPublish }

func (h *Hook) OnPublish(cl *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	if pk.FixedHeader.Retain && len(pk.Payload) == 0 {
		return pk, nil // Clearing a retained topic never requires a MessageFrame.
	}
	err := h.limits.Check(pk.TopicName, pk.Payload, h.now())
	if err == nil {
		return pk, nil
	}
	if cl.Net.Inline {
		return pk, packets.ErrRejectPacket
	}
	h.Log.Warn("Disconnecting publisher after J2735 rejection", "client", cl.ID, "topic", pk.TopicName, "error", err)
	if cl.Properties.ProtocolVersion == 5 {
		code := packets.ErrPayloadFormatInvalid
		code.Reason = "Invalid J2735 ASN.1 payload"
		if err == ErrStale {
			code = packets.ErrImplementationSpecificError
			code.Reason = "J2735 message age exceeded limit"
		}
		_ = h.server.DisconnectClient(cl, code)
	} else {
		cl.Stop(err)
	}
	// Returning the disconnect code would make Mochi send a PUBACK or PUBREC.
	return pk, packets.ErrRejectPacket
}
