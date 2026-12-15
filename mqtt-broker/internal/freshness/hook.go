package freshness

import (
	"time"

	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"
)

// Hook checks incoming J2735 messages before Mochi retains or routes them.
type Hook struct {
	mqtt.HookBase
	limits Limits
	now    func() time.Time
}

func NewHook(limits Limits) *Hook { return &Hook{limits: limits, now: time.Now} }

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
	h.Log.Debug("J2735 publish refused", "client", cl.ID, "topic", pk.TopicName, "error", err)
	if cl.Properties.ProtocolVersion == 5 && pk.FixedHeader.Qos > 0 {
		if err == ErrStale {
			return pk, packets.ErrImplementationSpecificError
		}
		return pk, packets.ErrPayloadFormatInvalid
	}
	return pk, packets.CodeSuccessIgnore
}
