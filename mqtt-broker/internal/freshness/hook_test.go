package freshness

import (
	"bytes"
	"fmt"
	"io"
	"net"
	"testing"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/hooks/auth"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

func TestRejectedPublishDisconnects(t *testing.T) {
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

func checkDisconnect(t *testing.T, s *mqtt.Server, client net.Conn, version, code byte, reason string) {
	t.Helper()
	peer := s.NewClient(client, "test", "peer", false)
	peer.Properties.ProtocolVersion = version
	var header packets.FixedHeader
	if version == 5 {
		if err := peer.ReadFixedHeader(&header); err != nil {
			t.Fatal(err)
		}
		if header.Type != packets.Disconnect {
			t.Fatalf("expected DISCONNECT, got packet type %d", header.Type)
		}
		reply, err := peer.ReadPacket(&header)
		if err != nil {
			t.Fatal(err)
		}
		if reply.ReasonCode != code || reply.Properties.ReasonString != reason {
			t.Fatalf("unexpected DISCONNECT: %#x %q", reply.ReasonCode, reply.Properties.ReasonString)
		}
	}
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
	if err := s.AddHook(NewHook(s, Limits{"BSM": 2 * time.Second}, nil), nil); err != nil {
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
	h := NewHook(s, Limits{"BSM": 2 * time.Second}, nil)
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
	h := NewHook(s, Limits{"BSM": 2 * time.Second}, m)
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
	go func() { result <- s.InjectPacket(cl, pk) }()
	checkDisconnect(t, s, client, version, tc.code, tc.reason)
	if err := <-result; err != nil {
		t.Fatal(err)
	}
	if !cl.Closed() {
		t.Fatal("client was not disconnected")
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
	h := NewHook(s, Limits{"BSM": 2 * time.Second}, nil)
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

func installAgeLimit(t *testing.T, s *mqtt.Server) {
	t.Helper()
	h := NewHook(s, Limits{"BSM": 2 * time.Second}, nil)
	h.now = func() time.Time { return time.Date(2026, 1, 1, 0, 1, 3, 0, time.UTC) }
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}

}
