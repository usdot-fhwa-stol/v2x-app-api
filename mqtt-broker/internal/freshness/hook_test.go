package freshness

import (
	"bytes"
	"errors"
	"io"
	"net"
	"testing"
	"time"

	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"
)

func TestStalePublishAcknowledgments(t *testing.T) {
	s := mqtt.New(nil)
	defer s.Close()
	h := NewHook(Limits{"BSM": 2 * time.Second})
	h.now = func() time.Time { return time.Date(2026, 1, 1, 0, 1, 3, 0, time.UTC) }
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()
	client.SetDeadline(time.Now().Add(3 * time.Second))
	cl := s.NewClient(server, "test", "car", true)
	cl.Properties.ProtocolVersion = 5
	pk := packets.Packet{TopicName: "v1/g32/d/q/c/j/k/20", PacketID: 1, Payload: sample(t, "BSM")}
	for qos, kind := range map[byte]byte{1: packets.Puback, 2: packets.Pubrec} {
		pk.FixedHeader = packets.FixedHeader{Type: packets.Publish, Retain: true, Qos: qos}
		result := make(chan error, 1)
		go func() { result <- s.InjectPacket(cl, pk) }()
		var header [2]byte
		if _, err := io.ReadFull(client, header[:]); err != nil {
			t.Fatal(err)
		}
		body := make([]byte, header[1])
		if _, err := io.ReadFull(client, body); err != nil {
			t.Fatal(err)
		}
		if err := <-result; err != nil {
			t.Fatal(err)
		}
		if header[0] != kind<<4 || len(body) < 3 || body[2] != 0x83 {
			t.Fatalf("QoS %d: unexpected reply %x %x", qos, header, body)
		}
		if _, ok := s.Topics.Retained.Get(pk.TopicName); ok {
			t.Fatal("stale frame retained")
		}
	}
}

func TestPublishRefusal(t *testing.T) {
	s := mqtt.New(nil)
	defer s.Close()
	h := NewHook(Limits{"BSM": 2 * time.Second})
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	cl := s.NewClient(nil, "test", "car", false)
	pk := packets.Packet{TopicName: "v1/g32/d/q/c/j/k/20", Payload: []byte{0, 20, 8, 0}}
	for _, tc := range []struct {
		version, qos byte
		want         packets.Code
	}{
		{5, 1, packets.ErrPayloadFormatInvalid},
		{5, 2, packets.ErrPayloadFormatInvalid},
		{5, 0, packets.CodeSuccessIgnore},
		{4, 1, packets.CodeSuccessIgnore},
	} {
		cl.Properties.ProtocolVersion = tc.version
		pk.FixedHeader.Qos = tc.qos
		if _, err := h.OnPublish(cl, pk); !errors.Is(err, tc.want) {
			t.Errorf("protocol %d QoS %d: got %v, want %v", tc.version, tc.qos, err, tc.want)
		}
	}
}

func TestRefusalPreservesRetainedMessageAndAllowsClear(t *testing.T) {
	s := mqtt.New(&mqtt.Options{InlineClient: true})
	defer s.Close()
	const topic = "v1/g32/d/q/c/j/k/20"
	if err := s.Publish(topic, []byte("previous"), true, 0); err != nil {
		t.Fatal(err)
	}
	if err := s.AddHook(NewHook(Limits{"BSM": 2 * time.Second}), nil); err != nil {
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
	h := NewHook(Limits{"BSM": 2 * time.Second})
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
