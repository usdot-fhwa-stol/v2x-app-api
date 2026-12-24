package clientstats

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"log/slog"
	"net"
	"testing"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/hooks/storage"
	"github.com/usdot-fhwa-stol/server/v2/listeners"
	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/auth"
)

// access lets every user in except "bad", and restores one stored session.
type access struct{ mqtt.HookBase }

func (*access) ID() string { return "access" }
func (*access) Provides(b byte) bool {
	return b == mqtt.OnConnectAuthenticate || b == mqtt.OnACLCheck || b == mqtt.StoredClients
}
func (*access) OnConnectAuthenticate(_ *mqtt.Client, pk packets.Packet) bool {
	return string(pk.Connect.Username) != "bad"
}
func (*access) OnACLCheck(*mqtt.Client, string, bool) bool { return true }
func (*access) StoredClients() ([]storage.Client, error) {
	return []storage.Client{{ID: "stored", ProtocolVersion: 4}}, nil
}

type reasons chan string

func (reasons) ListenerReceived(string, int64, int64) {}
func (reasons) ListenerSent(string, int64, int64)     {}
func (r reasons) Disconnect(reason string)            { r <- reason }

type fixture struct {
	t       *testing.T
	server  *mqtt.Server
	hook    *Hook
	reasons reasons
	addr    string
}

func newFixture(t *testing.T) *fixture {
	f := &fixture{
		t:       t,
		server:  mqtt.New(&mqtt.Options{Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}),
		reasons: make(reasons, 100),
	}
	f.hook = NewHook(f.reasons)
	l := listeners.NewTCP(listeners.Config{ID: "tcp", Address: "127.0.0.1:0"})
	for _, err := range []error{
		f.server.AddHook(new(access), nil),
		f.server.AddHook(f.hook, nil),
		f.server.AddListener(l),
		f.server.Serve(),
	} {
		if err != nil {
			t.Fatal(err)
		}
	}
	f.addr = l.Address()
	return f
}

type session struct {
	version   byte
	clean     bool
	keepalive uint16
	username  string
}

// connect sends a CONNECT, waits for the CONNACK and returns its code.
func (f *fixture) connect(id string, s session) (net.Conn, byte) {
	f.t.Helper()
	conn, err := net.Dial("tcp", f.addr)
	if err != nil {
		f.t.Fatal(err)
	}
	f.t.Cleanup(func() { conn.Close() })
	conn.SetDeadline(time.Now().Add(10 * time.Second)) //nolint:errcheck
	f.send(conn, packets.Packet{
		FixedHeader:     packets.FixedHeader{Type: packets.Connect},
		ProtocolVersion: s.version,
		Connect: packets.ConnectParams{
			ProtocolName: []byte("MQTT"), ClientIdentifier: id, Clean: s.clean, Keepalive: s.keepalive,
			UsernameFlag: true, Username: []byte(s.username),
		},
	})
	r := bufio.NewReader(conn)
	if _, err := r.ReadByte(); err != nil {
		f.t.Fatal(err)
	}
	n, _, err := packets.DecodeLength(r)
	if err != nil {
		f.t.Fatal(err)
	}
	body := make([]byte, n)
	if _, err := io.ReadFull(r, body); err != nil {
		f.t.Fatal(err)
	}
	return conn, body[1]
}

func (f *fixture) send(conn net.Conn, pk packets.Packet) {
	f.t.Helper()
	var buf bytes.Buffer
	encode := map[byte]func(*bytes.Buffer) error{
		packets.Connect: pk.ConnectEncode, packets.Publish: pk.PublishEncode, packets.Disconnect: pk.DisconnectEncode,
	}[pk.FixedHeader.Type]
	if err := encode(&buf); err != nil {
		f.t.Fatal(err)
	}
	if _, err := conn.Write(buf.Bytes()); err != nil {
		f.t.Fatal(err)
	}
}

func (f *fixture) publish(conn net.Conn) {
	f.t.Helper()
	f.send(conn, packets.Packet{
		FixedHeader: packets.FixedHeader{Type: packets.Publish}, ProtocolVersion: 4, TopicName: "t", Payload: []byte("x"),
	})
}

func (f *fixture) wantReason(want string) {
	f.t.Helper()
	select {
	case got := <-f.reasons:
		if got != want {
			f.t.Errorf("disconnect reason = %q, want %q", got, want)
		}
	case <-time.After(5 * time.Second):
		f.t.Fatalf("no disconnect reported, want %q", want)
	}
}

func (f *fixture) wantReceived(id string, want int64) {
	f.t.Helper()
	var got int64
	for range 500 {
		if got = f.hook.Totals(id).MessagesReceived; got == want {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	f.t.Fatalf("%s: messages received = %d, want %d", id, got, want)
}

func (f *fixture) wantEntries(want int) {
	f.t.Helper()
	var got int
	for range 500 {
		got = 0
		f.hook.clients.Range(func(any, any) bool { got++; return true })
		if got == want {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	f.t.Fatalf("entries = %d, want %d", got, want)
}

func TestTotalsFollowTheSession(t *testing.T) {
	f := newFixture(t)
	defer f.server.Close()
	persistent := session{version: 4}

	conn, _ := f.connect("obu", persistent)
	f.publish(conn)
	f.wantReceived("obu", 1)
	before := f.hook.Totals("obu")
	for i := range 20 {
		f.connect(fmt.Sprintf("random-%d", i), session{version: 5, username: "bad"})
	}
	if _, code := f.connect("obu", session{version: 5, username: "bad"}); code == 0 {
		t.Fatal("login accepted, want it refused")
	}
	f.wantEntries(1)
	if got := f.hook.Totals("obu"); got != before {
		t.Errorf("refused login changed the totals of the client: %+v, want %+v", got, before)
	}

	// The totals continue on a reconnect and on a takeover.
	conn.Close()
	f.wantReason("closed")
	conn, _ = f.connect("obu", persistent)
	f.publish(conn)
	f.wantReceived("obu", 2)
	conn, _ = f.connect("obu", persistent)
	f.wantReason("taken_over")
	f.publish(conn)
	f.wantReceived("obu", 3)

	// A clean start is a new session, and so is any session after a clean one.
	conn, _ = f.connect("obu", session{version: 4, clean: true})
	f.wantReason("taken_over")
	f.wantReceived("obu", 0)
	f.publish(conn)
	f.wantReceived("obu", 1)
	conn, _ = f.connect("obu", persistent)
	f.wantReason("taken_over")
	f.wantReceived("obu", 0)

	// The entry goes with its session.
	conn.Close()
	f.wantReason("closed")
	f.wantEntries(1)
	cl, _ := f.server.Clients.Get("obu")
	f.server.DiscardSession(cl)
	f.wantEntries(0)
	conn, _ = f.connect("obu", session{version: 5})
	f.wantEntries(1)
	conn.Close()
	f.wantEntries(0)
}

func TestReasonsReportedByTheServer(t *testing.T) {
	f := newFixture(t)
	disconnect := func(code packets.Code) func(net.Conn, *mqtt.Client) {
		return func(_ net.Conn, cl *mqtt.Client) { auth.Disconnect(f.server, cl, code) }
	}
	leave := func(reason packets.Code) func(net.Conn, *mqtt.Client) {
		return func(conn net.Conn, _ *mqtt.Client) {
			f.send(conn, packets.Packet{
				FixedHeader: packets.FixedHeader{Type: packets.Disconnect}, ProtocolVersion: 5, ReasonCode: reason.Code,
			})
		}
	}
	for _, tc := range []struct {
		name    string
		session session
		end     func(net.Conn, *mqtt.Client)
		want    string
	}{
		{"client disconnects", session{version: 5}, leave(packets.CodeDisconnect), "clean"},
		{"client disconnects with its Will", session{version: 5}, leave(packets.CodeDisconnectWillMessage), "clean"},
		{"connection drops", session{version: 4}, func(conn net.Conn, _ *mqtt.Client) { conn.Close() }, "closed"},
		{"keepalive passes", session{version: 4, keepalive: 1}, func(net.Conn, *mqtt.Client) {}, "keepalive"},
		{"MQTT 5 revocation", session{version: 5}, disconnect(packets.ErrNotAuthorized), "not_authorized"},
		{"MQTT 3 revocation", session{version: 4}, disconnect(packets.ErrNotAuthorized), "not_authorized"},
		{"token expires", session{version: 5}, disconnect(packets.ErrMaxConnectTime), "token_expired"},
		{"administrator disconnects", session{version: 5}, disconnect(packets.ErrAdministrativeAction), "administrative"},
		{"administrator deletes the session", session{version: 4}, func(_ net.Conn, cl *mqtt.Client) { f.server.DiscardSession(cl) }, "administrative"},
		{"another connection takes over", session{version: 5}, func(net.Conn, *mqtt.Client) { f.connect("obu", session{version: 5, clean: true}) }, "taken_over"},
	} {
		tc.session.clean = true
		conn, code := f.connect("obu", tc.session)
		if code != 0 {
			t.Fatalf("%s: login refused with code %#x", tc.name, code)
		}
		cl, _ := f.server.Clients.Get("obu")
		tc.end(conn, cl)
		t.Log(tc.name)
		f.wantReason(tc.want)
	}
	// The last case left a connection open.
	f.server.Close()
	f.wantReason("shutdown")
	if len(f.reasons) != 0 {
		t.Errorf("unexpected reason %q", <-f.reasons)
	}
}
