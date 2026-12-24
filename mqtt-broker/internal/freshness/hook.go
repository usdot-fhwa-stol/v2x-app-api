package freshness

import (
	"errors"
	"sync"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

const maxRecentRejections = 200

// closeDelay is how long an MQTT 3 client stays connected after a rejected QoS 1
// or 2 publish. It lets the client receive the acknowledgement and finish the QoS 2
// handshake. Otherwise the client would send the same message again after every
// reconnect.
const closeDelay = time.Second

// writeTimeout is how long acknowledging a rejected MQTT 5 publish may block before
// the connection is closed. MQTT 5 connections otherwise stay open.
const writeTimeout = 10 * time.Second

var errStalled = errors.New("client stopped reading: the acknowledgement of a rejected J2735 publish timed out")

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
	limits       Limits
	metrics      Metrics
	now          func() time.Time
	closeDelay   time.Duration
	writeTimeout time.Duration
	closing      sync.Map // *mqtt.Client -> struct{}, MQTT 3 only, from a rejected QoS 1 or 2 publish until its timer fires

	mu      sync.Mutex // guards the fields below
	limiter *reportLimiter
	recent  []Rejection
}

func NewHook(limits Limits, metrics Metrics) *Hook {
	return &Hook{
		limits: limits, metrics: metrics, now: time.Now,
		closeDelay: closeDelay, writeTimeout: writeTimeout, limiter: newReportLimiter(),
	}
}

func (h *Hook) ID() string { return "j2735-freshness" }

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
	code := h.reject(cl, pk.TopicName, now, err)
	// Always return ErrRejectPacket: Mochi logs the whole packet as an error for any
	// other code. It takes no receive quota before this hook, so there is none to return.
	if cl.Properties.ProtocolVersion == 5 {
		if pk.FixedHeader.Qos > 0 {
			// Closing the connection is what ends a blocked write. The keepalive
			// deadline can be hours away or off.
			timer := time.AfterFunc(h.writeTimeout, func() { cl.Stop(errStalled) })
			acknowledge(cl, pk, code)
			timer.Stop()
		}
		return pk, packets.ErrRejectPacket
	}
	// MQTT 3 can't report the error, so the client is disconnected.
	if pk.FixedHeader.Qos == 0 {
		if _, closing := h.closing.Load(cl); !closing {
			cl.Stop(err)
		}
		return pk, packets.ErrRejectPacket
	}
	// Start the timer first. Closing the connection also ends the write below if the
	// client has stopped reading. The timer removes the entry however the connection ends.
	if _, closing := h.closing.LoadOrStore(cl, struct{}{}); !closing {
		time.AfterFunc(h.closeDelay, func() {
			cl.Stop(err)
			h.closing.Delete(cl)
		})
	}
	acknowledge(cl, pk, code)
	return pk, packets.ErrRejectPacket
}

// acknowledge ends the delivery of a rejected publish. The reason is encoded only
// for MQTT 5; other clients get a normal acknowledgement. The broker keeps no state
// for the message: Mochi answers PUBREL for an unknown packet ID with PUBCOMP.
func acknowledge(cl *mqtt.Client, pk packets.Packet, code packets.Code) {
	ack := packets.Packet{
		FixedHeader: packets.FixedHeader{Type: packets.Puback},
		PacketID:    pk.PacketID,
		ReasonCode:  code.Code,
		Properties:  packets.Properties{ReasonString: code.Reason},
	}
	if pk.FixedHeader.Qos == 2 {
		ack.FixedHeader.Type = packets.Pubrec
	}
	if err := cl.WritePacket(ack); errors.Is(err, packets.ErrPacketTooLarge) {
		// The reason string is optional. Without an acknowledgement the client would
		// lose a place in its send quota for as long as it stays connected.
		ack.Properties.ReasonString = ""
		_ = cl.WritePacket(ack)
	}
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

// report adds r to the history unless the limiter refuses it, and returns whether
// it did.
func (h *Hook) report(r Rejection) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if !h.limiter.allow(r.ClientID, r.Topic, r.Reason, r.RejectedAt) {
		return false
	}
	if len(h.recent) >= maxRecentRejections {
		copy(h.recent, h.recent[1:])
		h.recent[len(h.recent)-1] = r
		return true
	}
	h.recent = append(h.recent, r)
	return true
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

// reject counts a rejection. It also logs and records it, at most once per client
// ID, topic and reason each minute.
func (h *Hook) reject(cl *mqtt.Client, topic string, now time.Time, err error) packets.Code {
	msgType := topicCode(topic)
	reason, code := classifyRejection(err)
	if h.metrics != nil {
		h.metrics.J2735Rejected(msgType, reason)
	}
	if h.report(Rejection{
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
	}) {
		h.Log.Warn("Rejected J2735 message", "client", cl.ID, "topic", topic, "reason", reason, "error", err)
	}
	return code
}
