package auth

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"testing"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/clientstats"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth/kctest"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
)

// These tests run the hook in a real Mochi server. The client end of each
// connection is unbuffered, so a client that stops reading stalls the server's
// next write at once.

func newServerFixture(t *testing.T, rows snapshot.Rows) *fixture {
	f := newFixture(t, Options{}, rows)
	if err := f.server.AddHook(f.hook, nil); err != nil {
		t.Fatal(err)
	}
	if err := f.server.Serve(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { f.server.Close() })
	return f
}

type peer struct {
	t       *testing.T
	conn    net.Conn
	r       *bufio.Reader
	version byte
}

// open sends a CONNECT with a clean start. The packet's flags stay as they are.
func (f *fixture) open(id string, version byte, pk packets.Packet) *peer {
	f.t.Helper()
	a, b := net.Pipe()
	f.t.Cleanup(func() { b.Close() })
	go f.server.EstablishConnection("tcp", a) //nolint:errcheck
	p := &peer{t: f.t, conn: b, r: bufio.NewReader(b), version: version}
	pk.FixedHeader.Type = packets.Connect
	pk.Connect.ProtocolName = []byte("MQTT")
	if version == 3 {
		pk.Connect.ProtocolName = []byte("MQIsdp")
	}
	pk.Connect.ClientIdentifier = id
	pk.Connect.Clean = true
	p.send(pk)
	return p
}

// connect logs in with MQTT 5 and returns the server's side too.
func (f *fixture) connect(id string, pk packets.Packet) (*peer, *mqtt.Client) {
	f.t.Helper()
	p := f.open(id, 5, pk)
	if code := p.read().ReasonCode; code != 0 {
		f.t.Fatalf("%s: login refused with code %#x", id, code)
	}
	cl, _ := f.server.Clients.Get(id)
	return p, cl
}

func (p *peer) send(pk packets.Packet) {
	p.t.Helper()
	pk.ProtocolVersion = p.version
	var buf bytes.Buffer
	encode := pk.PublishEncode
	switch pk.FixedHeader.Type {
	case packets.Connect:
		encode = pk.ConnectEncode
	case packets.Auth:
		encode = pk.AuthEncode
	}
	if err := encode(&buf); err != nil {
		p.t.Fatal(err)
	}
	p.conn.SetDeadline(time.Now().Add(10 * time.Second)) //nolint:errcheck
	if _, err := p.conn.Write(buf.Bytes()); err != nil {
		p.t.Fatal(err)
	}
}

// read returns the next CONNACK, PUBACK or DISCONNECT.
func (p *peer) read() packets.Packet {
	p.t.Helper()
	first, err := p.r.ReadByte()
	if err != nil {
		p.t.Fatal(err)
	}
	pk := packets.Packet{ProtocolVersion: p.version}
	if err := pk.FixedHeader.Decode(first); err != nil {
		p.t.Fatal(err)
	}
	n, _, err := packets.DecodeLength(p.r)
	if err != nil {
		p.t.Fatal(err)
	}
	pk.FixedHeader.Remaining = n
	body := make([]byte, n)
	for i := range body {
		if body[i], err = p.r.ReadByte(); err != nil {
			p.t.Fatal(err)
		}
	}
	switch pk.FixedHeader.Type {
	case packets.Connack:
		err = pk.ConnackDecode(body)
	case packets.Puback:
		err = pk.PubackDecode(body)
	case packets.Disconnect:
		err = pk.DisconnectDecode(body)
	default:
		p.t.Fatalf("unexpected packet type %d", pk.FixedHeader.Type)
	}
	if err != nil {
		p.t.Fatal(err)
	}
	return pk
}

// expectClosed fails the test unless the server closes the connection without
// sending anything else.
func (p *peer) expectClosed() {
	p.t.Helper()
	p.conn.SetDeadline(time.Now().Add(10 * time.Second)) //nolint:errcheck
	if b, err := p.r.ReadByte(); !errors.Is(err, io.EOF) {
		p.t.Errorf("read %#x, %v, want a closed connection", b, err)
	}
}

func publish(topicName, payload string, qos byte) packets.Packet {
	return packets.Packet{
		FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: qos, Retain: true},
		TopicName:   topicName,
		Payload:     []byte(payload),
		PacketID:    uint16(qos),
	}
}

func (f *fixture) retained(topicName string) string {
	pk, _ := f.server.Topics.Retained.Get(topicName)
	return string(pk.Payload)
}

func (f *fixture) eventually(what string, ok func() bool) {
	f.t.Helper()
	for range 500 {
		if ok() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	f.t.Fatalf("timed out waiting until %s", what)
}

func TestStalledClientsAreRevokedTogether(t *testing.T) {
	rows := baseRows()
	f := newServerFixture(t, rows)
	token := f.kc.Token("alice", "vehicle")
	var peers []*peer
	var clients []*mqtt.Client
	for i := range maxDisconnects + 20 {
		pk := connect("alice", token)
		pk.Connect.WillFlag, pk.Connect.WillRetain = true, true
		pk.Connect.WillTopic, pk.Connect.WillPayload = "BSM/alice/will", []byte("will")
		p, cl := f.connect(fmt.Sprintf("car-%d", i), pk)
		peers, clients = append(peers, p), append(clients, cl)
	}
	peers[0].send(publish("BSM/alice/before", "x", 0))
	f.eventually("the first publish is retained", func() bool { return f.retained("BSM/alice/before") != "" })

	done := make(chan struct{})
	go func() {
		f.load(deny(rows, "alice", time.Now().Add(time.Hour)))
		close(done)
	}()
	// Every client is still connected here, because none reads its DISCONNECT.
	f.eventually("the denial is loaded", func() bool { return f.snap.Load().Version == 2 })
	time.Sleep(200 * time.Millisecond)
	var wg sync.WaitGroup
	for _, p := range peers[:20] {
		wg.Go(func() { p.send(publish("BSM/alice/after", "x", 0)) })
	}
	wg.Wait()

	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("stalled clients still block the reload after 5s")
	}
	for _, cl := range clients {
		if !cl.Closed() {
			t.Fatalf("%s is still connected after the reload", cl.ID)
		}
	}
	f.eventually("every session has ended", func() bool { return f.server.Clients.Len() == 0 })
	if f.retained("BSM/alice/after") != "" {
		t.Error("a revoked client could still publish")
	}
	if f.retained("BSM/alice/will") != "" {
		t.Error("the Will of a revoked client was published")
	}
}

func TestWillOnWildcardTopicIsRefused(t *testing.T) {
	f := newServerFixture(t, baseRows())
	pk := f.as("alice")
	pk.Connect.WillFlag, pk.Connect.WillRetain = true, true
	pk.Connect.WillTopic, pk.Connect.WillPayload = "BSM/alice/#", []byte("boom")
	p := f.open("car", 5, pk)
	if code := p.read().ReasonCode; code != packets.ErrBadUsernameOrPassword.Code {
		t.Errorf("CONNACK code = %#x, want a refusal", code)
	}
	p.conn.Close()
	f.eventually("the connection has ended", func() bool { return f.server.Clients.Len() == 0 })
	if got := f.retained("BSM/alice/#"); got != "" {
		t.Errorf("retained %q on a wildcard topic", got)
	}
}

func TestTopicAliasFollowsNewDenyRule(t *testing.T) {
	rows := baseRows()
	rows.Rules = []snapshot.RuleRow{{RoleID: 10, TopicFilter: "#", Action: "ALL", Permission: "ALLOW"}}
	f := newServerFixture(t, rows)
	p, _ := f.connect("car", f.as("alice"))
	send := func(topicName, payload string) byte {
		pk := publish(topicName, payload, 1)
		pk.Properties.TopicAlias, pk.Properties.TopicAliasFlag = 1, true
		p.send(pk)
		return p.read().ReasonCode
	}
	if code := send("secret/x", "before"); code >= packets.ErrUnspecifiedError.Code {
		t.Fatalf("allowed publish refused with code %#x", code)
	}
	rows.Rules = append(rows.Rules, snapshot.RuleRow{RoleID: 10, TopicFilter: "secret/#", Action: "ALL", Permission: "DENY"})
	f.load(rows)
	if code := send("", "after"); code != packets.ErrNotAuthorized.Code {
		t.Errorf("publish by alias = %#x, want not authorized", code)
	}
	if got := f.retained("secret/x"); got != "before" {
		t.Errorf("retained payload = %q, want %q", got, "before")
	}
}

func TestTokenLoginInEveryVersion(t *testing.T) {
	f := newServerFixture(t, baseRows())
	stats := clientstats.NewHook(nil)
	if err := f.server.AddHook(stats, nil); err != nil {
		t.Fatal(err)
	}
	for _, version := range []byte{3, 4, 5} {
		id := fmt.Sprintf("car-%d", version)
		p := f.open(id, version, f.as("alice"))
		if code := p.read().ReasonCode; code != 0 {
			t.Fatalf("version %d: refused with code %#x", version, code)
		}
		p.send(publish("BSM/alice/"+id, "x", 1))
		if code := p.read().ReasonCode; code >= packets.ErrUnspecifiedError.Code {
			t.Errorf("version %d: publish refused with code %#x", version, code)
		}

		want := packets.ErrBadUsernameOrPassword.Code
		if version < 5 {
			want = packets.Err3NotAuthorized.Code
		}
		bad := f.open(id, version, connect("alice", f.kc.Token("bob", "vehicle")))
		if code := bad.read().ReasonCode; code != want {
			t.Errorf("version %d: refused with code %#x, want %#x", version, code, want)
		}
		bad.expectClosed()
		if got := stats.Totals(id).MessagesReceived; got != 1 {
			t.Errorf("version %d: a refused login changed the client's totals to %d", version, got)
		}
	}
	var none clientstats.Totals
	refused := f.open("stranger", 5, connect("alice", "x"))
	refused.read()
	refused.expectClosed()
	if got := stats.Totals("stranger"); got != none {
		t.Errorf("a refused login has totals %+v", got)
	}
}

func TestAuthPacketsAreRefused(t *testing.T) {
	f := newServerFixture(t, baseRows())
	for _, version := range []byte{3, 4, 5} {
		p := f.open("car", version, f.as("alice"))
		p.read()
		p.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Auth}, ReasonCode: packets.CodeReAuthenticate.Code})
		if version == 5 {
			if pk := p.read(); pk.FixedHeader.Type != packets.Disconnect || pk.ReasonCode != packets.ErrProtocolViolation.Code {
				t.Errorf("version 5: got packet type %d with code %#x", pk.FixedHeader.Type, pk.ReasonCode)
			}
		}
		p.expectClosed()
	}

	pk := f.as("alice")
	pk.Properties.AuthenticationMethod = "KEYCLOAK-JWT"
	p := f.open("car", 5, pk)
	if code := p.read().ReasonCode; code != packets.ErrBadAuthenticationMethod.Code {
		t.Errorf("enhanced authentication: code %#x", code)
	}
	p.expectClosed()
}

// shortToken returns a login whose token expires within a few seconds.
func (f *fixture) shortToken() (packets.Packet, time.Time) {
	exp := time.Now().Add(2 * time.Second).Truncate(time.Second)
	claims := kctest.Claims("alice", "vehicle")
	claims["exp"] = exp.Unix()
	return connect("alice", f.kc.Sign(claims)), exp
}

func TestClientIsDisconnectedAtExpiry(t *testing.T) {
	f := newServerFixture(t, baseRows())
	for _, version := range []byte{4, 5} {
		pk, exp := f.shortToken()
		pk.Connect.WillFlag, pk.Connect.WillRetain = true, true
		pk.Connect.WillTopic, pk.Connect.WillPayload = "BSM/alice/will", []byte("will")
		p := f.open("car", version, pk)
		if code := p.read().ReasonCode; code != 0 {
			t.Fatalf("refused with code %#x", code)
		}
		if version == 5 {
			if pk := p.read(); pk.FixedHeader.Type != packets.Disconnect || pk.ReasonCode != packets.ErrMaxConnectTime.Code {
				t.Errorf("got packet type %d with code %#x", pk.FixedHeader.Type, pk.ReasonCode)
			}
		}
		p.expectClosed()
		if late := time.Since(exp); late < -50*time.Millisecond || late > time.Second {
			t.Errorf("version %d: disconnected %v after the token expired", version, late)
		}
		f.eventually("the session has ended", func() bool { return f.server.Clients.Len() == 0 })
	}
	if f.retained("BSM/alice/will") != "" {
		t.Error("the Will of a client with an expired token was published")
	}
}

func TestReconnectWithNewTokenOutlivesTheOldOne(t *testing.T) {
	f := newServerFixture(t, baseRows())
	pk, exp := f.shortToken()
	first, cl := f.connect("car", pk)
	old, _ := f.hook.Session(cl)
	second := f.open("car", 5, f.as("alice")) // takes the session over
	if code := first.read().ReasonCode; code != packets.ErrSessionTakenOver.Code {
		t.Errorf("the first connection ended with code %#x", code)
	}
	first.expectClosed()
	if code := second.read().ReasonCode; code != 0 {
		t.Fatalf("refused with code %#x", code)
	}
	f.eventually("the old session is forgotten", func() bool { _, ok := f.hook.Session(cl); return !ok })
	if old.expiry.Stop() {
		t.Error("the timer of the old session still runs")
	}
	time.Sleep(time.Until(exp.Add(200 * time.Millisecond)))
	second.send(publish("BSM/alice/x", "x", 1))
	if pk := second.read(); pk.FixedHeader.Type != packets.Puback {
		t.Errorf("got packet type %d", pk.FixedHeader.Type)
	}
}
