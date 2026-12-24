package broker

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"io"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth/kctest"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/settings"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
)

// fakeStore serves configuration rows that a test can change.
type fakeStore struct {
	mu   sync.Mutex
	rows snapshot.Rows
}

func (f *fakeStore) Load(context.Context) (snapshot.Rows, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.rows, nil
}
func (f *fakeStore) Listen(ctx context.Context, _ func()) { <-ctx.Done() }
func (f *fakeStore) Close()                               {}

func (f *fakeStore) deny(subject string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.rows.Denied = []snapshot.DeniedRow{{Subject: subject, ExpiresAt: time.Now().Add(time.Hour)}}
}

type logBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (l *logBuffer) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.Write(p)
}

func (l *logBuffer) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.String()
}

type testBroker struct {
	*Broker
	t      *testing.T
	kc     *kctest.Server
	store  *fakeStore
	logs   *logBuffer
	cancel context.CancelFunc
	done   chan error
}

func testSettings(t *testing.T, env map[string]string) *settings.Settings {
	t.Helper()
	s, err := settings.LoadFrom(func(k string) (string, bool) {
		if v, ok := env[k]; ok {
			return v, true
		}
		v, ok := map[string]string{
			"MQTT_BROKER_TCP_ADDRESS": "127.0.0.1:0",
			"MQTT_BROKER_PERSISTENCE": "none",
			"MQTT_BROKER_DATA_DIR":    t.TempDir(),
			"MQTT_BROKER_JWT_ISSUER":  kctest.Issuer,
			"MQTT_BROKER_JWKS_URL":    "http://127.0.0.1:1/certs", // nothing listens there
		}[k]
		return v, ok
	})
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// startBroker runs a broker that logs everything, until the test ends or stop is
// called. Tokens with the role "r" may use topics below a/.
func startBroker(t *testing.T, env map[string]string) *testBroker {
	t.Helper()
	kc := kctest.New(t)
	all := map[string]string{"MQTT_BROKER_JWKS_URL": kc.URL}
	maps.Copy(all, env)
	st := &fakeStore{rows: snapshot.Rows{
		Roles: []snapshot.RoleRow{{ID: 1, Name: "r"}},
		Rules: []snapshot.RuleRow{{RoleID: 1, TopicFilter: "a/#", Action: "ALL", Permission: "ALLOW"}},
	}}
	logs := &logBuffer{}
	b, err := newBroker(testSettings(t, all), st, slog.New(slog.NewJSONHandler(logs, &slog.HandlerOptions{Level: slog.LevelDebug})))
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	tb := &testBroker{Broker: b, t: t, kc: kc, store: st, logs: logs, cancel: cancel, done: make(chan error, 1)}
	go func() { tb.done <- b.Run(ctx) }()
	t.Cleanup(cancel)
	waitFor(t, "the broker to be ready", b.Ready)
	if all["MQTT_BROKER_JWKS_URL"] == kc.URL {
		waitFor(t, "the signing keys", func() bool { n, _ := b.keys.Status(); return n > 0 })
	}
	return tb
}

// stop shuts the broker down and fails the test if that takes longer than limit.
func (b *testBroker) stop(limit time.Duration) {
	b.t.Helper()
	b.cancel()
	select {
	case err := <-b.done:
		if err != nil {
			b.t.Errorf("Run: %v", err)
		}
	case <-time.After(limit):
		b.t.Fatalf("shutdown takes longer than %v", limit)
	}
}

func waitFor(t *testing.T, what string, ok func() bool) {
	t.Helper()
	for deadline := time.Now().Add(5 * time.Second); !ok(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
	}
}

type testClient struct {
	net.Conn
	t *testing.T
	r *bufio.Reader
}

func (b *testBroker) dial() *testClient {
	b.t.Helper()
	l, _ := b.server.Listeners.Get(ListenerTCP)
	conn, err := net.Dial("tcp", l.Address())
	if err != nil {
		b.t.Fatal(err)
	}
	b.t.Cleanup(func() { conn.Close() })
	return &testClient{Conn: conn, t: b.t, r: bufio.NewReader(conn)}
}

// connect logs a client in with a new token. Its ID is its username.
func (b *testBroker) connect(username string, version byte, props packets.Properties) *testClient {
	b.t.Helper()
	c := b.dial()
	c.sendConnect(username, b.kc.Token(username, "r"), version, props)
	if body := c.expect(packets.Connack); body[1] != 0 {
		b.t.Fatalf("CONNACK code %#x", body[1])
	}
	return c
}

func (c *testClient) sendConnect(username, token string, version byte, props packets.Properties) {
	c.t.Helper()
	c.send(packets.Packet{ProtocolVersion: version, Properties: props, Connect: packets.ConnectParams{
		ProtocolName: []byte("MQTT"), ClientIdentifier: username, Clean: true,
		UsernameFlag: true, Username: []byte(username), PasswordFlag: true, Password: []byte(token),
	}}, packets.Connect, (*packets.Packet).ConnectEncode)
}

func (c *testClient) publish(version byte, topic string, payload []byte, qos byte, retain bool) {
	c.t.Helper()
	c.send(packets.Packet{
		ProtocolVersion: version, TopicName: topic, Payload: payload, PacketID: 7,
		FixedHeader: packets.FixedHeader{Qos: qos, Retain: retain},
	}, packets.Publish, (*packets.Packet).PublishEncode)
}

func (c *testClient) send(pk packets.Packet, kind byte, encode func(*packets.Packet, *bytes.Buffer) error) {
	c.t.Helper()
	pk.FixedHeader.Type = kind
	var buf bytes.Buffer
	if err := encode(&pk, &buf); err != nil {
		c.t.Fatal(err)
	}
	if _, err := c.Write(buf.Bytes()); err != nil {
		c.t.Fatal(err)
	}
}

// expect reads one packet of the given type and returns its body.
func (c *testClient) expect(kind byte) []byte {
	c.t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	header, err := c.r.ReadByte()
	if err != nil {
		c.t.Fatalf("waiting for %s: %v", packets.PacketNames[kind], err)
	}
	n, err := binary.ReadUvarint(c.r)
	if err != nil {
		c.t.Fatal(err)
	}
	body := make([]byte, n)
	if _, err := io.ReadFull(c.r, body); err != nil {
		c.t.Fatal(err)
	}
	if header>>4 != kind {
		c.t.Fatalf("got %s, want %s", packets.PacketNames[header>>4], packets.PacketNames[kind])
	}
	return body
}

func (c *testClient) expectClosed() {
	c.t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.Copy(io.Discard, c.r); err != nil {
		if ne, ok := err.(net.Error); ok && ne.Timeout() {
			c.t.Fatal("the connection is still open")
		}
	}
}

func TestShutdownDoesNotWaitForIdleSocket(t *testing.T) {
	b := startBroker(t, nil)
	idle := b.dial()
	b.connect("alice", 5, packets.Properties{}) // accepted after the idle socket
	b.stop(3 * time.Second)
	idle.expectClosed()
}

// stall connects alice, who subscribes and stops reading, and has bob publish
// until the broker is stuck writing to alice.
func (b *testBroker) stall() {
	b.t.Helper()
	alice := b.connect("alice", 5, packets.Properties{})
	alice.send(packets.Packet{ProtocolVersion: 5, PacketID: 1, FixedHeader: packets.FixedHeader{Qos: 1},
		Filters: packets.Subscriptions{{Filter: "a/#"}}}, packets.Subscribe, (*packets.Packet).SubscribeEncode)
	alice.expect(packets.Suback)

	bob := b.connect("bob", 5, packets.Properties{})
	defer bob.Close()
	payload := make([]byte, 512<<10)
	for range 200 {
		sent, dropped := b.Status().MessagesSent, b.Status().MessagesDropped
		for range 4 {
			bob.publish(5, "a/b", payload, 0, false)
		}
		time.Sleep(50 * time.Millisecond)
		if st := b.Status(); st.MessagesSent == sent && st.MessagesDropped > dropped {
			return
		}
	}
	b.t.Fatal("the subscriber never stalled")
}

func TestShutdownDoesNotWaitForStalledSubscriber(t *testing.T) {
	b := startBroker(t, map[string]string{"MQTT_BROKER_MAX_CLIENT_WRITES_PENDING": "1"})
	b.stall()
	b.stop(3 * time.Second)
}

func TestReloadDisconnectsStalledSubscriber(t *testing.T) {
	b := startBroker(t, map[string]string{"MQTT_BROKER_MAX_CLIENT_WRITES_PENDING": "1"})
	b.stall()

	b.store.deny("sub-alice")
	reloaded := make(chan error, 1)
	go func() {
		_, err := b.ReloadConfig(context.Background())
		reloaded <- err
	}()
	select {
	case err := <-reloaded:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("the reload waits for the stalled client")
	}
	if c, ok := b.Client("alice"); ok && c.Connected {
		t.Error("the denied client is still connected")
	}
	b.stop(3 * time.Second)
}

func TestSessionExpiryInDisconnectIsCapped(t *testing.T) {
	b := startBroker(t, map[string]string{"MQTT_BROKER_MAX_SESSION_EXPIRY": "60"})
	c := b.connect("alice", 5, packets.Properties{SessionExpiryInterval: 30, SessionExpiryIntervalFlag: true})
	c.send(packets.Packet{ProtocolVersion: 5, Properties: packets.Properties{
		SessionExpiryInterval: 4294967295, SessionExpiryIntervalFlag: true,
	}}, packets.Disconnect, (*packets.Packet).DisconnectEncode)
	c.expectClosed()

	cl, ok := b.server.Clients.Get("alice")
	if !ok {
		t.Fatal("the session is gone")
	}
	waitFor(t, "the client to be closed", cl.Closed)
	if got := cl.Properties.Props.SessionExpiryInterval; got != 60 {
		t.Errorf("session expiry = %d, want 60", got)
	}
	b.stop(3 * time.Second)
}

func TestLogsHaveNoPayloadsOrTokens(t *testing.T) {
	const payload = "a private payload"
	b := startBroker(t, nil)

	refused := b.connect("alice", 4, packets.Properties{})
	refused.publish(4, "denied/topic", []byte(payload), 1, false)
	refused.expectClosed() // MQTT 3 can't refuse a QoS 1 publish

	repeated := b.connect("bob", 4, packets.Properties{})
	token := b.kc.Token("bob", "r")
	repeated.sendConnect("bob", token, 4, packets.Properties{})
	repeated.expectClosed()

	unknownRole := b.kc.Token("bob", "other")
	rejected := b.dial()
	rejected.sendConnect("bob", unknownRole, 5, packets.Properties{})
	rejected.expectClosed()

	authData := b.connect("carol", 5, packets.Properties{})
	authData.send(packets.Packet{ProtocolVersion: 5, ReasonCode: packets.CodeReAuthenticate.Code, Properties: packets.Properties{
		AuthenticationMethod: "jwt", AuthenticationData: []byte(token),
	}}, packets.Auth, (*packets.Packet).AuthEncode)
	authData.expectClosed()
	b.stop(3 * time.Second)

	logs := b.logs.String()
	for _, want := range []string{
		`"pk":{"type":"Publish","topic":"denied/topic","packet_id":7,"payload_bytes":17}`,
		`"pk":{"type":"Connect"`,
		`"pk":{"type":"Auth"`,
		`"reason":"jwt_unknown_role"`,
	} {
		if !strings.Contains(logs, want) {
			t.Errorf("the log doesn't have %s", want)
		}
	}
	for _, secret := range append(strings.Split(token+"."+unknownRole, "."), payload) {
		if strings.Contains(logs, secret) || strings.Contains(logs, base64.StdEncoding.EncodeToString([]byte(secret))) {
			t.Errorf("the log contains %q", secret)
		}
	}
	if t.Failed() {
		t.Log(logs)
	}
}

func TestRetainedCountLeavesOutSysTopics(t *testing.T) {
	b := startBroker(t, nil)
	check := func(want int64) {
		t.Helper()
		if got := b.Status().RetainedMessages; got != want {
			t.Errorf("status has %d retained messages, want %d", got, want)
		}
		families, err := b.Metrics().Registry.Gather()
		if err != nil {
			t.Fatal(err)
		}
		for _, f := range families {
			if f.GetName() == "mqtt_broker_retained_messages" {
				if got := f.GetMetric()[0].GetGauge().GetValue(); got != float64(want) {
					t.Errorf("retained messages gauge = %v, want %d", got, want)
				}
				return
			}
		}
		t.Error("no retained messages gauge")
	}
	if b.server.Topics.Retained.Len() == 0 {
		t.Fatal("expected retained $SYS topics")
	}
	check(0)

	c := b.connect("alice", 4, packets.Properties{})
	c.publish(4, "a/b", []byte("x"), 1, true)
	c.expect(packets.Puback)
	check(1)
	b.stop(3 * time.Second)
}

func TestWebSocketPortInUseIsAnError(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	addr := ln.Addr().String()
	s := testSettings(t, map[string]string{"MQTT_BROKER_TCP_ADDRESS": "", "MQTT_BROKER_WS_ADDRESS": addr})
	log := slog.New(slog.DiscardHandler)

	if _, err := newBroker(s, &fakeStore{}, log); err == nil || !strings.Contains(err.Error(), addr) {
		t.Errorf("port in use when the broker is built: err = %v", err)
	}

	ln.Close()
	b, err := newBroker(s, &fakeStore{}, log)
	if err != nil {
		t.Fatal(err)
	}
	if ln, err = net.Listen("tcp", addr); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := b.Run(ctx); err == nil || ctx.Err() != nil || b.Ready() {
		t.Errorf("port taken before the broker serves: err = %v, ready = %v", err, b.Ready())
	}
	ln.Close()
}

func TestClientRecord(t *testing.T) {
	b := startBroker(t, map[string]string{"MQTT_BROKER_ALLOW_ANONYMOUS": "true"})
	b.connect("alice", 5, packets.Properties{})
	anon := b.dial()
	anon.send(packets.Packet{ProtocolVersion: 5, Connect: packets.ConnectParams{
		ProtocolName: []byte("MQTT"), ClientIdentifier: "anon", Clean: true,
	}}, packets.Connect, (*packets.Packet).ConnectEncode)
	anon.expect(packets.Connack)

	c, ok := b.Client("alice")
	if !ok || c.AuthMethod != "jwt" || c.Username != "alice" || c.Subject != "sub-alice" ||
		c.TokenExpiresAt == nil || time.Until(*c.TokenExpiresAt) < 59*time.Minute {
		t.Errorf("alice: %+v", c)
	}
	c, _ = b.Client("anon")
	data, err := json.Marshal(c)
	if err != nil {
		t.Fatal(err)
	}
	if c.AuthMethod != "anonymous" || strings.Contains(string(data), "subject") || strings.Contains(string(data), "tokenExpiresAt") {
		t.Errorf("anonymous client: %s", data)
	}
	b.stop(3 * time.Second)
}

func (b *testBroker) metric(name string) float64 {
	b.t.Helper()
	families, err := b.Metrics().Registry.Gather()
	if err != nil {
		b.t.Fatal(err)
	}
	for _, f := range families {
		if f.GetName() != name {
			continue
		}
		m := f.GetMetric()[0]
		return m.GetGauge().GetValue() + m.GetCounter().GetValue()
	}
	return -1
}

func TestRestartWhileKeycloakIsDown(t *testing.T) {
	dir := t.TempDir()
	first := startBroker(t, map[string]string{"MQTT_BROKER_DATA_DIR": dir, "MQTT_BROKER_PERSISTENCE": "retained"})
	first.connect("alice", 5, packets.Properties{}).publish(5, "a/b", []byte("x"), 0, true)
	waitFor(t, "the retained message", func() bool { return first.Status().RetainedMessages == 1 })
	first.stop(5 * time.Second)
	kc := first.kc
	kc.Respond(http.NotFound)

	saved := startBroker(t, map[string]string{
		"MQTT_BROKER_DATA_DIR": dir, "MQTT_BROKER_PERSISTENCE": "retained", "MQTT_BROKER_JWKS_URL": kc.URL,
	})
	saved.kc = kc
	saved.connect("alice", 5, packets.Properties{})
	if n := saved.Status().RetainedMessages; n != 1 {
		t.Errorf("%d retained messages after the restart", n)
	}
	waitFor(t, "the failed refresh", func() bool { return saved.metric("mqtt_broker_jwks_refreshes_total") == 1 })
	if keys, age := saved.metric("mqtt_broker_jwks_keys"), saved.metric("mqtt_broker_jwks_age_seconds"); keys != 1 || age < 0 || age > 60 {
		t.Errorf("metrics: %v keys, age %v", keys, age)
	}
	saved.stop(5 * time.Second)

	// Without a saved copy the broker still runs, and refuses tokens.
	empty := startBroker(t, map[string]string{"MQTT_BROKER_JWKS_URL": kc.URL + "/"})
	c := empty.dial()
	c.sendConnect("alice", kc.Token("alice", "r"), 5, packets.Properties{})
	if body := c.expect(packets.Connack); body[1] != packets.ErrBadUsernameOrPassword.Code {
		t.Errorf("CONNACK code %#x", body[1])
	}
	if !empty.Ready() {
		t.Error("not ready")
	}
	if keys, age := empty.metric("mqtt_broker_jwks_keys"), empty.metric("mqtt_broker_jwks_age_seconds"); keys != 0 || age != -1 {
		t.Errorf("metrics: %v keys, age %v, want no keys and no age", keys, age)
	}
	empty.stop(3 * time.Second)
}

// TestWideAreaPublishIsAuthorized checks that the broker's own access rules know about
// wide-area topics. The topic itself is allowed, but one cell in its area is denied.
func TestWideAreaPublishIsAuthorized(t *testing.T) {
	b := startBroker(t, map[string]string{"MQTT_BROKER_REGIONAL_PREFIXES": "a/geo",
		"MQTT_BROKER_REGIONAL_MIN_PRECISION": "1", "MQTT_BROKER_REGIONAL_MAX_PRECISION": "2"})
	b.store.mu.Lock()
	b.store.rows.Rules = append(b.store.rows.Rules,
		snapshot.RuleRow{RoleID: 1, TopicFilter: "a/geo/d/x/#", Action: "PUBLISH", Permission: "DENY"})
	b.store.mu.Unlock()
	if _, err := b.ReloadConfig(t.Context()); err != nil {
		t.Fatal(err)
	}
	c := b.connect("alice", 5, packets.Properties{})
	for topic, refused := range map[string]bool{"a/geo/d/TIM": true, "a/geo/d/y/TIM": false, "a/geo/q/TIM": false} {
		c.publish(5, topic, []byte("x"), 1, false)
		ack := c.expect(packets.Puback)
		if got := len(ack) > 2 && ack[2] == packets.ErrNotAuthorized.Code; got != refused {
			t.Errorf("%s: PUBACK % x, want refused = %v", topic, ack, refused)
		}
	}
	b.stop(3 * time.Second)
}

// TestInvalidWillIsNotPublished checks that the age limits also cover Wills, which
// Mochi publishes without calling the freshness hook.
func TestInvalidWillIsNotPublished(t *testing.T) {
	b := startBroker(t, map[string]string{"MQTT_BROKER_J2735_MAX_AGE": "BSM=2s"})
	c := b.dial()
	c.send(packets.Packet{ProtocolVersion: 5, Connect: packets.ConnectParams{
		ProtocolName: []byte("MQTT"), ClientIdentifier: "alice", Clean: true,
		PasswordFlag: true, Password: []byte(b.kc.Token("alice", "r")),
		WillFlag: true, WillRetain: true, WillTopic: "a/j2735/BSM", WillPayload: []byte{0, 20, 8, 0},
	}}, packets.Connect, (*packets.Packet).ConnectEncode)
	if body := c.expect(packets.Connack); body[1] != 0 {
		t.Fatalf("CONNACK code %#x", body[1])
	}
	_ = c.Close()
	waitFor(t, "the Will to be rejected", func() bool { _, n := b.Rejections("alice", 1); return n == 1 })
	if messages, _ := b.Retained("a/#", 10, false); len(messages) != 0 {
		t.Errorf("the Will was published: %+v", messages)
	}
	b.stop(3 * time.Second)
}
