package clientstats

import (
	"io"
	"net"
	"testing"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

type record struct {
	inPubs, inBytes   int64
	outPubs, outBytes int64
	outListener       string
	reasons           []string
}

func (r *record) ListenerReceived(_ string, publishes, bytes int64) {
	r.inPubs += publishes
	r.inBytes += bytes
}

func (r *record) ListenerSent(listener string, publishes, bytes int64) {
	r.outListener = listener
	r.outPubs += publishes
	r.outBytes += bytes
}

func (r *record) Disconnect(reason string) { r.reasons = append(r.reasons, reason) }

func client(id, listener string) *mqtt.Client {
	cl := &mqtt.Client{ID: id}
	cl.Net.Listener = listener
	cl.Net.Conn, _ = net.Pipe()
	return cl
}

func TestTrafficAndDisconnect(t *testing.T) {
	rec := &record{}
	h := NewHook(rec)
	cl := client("obu-1", "tcp")
	h.OnSessionEstablish(cl, packets.Packet{})

	if _, err := h.OnPacketRead(cl, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Remaining: 128}}); err != nil {
		t.Fatal(err)
	}
	h.OnPacketSent(cl, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish}}, make([]byte, 10))
	h.OnPublishDropped(cl, packets.Packet{})
	h.OnPacketRead(cl, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pingreq}})

	got := h.Totals("obu-1")
	if got.MessagesReceived != 1 || got.MessagesSent != 1 || got.MessagesDropped != 1 {
		t.Fatalf("messages %+v", got)
	}
	// The PUBLISH has a three-byte header and a 128-byte body.
	// The subsequent PINGREQ contributes another two bytes to both totals.
	const receivedBytes = 3 + 128 + 2
	if got.BytesReceived != receivedBytes || got.BytesSent != 10 {
		t.Fatalf("bytes %+v", got)
	}
	if rec.inPubs != 1 || rec.inBytes != receivedBytes || rec.outPubs != 1 || rec.outBytes != 10 {
		t.Fatalf("listener %+v", rec)
	}

	h.OnDisconnect(cl, nil, false)
	if h.Totals("obu-1").MessagesReceived != 1 {
		t.Fatal("persistent session dropped totals")
	}
	h.OnDisconnect(cl, io.EOF, true)
	if h.Totals("obu-1").MessagesReceived != 0 {
		t.Fatal("expired session kept totals")
	}
	if len(rec.reasons) != 2 || rec.reasons[0] != "clean" || rec.reasons[1] != "closed" {
		t.Fatalf("reasons %v", rec.reasons)
	}
}

func TestDisconnectReasons(t *testing.T) {
	cl := client("obu-1", "tls")
	if DisconnectReason(cl, packets.ErrKeepAliveTimeout) != "keepalive" {
		t.Fatal("keepalive")
	}
	if DisconnectReason(cl, packets.ErrNotAuthorized) != "not_authorized" {
		t.Fatal("auth")
	}
	cl.Stop(packets.ErrSessionTakenOver)
	if DisconnectReason(cl, packets.ErrSessionTakenOver) != "taken_over" {
		t.Fatal("takeover")
	}
}

func TestUnknownListenerIsOneSeries(t *testing.T) {
	rec := &record{}
	h := NewHook(rec)
	cl := client("x", "weird")
	h.OnPacketSent(cl, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pingresp}}, []byte{0xd0, 0x00})
	if rec.outListener != "other" || rec.outBytes != 2 || rec.outPubs != 0 {
		t.Fatalf("listener %+v", rec)
	}
}

func TestSentBytesWhenWriteDrainsBuffer(t *testing.T) {
	rec := &record{}
	h := NewHook(rec)
	cl := client("obu-2", "tls")
	h.OnSessionEstablish(cl, packets.Packet{})
	pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Remaining: 128}}

	h.OnPacketSent(cl, pk, nil)

	const wireBytes = 3 + 128
	if got := h.Totals(cl.ID); got.BytesSent != wireBytes || got.MessagesSent != 1 {
		t.Fatalf("client totals: %+v", got)
	}
	if rec.outListener != "tls" || rec.outBytes != wireBytes || rec.outPubs != 1 {
		t.Fatalf("listener totals: %+v", rec)
	}
}
