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

// Totals are cumulative counts for one client since its session began.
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
	owner            atomic.Pointer[mqtt.Client] // the latest connection of the session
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
	case mqtt.OnSessionEstablish, mqtt.OnPacketRead, mqtt.OnPacketSent, mqtt.OnPublishDropped, mqtt.OnDisconnect, mqtt.OnClientExpired:
		return true
	default:
		return false
	}
}

// OnSessionEstablish starts the counters of an authenticated client, or continues
// them if it resumes a persistent session. Nothing else creates an entry, so
// refused logins leave none behind. Mochi holds the client ID's session lock here,
// in OnDisconnect and in OnClientExpired.
func (h *Hook) OnSessionEstablish(cl *mqtt.Client, pk packets.Packet) {
	if skip(cl) {
		return
	}
	if v, ok := h.clients.Load(cl.ID); ok && !pk.Connect.Clean {
		c := v.(*counters)
		// The clean session of an MQTT 3 client ends even if it is replaced while connected.
		if old := c.owner.Load(); !old.Properties.Clean || old.Properties.ProtocolVersion >= 5 {
			c.owner.Store(cl)
			return
		}
	}
	c := &counters{}
	c.owner.Store(cl)
	h.clients.Store(cl.ID, c)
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
	if c := h.counter(cl); c != nil {
		c.bytesReceived.Add(n)
		c.messagesReceived.Add(pubs)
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
	if c := h.counter(cl); c != nil {
		c.bytesSent.Add(n)
		c.messagesSent.Add(pubs)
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
	if c := h.counter(cl); c != nil {
		c.messagesDropped.Add(1)
	}
}

// OnDisconnect records why the connection ended and drops totals when the session is gone.
func (h *Hook) OnDisconnect(cl *mqtt.Client, err error, expire bool) {
	if cl == nil || cl.Net.Inline {
		return
	}
	// Mochi also calls this for sessions loaded from storage, which had no connection.
	if h.rec != nil && cl.Net.Conn != nil {
		h.rec.Disconnect(DisconnectReason(cl, err))
	}
	if expire {
		h.forget(cl)
	}
}

// OnClientExpired drops totals for a persistent session that has expired.
func (h *Hook) OnClientExpired(cl *mqtt.Client) {
	if cl == nil {
		return
	}
	h.forget(cl)
}

// forget drops the totals of cl's session, unless a newer connection has it.
func (h *Hook) forget(cl *mqtt.Client) {
	if h.counter(cl) != nil {
		h.clients.Delete(cl.ID)
	}
}

// counter returns the counters of the session that cl owns, or nil if it owns
// none: its login was refused, or another connection uses its client ID.
func (h *Hook) counter(cl *mqtt.Client) *counters {
	if v, ok := h.clients.Load(cl.ID); ok {
		if c := v.(*counters); c.owner.Load() == cl {
			return c
		}
	}
	return nil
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

// DisconnectReason maps the reason a connection ended onto a fixed label set.
// When the broker closes a connection, err is often only the read error that
// follows, so the client's stop cause comes first.
func DisconnectReason(cl *mqtt.Client, err error) string {
	if cl != nil {
		if cause := cl.StopCause(); cause != nil {
			err = cause
		} else if cl.IsTakenOver() {
			return "taken_over"
		}
	}
	if err == nil {
		return "clean"
	}
	var code packets.Code
	if errors.As(err, &code) {
		if code.Code < packets.ErrUnspecifiedError.Code { // the client's own DISCONNECT, with or without its Will
			return "clean"
		}
		switch code.Code {
		case packets.ErrNotAuthorized.Code:
			return "not_authorized"
		case packets.ErrMaxConnectTime.Code:
			return "token_expired"
		case packets.ErrAdministrativeAction.Code:
			return "administrative"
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
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() { // the read deadline is the keepalive
		return "keepalive"
	}
	if errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed) || errors.Is(err, mqtt.ErrConnectionClosed) {
		return "closed"
	}
	return "error"
}
