package freshness

import (
	"bytes"
	"fmt"
	"io"
	"log/slog"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/hooks/auth"
	"github.com/usdot-fhwa-stol/server/v2/listeners"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

func TestRejectedPublishByVersionAndQos(t *testing.T) {
	const topic = "v1/g32/d/q/c/j/k/20"
	s := mqtt.New(&mqtt.Options{InlineClient: true})
	defer s.Close()
	if err := s.AddHook(new(auth.AllowHook), nil); err != nil {
		t.Fatal(err)
	}
	routed := false
	if err := s.Subscribe(topic, 1, func(*mqtt.Client, packets.Subscription, packets.Packet) { routed = true }); err != nil {
		t.Fatal(err)
	}
	if err := s.Publish(topic, []byte("previous"), true, 0); err != nil {
		t.Fatal(err)
	}
	if !routed {
		t.Fatal("subscriber missed initial publish")
	}

	installAgeLimit(t, s)

	for _, tc := range []rejectionCase{
		{"stale", sample(t, "BSM"), 0x83, "J2735 message age 3.701s exceeds 2s limit"},
		{"invalid_envelope", []byte("001g"), 0x99, "invalid J2735 envelope: malformed hex"},
		{"invalid_frame", []byte{0, 20, 8, 0}, 0x99, "invalid J2735 UPER MessageFrame"},
		{"invalid_timestamp", []byte{0, 20, 1, 0}, 0x99, "invalid J2735 timestamp: malformed UPER at count: truncated bit field"},
		{"type_mismatch", sample(t, "SPAT1"), 0x90, "J2735 message type mismatch: topic expects BSM, frame is SPAT (id=19)"},
	} {
		for _, version := range []byte{5, 4, 3} {
			for qos := byte(0); qos <= 2; qos++ {
				t.Run(fmt.Sprintf("%s/v%d/qos%d", tc.name, version, qos), func(t *testing.T) {
					routed = false
					injectRejected(t, s, tc, version, qos)
					if routed {
						t.Fatal("rejected message was routed")
					}
				})
			}
		}
	}
}

// checkRefusal expects an acknowledgement for QoS 1 and 2. After it, an MQTT 5
// connection must still answer a ping and any other must end.
func checkRefusal(t *testing.T, s *mqtt.Server, client net.Conn, version, qos, code byte, reason string) {
	t.Helper()
	peer := s.NewClient(client, "test", "peer", false)
	peer.Properties.ProtocolVersion = version
	var expected []packets.Packet
	if version != 5 {
		code, reason = 0, ""
	}
	if qos > 0 {
		expected = append(expected, packets.Packet{
			FixedHeader: packets.FixedHeader{Type: []byte{packets.Puback, packets.Pubrec}[qos-1]},
			ReasonCode:  code,
			Properties:  packets.Properties{ReasonString: reason},
		})
	}
	if version == 5 {
		expected = append(expected, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pingresp}})
	}
	for _, want := range expected {
		reply, err := readPacket(peer)
		if err != nil {
			t.Fatal(err)
		}
		if reply.FixedHeader.Type != want.FixedHeader.Type || reply.ReasonCode != want.ReasonCode || reply.Properties.ReasonString != want.Properties.ReasonString {
			t.Fatalf("expected packet type %d, got type %d with %#x %q", want.FixedHeader.Type, reply.FixedHeader.Type, reply.ReasonCode, reply.Properties.ReasonString)
		}
	}
	if version == 5 {
		return
	}
	var header packets.FixedHeader
	if err := peer.ReadFixedHeader(&header); err != io.EOF {
		t.Fatalf("expected connection close, got %v (header %+v)", err, header)
	}
}

func TestRefusalPreservesRetainedMessageAndAllowsClear(t *testing.T) {
	s := mqtt.New(&mqtt.Options{InlineClient: true})
	defer s.Close()
	const topic = "v1/g32/d/q/c/j/k/20"
	if err := s.Publish(topic, []byte("previous"), true, 0); err != nil {
		t.Fatal(err)
	}
	if err := s.AddHook(NewHook(Limits{"BSM": 2 * time.Second}, nil), nil); err != nil {
		t.Fatal(err)
	}
	truncated := []byte{0, 20, 8, 0}
	if err := s.Publish(topic, truncated, true, 0); err != nil {
		t.Fatal(err)
	}
	if pk, ok := s.Topics.Retained.Get(topic); !ok || string(pk.Payload) != "previous" {
		t.Fatal("refused frame replaced the retained message")
	}
	if err := s.Publish(topic, nil, true, 0); err != nil {
		t.Fatal(err)
	}
	if _, ok := s.Topics.Retained.Get(topic); ok {
		t.Fatal("empty retained publish did not clear the message")
	}
	if err := s.Publish("other/topic", truncated, true, 0); err != nil {
		t.Fatal(err)
	}
	if pk, ok := s.Topics.Retained.Get("other/topic"); !ok || !bytes.Equal(pk.Payload, truncated) {
		t.Fatal("unrelated traffic was changed")
	}
}

func TestFreshPublishAcceptedAndRetained(t *testing.T) {
	s := mqtt.New(&mqtt.Options{InlineClient: true})
	defer s.Close()
	h := NewHook(Limits{"BSM": 2 * time.Second}, nil)
	// BSM fixture has secMark 59299ms -> fresh at 00:01:00.500 (1.201s old).
	h.now = func() time.Time { return time.Date(2026, 1, 1, 0, 1, 0, 500000000, time.UTC) }
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	const topic = "v1/g32/d/q/c/j/k/20"
	frame := sample(t, "BSM")
	if err := s.Publish(topic, frame, true, 0); err != nil {
		t.Fatal(err)
	}
	if pk, ok := s.Topics.Retained.Get(topic); !ok || !bytes.Equal(pk.Payload, frame) {
		t.Fatal("fresh frame was not retained")
	}
}

type metricEvent struct{ msgType, reason string }

type fakeMetrics struct{ events []metricEvent }

func (f *fakeMetrics) J2735Rejected(msgType, reason string) {
	f.events = append(f.events, metricEvent{msgType, reason})
}

func TestRejectionMetricsAndRecentHistory(t *testing.T) {
	s := mqtt.New(nil)
	defer s.Close()
	if err := s.AddHook(new(auth.AllowHook), nil); err != nil {
		t.Fatal(err)
	}
	m := &fakeMetrics{}
	h := NewHook(Limits{"BSM": 2 * time.Second}, m)
	now := time.Date(2026, 1, 1, 0, 1, 3, 0, time.UTC)
	h.now = func() time.Time { return now }
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	const topic = "v1/g32/d/q/c/j/k/20"

	for _, tc := range []struct {
		id      string
		user    string
		payload []byte
	}{
		{"c1", "obu-1", sample(t, "BSM")},
		{"c2", "obu-2", []byte{0, 20, 8, 0}},
		{"c3", "obu-3", sample(t, "SPAT1")},
	} {
		now = now.Add(time.Second)
		client, server := net.Pipe()
		defer client.Close()
		defer server.Close()
		client.SetDeadline(time.Now().Add(3 * time.Second))
		cl := s.NewClient(server, "tls", tc.id, false)
		cl.Properties.ProtocolVersion = 5
		cl.Properties.Username = []byte(tc.user)
		cl.State.Inflight.ResetReceiveQuota(10)
		pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish}, TopicName: topic, Payload: tc.payload}
		go func() { _, _ = io.Copy(io.Discard, client) }()
		if err := s.InjectPacket(cl, pk); err != nil {
			t.Fatal(err)
		}
	}

	wantEvents := []metricEvent{{"BSM", "stale"}, {"BSM", "invalid_frame"}, {"BSM", "type_mismatch"}}
	if len(m.events) != len(wantEvents) || m.events[0] != wantEvents[0] || m.events[1] != wantEvents[1] || m.events[2] != wantEvents[2] {
		t.Fatalf("metrics = %+v", m.events)
	}
	all, total := h.RecentRejections("", 10)
	if total != 3 || len(all) != 3 || all[0].ClientID != "c3" || all[0].Reason != "type_mismatch" || all[1].ClientID != "c2" || all[1].Reason != "invalid_frame" || all[2].ClientID != "c1" || all[2].Reason != "stale" {
		t.Fatalf("recent = %+v (total %d)", all, total)
	}
	filtered, fTotal := h.RecentRejections("obu-1", 10)
	if fTotal != 1 || len(filtered) != 1 || filtered[0].ClientID != "c1" || filtered[0].MessageType != "BSM" {
		t.Fatalf("filtered = %+v (total %d)", filtered, fTotal)
	}
	limited, lTotal := h.RecentRejections("", 1)
	if lTotal != 3 || len(limited) != 1 || limited[0].ClientID != "c3" {
		t.Fatalf("limited = %+v (total %d)", limited, lTotal)
	}
}

func injectRejected(t *testing.T, s *mqtt.Server, tc rejectionCase, version, qos byte) {
	t.Helper()
	const topic = "v1/g32/d/q/c/j/k/20"

	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()
	client.SetDeadline(time.Now().Add(3 * time.Second))
	cl := s.NewClient(server, "test", "car", false)
	cl.Properties.ProtocolVersion = version
	cl.State.Inflight.ResetReceiveQuota(10)
	pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Retain: true, Qos: qos}, TopicName: topic, Payload: tc.payload}
	if qos > 0 {
		pk.PacketID = 1
	}
	result := make(chan error, 1)
	go func() {
		err := s.InjectPacket(cl, pk)
		if err == nil && version == 5 {
			err = s.InjectPacket(cl, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pingreq}})
		}
		result <- err
	}()
	checkRefusal(t, s, client, version, qos, tc.code, tc.reason)
	if err := <-result; err != nil {
		t.Fatal(err)
	}
	if retained, ok := s.Topics.Retained.Get(topic); !ok || string(retained.Payload) != "previous" {
		t.Fatal("rejected publish changed retained message")
	}
}

type rejectionCase struct {
	name    string
	payload []byte
	code    byte
	reason  string
}

func TestWillFreshnessAtDispatch(t *testing.T) {
	s := mqtt.New(&mqtt.Options{})
	defer s.Close()
	h := NewHook(Limits{"BSM": 2 * time.Second}, nil)
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	cl := s.NewClient(nil, "test", "car", false)
	now := time.Date(2026, 1, 1, 0, 0, 59, 299000000, time.UTC)
	h.now = func() time.Time { return now }
	w := mqtt.Will{TopicName: "v1/g32/d/q/c/20", Payload: sample(t, "BSM"), Retain: true}
	if !h.CheckWill(cl, w) {
		t.Fatal("fresh Will rejected")
	}
	now = now.Add(3 * time.Second)
	if h.CheckWill(cl, w) {
		t.Fatal("stale Will accepted")
	}
	if history, n := h.RecentRejections("", 1); n != 1 || history[0].Reason != "stale" {
		t.Fatalf("history: %v", history)
	}
	w.Payload = nil
	if !h.CheckWill(cl, w) {
		t.Fatal("retained clear rejected")
	}
}

func installAgeLimit(t *testing.T, s *mqtt.Server) *Hook {
	t.Helper()
	h := NewHook(Limits{"BSM": 2 * time.Second}, nil)
	h.now = func() time.Time { return time.Date(2026, 1, 1, 0, 1, 3, 0, time.UTC) }
	h.closeDelay = 10 * time.Millisecond
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	return h
}

func readPacket(peer *mqtt.Client) (packets.Packet, error) {
	var header packets.FixedHeader
	if err := peer.ReadFixedHeader(&header); err != nil {
		return packets.Packet{}, err
	}
	return peer.ReadPacket(&header)
}

// An MQTT 3 client must not have to send a rejected message again after a reconnect,
// and the messages queued behind it must get through.
func TestRejectedPublishIsSettledBeforeDisconnect(t *testing.T) {
	const topic = "v1/g32/d/q/c/j/k/20"
	stale := sample(t, "BSM")
	for _, version := range []byte{3, 4} {
		t.Run(fmt.Sprintf("v%d", version), func(t *testing.T) {
			s := mqtt.New(&mqtt.Options{InlineClient: true})
			defer s.Close()
			if err := s.AddHook(new(auth.AllowHook), nil); err != nil {
				t.Fatal(err)
			}
			h := NewHook(Limits{"BSM": 2 * time.Second}, nil)
			h.now = func() time.Time { return time.Date(2026, 1, 1, 0, 1, 3, 0, time.UTC) }
			h.closeDelay = 300 * time.Millisecond
			if err := s.AddHook(h, nil); err != nil {
				t.Fatal(err)
			}
			listener := listeners.NewTCP(listeners.Config{ID: "tcp", Address: "127.0.0.1:0"})
			if err := s.AddListener(listener); err != nil {
				t.Fatal(err)
			}
			if err := s.Serve(); err != nil {
				t.Fatal(err)
			}
			routed := make(chan string, 10)
			if err := s.Subscribe("#", 1, func(_ *mqtt.Client, _ packets.Subscription, pk packets.Packet) { routed <- pk.TopicName }); err != nil {
				t.Fatal(err)
			}

			// The client sends everything at once, as it does after a reconnect.
			peer := connect(t, s, listener.Address(), version)
			send(t, peer,
				packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 1}, PacketID: 1, TopicName: topic, Payload: stale},
				packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 2}, PacketID: 2, TopicName: topic, Payload: stale},
				packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 1}, PacketID: 3, TopicName: "later", Payload: []byte("x")})
			want := map[string]bool{"PUBACK 1": true, "PUBREC 2": true, "PUBCOMP 2": true, "PUBACK 3": true}
			for {
				pk, err := readPacket(peer)
				if err != nil {
					break
				}
				delete(want, fmt.Sprint(names[pk.FixedHeader.Type], " ", pk.PacketID))
				if pk.FixedHeader.Type == packets.Pubrec {
					send(t, peer, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pubrel, Qos: 1}, PacketID: 2})
				}
			}
			if len(want) != 0 {
				t.Errorf("missing before the disconnect: %v", want)
			}
			eventually(t, "the closed connection is still tracked", func() bool {
				tracked := false
				h.closing.Range(func(any, any) bool { tracked = true; return false })
				return !tracked
			})
			select {
			case got := <-routed:
				if got != "later" {
					t.Errorf("rejected publish was routed on %s", got)
				}
			case <-time.After(time.Second):
				t.Error("later message was not routed")
			}

			// A client that missed PUBCOMP sends PUBREL again.
			peer = connect(t, s, listener.Address(), version)
			send(t, peer, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pubrel, Qos: 1}, PacketID: 2})
			if pk, err := readPacket(peer); err != nil || pk.FixedHeader.Type != packets.Pubcomp || pk.PacketID != 2 {
				t.Errorf("PUBREL after the reconnect: got %+v, %v", pk, err)
			}
			if len(routed) != 0 {
				t.Errorf("rejected publish was routed on %s", <-routed)
			}
		})
	}
}

var names = map[byte]string{packets.Puback: "PUBACK", packets.Pubrec: "PUBREC", packets.Pubcomp: "PUBCOMP"}

func send(t *testing.T, peer *mqtt.Client, pks ...packets.Packet) {
	t.Helper()
	for _, pk := range pks {
		if err := peer.WritePacket(pk); err != nil {
			t.Fatal(err)
		}
	}
}

func connect(t *testing.T, s *mqtt.Server, address string, version byte) *mqtt.Client {
	t.Helper()
	conn, err := net.Dial("tcp", address)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	peer := s.NewClient(conn, "test", "peer", false)
	peer.Properties.ProtocolVersion = version
	name := "MQTT"
	if version == 3 {
		name = "MQIsdp"
	}
	send(t, peer, packets.Packet{
		FixedHeader: packets.FixedHeader{Type: packets.Connect},
		Connect:     packets.ConnectParams{ProtocolName: []byte(name), ClientIdentifier: "car", Keepalive: 30},
		Properties:  packets.Properties{SessionExpiryInterval: 60, SessionExpiryIntervalFlag: true},
	})
	if pk, err := readPacket(peer); err != nil || pk.FixedHeader.Type != packets.Connack || pk.ReasonCode != 0 {
		t.Fatalf("connect: got %+v, %v", pk, err)
	}
	return peer
}

// eventually fails the test if done doesn't return true within a few seconds.
func eventually(t *testing.T, failure string, done func() bool) {
	t.Helper()
	for deadline := time.Now().Add(3 * time.Second); !done(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal(failure)
		}
	}
}

// A client that has stopped reading must not hold its connection open forever.
func TestStalledClientIsDisconnected(t *testing.T) {
	for version, cause := range map[byte]string{4: "J2735 message age 3.701s exceeds 2s limit", 5: errStalled.Error()} {
		t.Run(fmt.Sprintf("v%d", version), func(t *testing.T) {
			s := mqtt.New(nil)
			defer s.Close()
			if err := s.AddHook(new(auth.AllowHook), nil); err != nil {
				t.Fatal(err)
			}
			installAgeLimit(t, s).writeTimeout = 10 * time.Millisecond
			client, server := net.Pipe() // nothing reads from client, so every write blocks
			defer client.Close()
			cl := s.NewClient(server, "test", "car", false)
			cl.Properties.ProtocolVersion = version
			cl.State.Inflight.ResetReceiveQuota(10)
			pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 1}, PacketID: 1, TopicName: "v1/g32/d/q/c/j/k/20", Payload: sample(t, "BSM")}
			done := make(chan error, 1)
			go func() { done <- s.InjectPacket(cl, pk) }()
			select {
			case <-done:
			case <-time.After(3 * time.Second):
				t.Fatal("the acknowledgement blocked")
			}
			if err := cl.StopCause(); err == nil || err.Error() != cause {
				t.Fatalf("client was disconnected for %v, want %q", err, cause)
			}
		})
	}
}

// The reason string must not cost an MQTT 5 client the acknowledgement.
func TestAcknowledgementFitsMaximumPacketSize(t *testing.T) {
	s := mqtt.New(nil)
	defer s.Close()
	if err := s.AddHook(new(auth.AllowHook), nil); err != nil {
		t.Fatal(err)
	}
	installAgeLimit(t, s)
	for size := uint32(8); size < 60; size++ {
		client, server := net.Pipe()
		client.SetDeadline(time.Now().Add(3 * time.Second))
		cl := s.NewClient(server, "test", "car", false)
		cl.Properties.ProtocolVersion = 5
		cl.Properties.Props.MaximumPacketSize = size
		cl.State.Inflight.ResetReceiveQuota(10)
		pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 1}, PacketID: 1, TopicName: "v1/g32/d/q/c/j/k/20", Payload: sample(t, "BSM")}
		go func() { _ = s.InjectPacket(cl, pk) }()
		peer := s.NewClient(client, "test", "peer", false)
		peer.Properties.ProtocolVersion = 5
		if ack, err := readPacket(peer); err != nil || ack.FixedHeader.Type != packets.Puback || ack.ReasonCode != 0x83 {
			t.Errorf("maximum packet size %d: got %+v, %v", size, ack, err)
		}
		client.Close()
		server.Close()
	}
}

// rejectionCounter counts metric events and, as a log output, rejection log lines.
type rejectionCounter struct{ metric, logged atomic.Int64 }

func (c *rejectionCounter) J2735Rejected(string, string) { c.metric.Add(1) }

func (c *rejectionCounter) Write(p []byte) (int, error) {
	if bytes.Contains(p, []byte("Rejected J2735 message")) {
		c.logged.Add(1)
	}
	return len(p), nil
}

func (c *rejectionCounter) check(t *testing.T, h *Hook, metric, reported int) {
	t.Helper()
	_, history := h.RecentRejections("", 1)
	if m, l := int(c.metric.Load()), int(c.logged.Load()); m != metric || l != reported || history != reported {
		t.Errorf("%d rejections counted, %d logged and %d in the history, want %d, %d and %d", m, l, history, metric, reported, reported)
	}
}

// An MQTT 5 connection survives any number of rejections without losing receive
// quota or packet IDs, and its valid messages still get through.
func TestMQTT5ConnectionSurvivesRejections(t *testing.T) {
	const (
		topic      = "v1/g32/d/q/c/j/k/20"
		rejections = 5000
		quota      = 5 // a leak of this many slots would end the connection
	)
	stale := sample(t, "BSM")
	count := &rejectionCounter{}
	caps := mqtt.NewDefaultServerCapabilities()
	caps.ReceiveMaximum = quota
	s := mqtt.New(&mqtt.Options{InlineClient: true, Capabilities: caps, Logger: slog.New(slog.NewTextHandler(count, nil))})
	defer s.Close()
	if err := s.AddHook(new(auth.AllowHook), nil); err != nil {
		t.Fatal(err)
	}
	h := NewHook(Limits{"BSM": 2 * time.Second}, count)
	var clock atomic.Pointer[time.Time]
	setClock := func(now time.Time) { clock.Store(&now) }
	h.now = func() time.Time { return *clock.Load() }
	old := time.Date(2026, 1, 1, 0, 1, 3, 0, time.UTC) // the sample is 3.701 s old
	setClock(old)
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	listener := listeners.NewTCP(listeners.Config{ID: "tcp", Address: "127.0.0.1:0"})
	if err := s.AddListener(listener); err != nil {
		t.Fatal(err)
	}
	if err := s.Serve(); err != nil {
		t.Fatal(err)
	}
	routed := make(chan string, 100)
	if err := s.Subscribe("v1/#", 1, func(_ *mqtt.Client, _ packets.Subscription, pk packets.Packet) { routed <- pk.TopicName }); err != nil {
		t.Fatal(err)
	}
	peer := connect(t, s, listener.Address(), 5)
	_ = peer.Net.Conn.SetDeadline(time.Now().Add(time.Minute))
	cl, _ := s.Clients.Get("car")

	publish := func(topic string, qos byte, id uint16) {
		send(t, peer, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: qos, Retain: true}, PacketID: id, TopicName: topic, Payload: stale})
	}
	expect := func(packetType byte, id uint16, code byte) {
		t.Helper()
		if pk, err := readPacket(peer); err != nil || pk.FixedHeader.Type != packetType || pk.PacketID != id || pk.ReasonCode != code {
			t.Fatalf("got %+v, %v, want %s %d with %#x", pk, err, names[packetType], id, code)
		}
	}
	// Each batch reuses the packet IDs of the last one. A client may end the QoS 2
	// handshake at the refused PUBREC, but some send PUBREL anyway.
	for i := 0; i < rejections; i += quota {
		publish(topic, 0, 0)
		for id := uint16(1); id <= quota; id++ {
			publish(topic, 1, id)
			publish(topic, 2, id+quota)
		}
		for id := uint16(1); id <= quota; id++ {
			expect(packets.Puback, id, 0x83)
			expect(packets.Pubrec, id+quota, 0x83)
		}
		if i%2 == 0 {
			send(t, peer, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pubrel, Qos: 1}, PacketID: 1 + quota})
			expect(packets.Pubcomp, 1+quota, packets.ErrPacketIdentifierNotFound.Code)
		}
	}
	const total = 2*rejections + rejections/quota
	if n := cl.State.Inflight.Len(); n != 0 {
		t.Errorf("%d messages are still inflight", n)
	}
	if n := atomic.LoadInt64(&s.Info.Inflight); n != 0 {
		t.Errorf("the server counts %d inflight messages", n)
	}
	if len(routed) != 0 {
		t.Errorf("a rejected message was routed on %s", <-routed)
	}
	if _, ok := s.Topics.Retained.Get(topic); ok {
		t.Error("a rejected message was retained")
	}
	count.check(t, h, total, 1)

	// Another topic is reported, the first one isn't, even after a reconnect.
	publish("v1/g32/d/q/c/j/m/20", 1, 1)
	expect(packets.Puback, 1, 0x83)
	count.check(t, h, total+1, 2)

	// The same connection and packet IDs carry valid messages at every QoS.
	setClock(old.Add(-2500 * time.Millisecond))
	publish(topic, 0, 0)
	for range 3 {
		for id := uint16(1); id <= quota; id++ {
			publish(topic, 1, id)
			expect(packets.Puback, id, 0)
			publish(topic, 2, id+quota)
			expect(packets.Pubrec, id+quota, 0)
			send(t, peer, packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Pubrel, Qos: 1}, PacketID: id + quota})
			expect(packets.Pubcomp, id+quota, 0)
		}
	}
	const valid = 1 + 3*2*quota
	eventually(t, "valid messages were not all routed", func() bool { return len(routed) == valid })
	if pk, ok := s.Topics.Retained.Get(topic); !ok || !bytes.Equal(pk.Payload, stale) {
		t.Error("a valid message was not retained")
	}
	if current, _ := s.Clients.Get("car"); current != cl || cl.Closed() {
		t.Fatalf("the connection was closed: %v", cl.StopCause())
	}

	setClock(old)
	peer = connect(t, s, listener.Address(), 5)
	publish(topic, 1, 1)
	expect(packets.Puback, 1, 0x83)
	count.check(t, h, total+2, 2)

	setClock(old.Add(time.Minute))
	publish(topic, 1, 1)
	expect(packets.Puback, 1, 0x83)
	count.check(t, h, total+3, 3)
}

func TestConcurrentRejectionsShareReportLimit(t *testing.T) {
	const workers, repeats, topics = 8, 50, 10
	count := &rejectionCounter{}
	s := mqtt.New(&mqtt.Options{Logger: slog.New(slog.NewTextHandler(count, nil))})
	defer s.Close()
	h := NewHook(Limits{"BSM": 2 * time.Second}, count)
	h.now = func() time.Time { return time.Date(2026, 1, 1, 0, 1, 3, 0, time.UTC) }
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	stale := sample(t, "BSM")
	var wg sync.WaitGroup
	for range workers {
		cl := s.NewClient(nil, "test", "car", false)
		cl.Properties.ProtocolVersion = 5
		wg.Go(func() {
			for i := range repeats * topics {
				topic := fmt.Sprintf("v1/g32/d/q/c/%d/20", i%topics)
				if i%2 == 0 {
					h.CheckWill(cl, mqtt.Will{TopicName: topic, Payload: stale})
				} else {
					_, _ = h.OnPublish(cl, packets.Packet{TopicName: topic, Payload: stale})
				}
				h.RecentRejections("", 10)
			}
		})
	}
	wg.Wait()
	count.check(t, h, workers*repeats*topics, topics)
}
