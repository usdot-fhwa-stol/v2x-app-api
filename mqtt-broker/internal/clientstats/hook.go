// Package clientstats counts traffic per MQTT client and per listener.
// Per-client totals are for the admin API. Prometheus only gets listener
// and disconnect series, so a client ID never becomes a metric label.
package clientstats

import (
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

// Totals are cumulative counts for one client since it was first seen.
type Totals struct {
	MessagesReceived int64
	MessagesSent     int64
	BytesReceived    int64
	BytesSent        int64
	MessagesDropped  int64
}

// Recorder receives the low-cardinality series.
type Recorder interface {
	ListenerReceived(listener string, publishes, bytes int64)
	ListenerSent(listener string, publishes, bytes int64)
	Disconnect(reason string)
}

// Hook records client and listener traffic from MQTT packet hooks.
type Hook struct {
	mqtt.HookBase
	rec     Recorder
	clients sync.Map // client ID -> *counters
}

type counters struct {
	messagesReceived atomic.Int64
	messagesSent     atomic.Int64
	bytesReceived    atomic.Int64
	bytesSent        atomic.Int64
	messagesDropped  atomic.Int64
}

// NewHook returns a hook. rec may be nil.
func NewHook(rec Recorder) *Hook {
	return &Hook{rec: rec}
}

// ID implements mqtt.Hook.
func (h *Hook) ID() string { return "client-stats" }

// Provides implements mqtt.Hook.
func (h *Hook) Provides(b byte) bool {
	switch b {
	case mqtt.OnPacketRead, mqtt.OnPacketSent, mqtt.OnPublishDropped, mqtt.OnDisconnect, mqtt.OnClientExpired:
		return true
	default:
		return false
	}
}

// Totals returns the counters for a client. A client with no traffic is zero.
func (h *Hook) Totals(clientID string) Totals {
	if h == nil {
		return Totals{}
	}
	v, ok := h.clients.Load(clientID)
	if !ok {
		return Totals{}
	}
	c := v.(*counters)
	return Totals{
		MessagesReceived: c.messagesReceived.Load(),
		MessagesSent:     c.messagesSent.Load(),
		BytesReceived:    c.bytesReceived.Load(),
		BytesSent:        c.bytesSent.Load(),
		MessagesDropped:  c.messagesDropped.Load(),
	}
}

// OnPacketRead counts bytes and publishes the client sent.
func (h *Hook) OnPacketRead(cl *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	if skip(cl) {
		return pk, nil
	}
	n := packetWireSize(pk)
	pubs := int64(0)
	if pk.FixedHeader.Type == packets.Publish {
		pubs = 1
	}
	c := h.counter(cl.ID)
	c.bytesReceived.Add(n)
	if pubs == 1 {
		c.messagesReceived.Add(1)
	}
	if label, ok := listenerLabel(cl.Net.Listener); ok && h.rec != nil {
		h.rec.ListenerReceived(label, pubs, n)
	}
	return pk, nil
}

// OnPacketSent counts bytes and publishes written to the client.
func (h *Hook) OnPacketSent(cl *mqtt.Client, pk packets.Packet, b []byte) {
	if skip(cl) {
		return
	}
	n := int64(len(b))
	if n == 0 {
		// Mochi can drain the encoded buffer when it writes directly to the socket.
		n = packetWireSize(pk)
	}
	pubs := int64(0)
	if pk.FixedHeader.Type == packets.Publish {
		pubs = 1
	}
	c := h.counter(cl.ID)
	c.bytesSent.Add(n)
	if pubs == 1 {
		c.messagesSent.Add(1)
	}
	if label, ok := listenerLabel(cl.Net.Listener); ok && h.rec != nil {
		h.rec.ListenerSent(label, pubs, n)
	}
}

// OnPublishDropped counts a publish the broker did not queue for this client.
func (h *Hook) OnPublishDropped(cl *mqtt.Client, _ packets.Packet) {
	if skip(cl) {
		return
	}
	h.counter(cl.ID).messagesDropped.Add(1)
}

// OnDisconnect records why the connection ended and drops totals when the session is gone.
func (h *Hook) OnDisconnect(cl *mqtt.Client, err error, expire bool) {
	if cl == nil || cl.Net.Inline {
		return
	}
	if h.rec != nil {
		h.rec.Disconnect(DisconnectReason(cl, err))
	}
	if expire && !cl.IsTakenOver() {
		h.clients.Delete(cl.ID)
	}
}

// OnClientExpired drops totals for a persistent session that has expired.
func (h *Hook) OnClientExpired(cl *mqtt.Client) {
	if cl == nil {
		return
	}
	h.clients.Delete(cl.ID)
}

func (h *Hook) counter(id string) *counters {
	if v, ok := h.clients.Load(id); ok {
		return v.(*counters)
	}
	c := &counters{}
	actual, _ := h.clients.LoadOrStore(id, c)
	return actual.(*counters)
}

func skip(cl *mqtt.Client) bool {
	return cl == nil || cl.ID == "" || cl.Net.Inline
}

func listenerLabel(id string) (string, bool) {
	switch id {
	case "tcp", "tls", "ws":
		return id, true
	case "":
		return "", false
	default:
		return "other", true
	}
}

// packetWireSize is the fixed header plus the remaining bytes.
func packetWireSize(pk packets.Packet) int64 {
	rem := int64(pk.FixedHeader.Remaining)
	n := int64(1)
	r := rem
	for {
		n++
		r >>= 7
		if r == 0 {
			break
		}
	}
	return n + rem
}

// DisconnectReason maps a disconnect error onto a fixed label set.
func DisconnectReason(cl *mqtt.Client, err error) string {
	if cl != nil && cl.IsTakenOver() {
		return "taken_over"
	}
	if err == nil {
		return "clean"
	}
	var code packets.Code
	if errors.As(err, &code) {
		switch code.Code {
		case 0x00:
			return "clean"
		case packets.ErrNotAuthorized.Code:
			return "not_authorized"
		case packets.ErrServerShuttingDown.Code:
			return "shutdown"
		case packets.ErrKeepAliveTimeout.Code:
			return "keepalive"
		case packets.ErrSessionTakenOver.Code:
			return "taken_over"
		case packets.ErrReceiveMaximum.Code, packets.ErrQuotaExceeded.Code:
			return "quota"
		case packets.ErrPacketTooLarge.Code:
			return "packet_too_large"
		case packets.ErrMalformedPacket.Code:
			return "malformed"
		default:
			return "protocol"
		}
	}
	if errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed) || errors.Is(err, mqtt.ErrConnectionClosed) {
		return "closed"
	}
	return "error"
}
