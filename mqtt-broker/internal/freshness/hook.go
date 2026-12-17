package freshness

import (
	"errors"
	"sync"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

const maxRecentRejections = 200

// Metrics records low-cardinality J2735 publish rejections.
type Metrics interface {
	J2735Rejected(messageType, reason string)
}

// Rejection records one rejected J2735 publish or Will.
type Rejection struct {
	ClientID        string    `json:"clientId"`
	Username        string    `json:"username,omitempty"`
	RemoteAddress   string    `json:"remoteAddress,omitempty"`
	Listener        string    `json:"listener,omitempty"`
	ProtocolVersion byte      `json:"protocolVersion"`
	Topic           string    `json:"topic"`
	MessageType     string    `json:"messageType"`
	Reason          string    `json:"reason"`
	Error           string    `json:"error"`
	RejectedAt      time.Time `json:"rejectedAt"`
}

// Hook checks incoming J2735 messages before Mochi retains or routes them.
type Hook struct {
	mqtt.HookBase
	server  *mqtt.Server
	limits  Limits
	metrics Metrics
	now     func() time.Time

	mu     sync.Mutex
	recent []Rejection
}

func NewHook(server *mqtt.Server, limits Limits, metrics Metrics) *Hook {
	return &Hook{server: server, limits: limits, metrics: metrics, now: time.Now}
}

const HookID = "j2735-freshness"

func (h *Hook) ID() string { return HookID }

func (h *Hook) Provides(b byte) bool { return b == mqtt.OnPublish }

func (h *Hook) OnPublish(cl *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	if pk.FixedHeader.Retain && len(pk.Payload) == 0 {
		return pk, nil // Clearing a retained topic never requires a MessageFrame.
	}
	now := h.now()
	err := h.limits.Check(pk.TopicName, pk.Payload, now)
	if err == nil {
		return pk, nil
	}
	if cl.Net.Inline {
		return pk, packets.ErrRejectPacket
	}
	disconnectCode := h.reject(cl, pk.TopicName, now, err)
	if cl.Properties.ProtocolVersion == 5 {
		_ = h.server.DisconnectClient(cl, disconnectCode)
	} else {
		cl.Stop(err)
	}
	// Returning the disconnect code would make Mochi send a PUBACK or PUBREC.
	return pk, packets.ErrRejectPacket
}

func classifyRejection(err error) (string, packets.Code) {
	var reason string
	var code packets.Code
	switch {
	case errors.Is(err, ErrStale):
		reason, code = "stale", packets.ErrImplementationSpecificError
	case errors.Is(err, ErrTypeMismatch):
		reason, code = "type_mismatch", packets.ErrTopicNameInvalid
	case errors.Is(err, ErrInvalidEnvelope):
		reason, code = "invalid_envelope", packets.ErrPayloadFormatInvalid
	case errors.Is(err, ErrInvalidFrame):
		reason, code = "invalid_frame", packets.ErrPayloadFormatInvalid
	case errors.Is(err, ErrInvalidTimestamp):
		reason, code = "invalid_timestamp", packets.ErrPayloadFormatInvalid
	default:
		reason, code = "invalid", packets.ErrPayloadFormatInvalid
	}
	code.Reason = err.Error()
	return reason, code
}

func (h *Hook) record(r Rejection) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.recent) >= maxRecentRejections {
		copy(h.recent, h.recent[1:])
		h.recent[len(h.recent)-1] = r
		return
	}
	h.recent = append(h.recent, r)
}

// RecentRejections returns recent rejections newest-first, optionally filtered by
// username, up to limit, along with the total matching count.
func (h *Hook) RecentRejections(username string, limit int) ([]Rejection, int) {
	if h == nil {
		return []Rejection{}, 0
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	out := make([]Rejection, 0, min(limit, len(h.recent)))
	total := 0
	for i := len(h.recent) - 1; i >= 0; i-- {
		r := h.recent[i]
		if username != "" && r.Username != username {
			continue
		}
		total++
		if len(out) < limit {
			out = append(out, r)
		}
	}
	return out, total
}

// CheckWill runs on the initial Will ACL check and again on delayed delivery.
func (h *Hook) CheckWill(cl *mqtt.Client, w mqtt.Will) bool {
	if h == nil || (w.Retain && len(w.Payload) == 0) {
		return true
	}
	now := h.now()
	if err := h.limits.Check(w.TopicName, w.Payload, now); err != nil {
		h.reject(cl, w.TopicName, now, err)
		return false
	}
	return true
}

func (h *Hook) reject(cl *mqtt.Client, topic string, now time.Time, err error) packets.Code {
	msgType := topicCode(topic)
	reason, disconnectCode := classifyRejection(err)
	if h.metrics != nil {
		h.metrics.J2735Rejected(msgType, reason)
	}
	h.record(Rejection{
		ClientID:        cl.ID,
		Username:        string(cl.Properties.Username),
		RemoteAddress:   cl.Net.Remote,
		Listener:        cl.Net.Listener,
		ProtocolVersion: cl.Properties.ProtocolVersion,
		Topic:           topic,
		MessageType:     msgType,
		Reason:          reason,
		Error:           err.Error(),
		RejectedAt:      now.UTC(),
	})
	h.Log.Warn("Rejected J2735 message", "client", cl.ID, "topic", topic, "reason", reason, "error", err)
	return disconnectCode
}
