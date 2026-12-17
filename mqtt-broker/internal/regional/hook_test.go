package regional

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"testing"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/hooks/auth"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

var discard = slog.New(slog.NewTextHandler(io.Discard, nil))

func newServer(t testing.TB) (*mqtt.Server, *Hook) {
	t.Helper()
	s := mqtt.New(&mqtt.Options{Logger: discard, InlineClient: true})
	if err := s.AddHook(new(auth.AllowHook), nil); err != nil {
		t.Fatal(err)
	}
	h := NewHook(s, DefaultLayout(), nil, discard)
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return s, h
}

// testClient is a minimal MQTT 3.1.1 client on an in-memory connection.
type testClient struct {
	t      *testing.T
	conn   net.Conn
	msgs   chan packets.Packet
	acks   chan packets.Packet
	nextID uint16
}

func dial(t *testing.T, s *mqtt.Server, id string) *testClient {
	return connectClient(t, s, id, true)
}

func connectClient(t *testing.T, s *mqtt.Server, id string, clean bool) *testClient {
	t.Helper()
	a, b := net.Pipe()
	go func() { _ = s.EstablishConnection("test", b) }()
	c := &testClient{t: t, conn: a, msgs: make(chan packets.Packet, 4096), acks: make(chan packets.Packet, 16)}
	go c.read()
	t.Cleanup(func() { _ = a.Close() })
	c.send(packets.Packet{
		FixedHeader:     packets.FixedHeader{Type: packets.Connect},
		ProtocolVersion: 4,
		Connect: packets.ConnectParams{
			ProtocolName: []byte("MQTT"), Clean: clean, Keepalive: 60, ClientIdentifier: id,
		},
	})
	if ack := c.ack(); ack.FixedHeader.Type != packets.Connack || ack.ReasonCode != 0 {
		t.Fatalf("connect %s: %+v", id, ack)
	}
	return c
}

func (c *testClient) send(pk packets.Packet) {
	c.t.Helper()
	var buf bytes.Buffer
	var err error
	switch pk.FixedHeader.Type {
	case packets.Connect:
		err = pk.ConnectEncode(&buf)
	case packets.Subscribe:
		err = pk.SubscribeEncode(&buf)
	case packets.Unsubscribe:
		err = pk.UnsubscribeEncode(&buf)
	case packets.Disconnect:
		err = pk.DisconnectEncode(&buf)
	default:
		err = fmt.Errorf("can't send packet type %d", pk.FixedHeader.Type)
	}
	if err == nil {
		_, err = c.conn.Write(buf.Bytes())
	}
	if err != nil {
		c.t.Fatal(err)
	}
}

func (c *testClient) read() {
	r := bufio.NewReader(c.conn)
	for {
		hb, err := r.ReadByte()
		if err != nil {
			return
		}
		var fh packets.FixedHeader
		if err := fh.Decode(hb); err != nil {
			return
		}
		n, _, err := packets.DecodeLength(r)
		if err != nil {
			return
		}
		fh.Remaining = n
		body := make([]byte, n)
		if _, err := io.ReadFull(r, body); err != nil {
			return
		}
		pk := packets.Packet{FixedHeader: fh, ProtocolVersion: 4}
		switch fh.Type {
		case packets.Publish:
			if pk.PublishDecode(body) == nil {
				c.msgs <- pk
			}
		case packets.Connack:
			_ = pk.ConnackDecode(body)
			c.acks <- pk
		case packets.Suback:
			_ = pk.SubackDecode(body)
			c.acks <- pk
		case packets.Unsuback:
			c.acks <- pk
		}
	}
}

func (c *testClient) ack() packets.Packet {
	c.t.Helper()
	select {
	case pk := <-c.acks:
		return pk
	case <-time.After(2 * time.Second):
		c.t.Fatal("no acknowledgement")
		return packets.Packet{}
	}
}

// subscribe sends one SUBSCRIBE with all the filters, at QoS 0.
func (c *testClient) subscribe(filters ...string) {
	c.t.Helper()
	c.nextID++
	pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Subscribe, Qos: 1}, PacketID: c.nextID, ProtocolVersion: 4}
	for _, f := range filters {
		pk.Filters = append(pk.Filters, packets.Subscription{Filter: f})
	}
	c.send(pk)
	ack := c.ack()
	for i, code := range ack.ReasonCodes {
		if code > 2 {
			c.t.Fatalf("subscribe %s refused: 0x%x", filters[i], code)
		}
	}
}

// unsubscribe sends one UNSUBSCRIBE with all the filters.
func (c *testClient) unsubscribe(filters ...string) {
	c.t.Helper()
	c.nextID++
	pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Unsubscribe, Qos: 1}, PacketID: c.nextID, ProtocolVersion: 4}
	for _, f := range filters {
		pk.Filters = append(pk.Filters, packets.Subscription{Filter: f})
	}
	c.send(pk)
	c.ack()
}

// received returns the topics delivered until the client has been quiet for a while.
func (c *testClient) received() []string {
	var topics []string
	for {
		select {
		case pk := <-c.msgs:
			topics = append(topics, pk.TopicName)
		case <-time.After(100 * time.Millisecond):
			return topics
		}
	}
}

func (c *testClient) expect(want ...string) {
	c.t.Helper()
	got := c.received()
	if fmt.Sprint(got) != fmt.Sprint(want) {
		c.t.Errorf("received %q, want %q", got, want)
	}
}

func publish(t *testing.T, s *mqtt.Server, topic string, payload string, retain bool) {
	t.Helper()
	if err := s.Publish(topic, []byte(payload), retain, 0); err != nil {
		t.Fatal(err)
	}
}

// grid returns the filters of a 3x3 block of level-7 cells around "x".
func grid(rest string) []string {
	var out []string
	for _, c := range "wxyz0123r" {
		out = append(out, area+string(c)+"/+/"+rest)
	}
	return out
}

func TestWideAreaPublishReachesEachClientOnce(t *testing.T) {
	s, _ := newServer(t)
	gridClient := dial(t, s, "grid")
	gridClient.subscribe(grid("#")...)
	cell := dial(t, s, "cell")
	cell.subscribe(area + "x/y/#")
	wildcard := dial(t, s, "wildcard")
	wildcard.subscribe(area + "+/+/#")
	monitor := dial(t, s, "monitor")
	monitor.subscribe(pfx+"#", area+"x/y/#") // two matching filters, one copy
	outside := dial(t, s, "outside")
	outside.subscribe(pfx + "d/n/h/1/d/q/x/+/#")
	otherType := dial(t, s, "other-type")
	otherType.subscribe(area + "x/y/+/+/+/+/MAP")

	tim := area + "-/-/Software/Application/v/j2735/TIM"
	publish(t, s, tim, "tim", false)
	for _, c := range []*testClient{gridClient, cell, wildcard, monitor} {
		c.expect(tim)
	}
	outside.expect()
	otherType.expect()

	// A level-7 area reaches cells and level-7 subscribers inside it only.
	tim7 := area + "x/-/Software/Application/v/j2735/TIM"
	publish(t, s, tim7, "tim", false)
	gridClient.expect(tim7)
	cell.expect(tim7)
	wildcard.expect(tim7)
	outside.expect()

	tim7other := area + "q/-/Software/Application/v/j2735/TIM"
	publish(t, s, tim7other, "tim", false)
	gridClient.expect()
	cell.expect()
	wildcard.expect(tim7other)

	// Ordinary cell publishes are unchanged.
	bsm := area + "x/y/Vehicle/PassengerCar/v/j2735/BSM"
	publish(t, s, bsm, "bsm", false)
	gridClient.expect(bsm)
	cell.expect(bsm)
	outside.expect()

	// Unsubscribed cells no longer receive wide-area messages.
	gridClient.unsubscribe(grid("#")...)
	publish(t, s, tim, "tim", false)
	gridClient.expect()
	cell.expect(tim)
}

func TestOverlappingRetainedQueriesDeliverOnce(t *testing.T) {
	s, _ := newServer(t)
	tim := area + "-/-/TIM"
	publish(t, s, tim, "tim", true)
	for _, filter := range []string{"+/y/#", "-/-/#", "x/-/#"} {
		car := dial(t, s, filter)
		car.subscribe(area + filter)
		car.expect(tim)
	}
}

func TestRetainedWideAreaMessages(t *testing.T) {
	s, _ := newServer(t)
	tim := area + "-/-/Software/Application/v/j2735/TIM/1"
	publish(t, s, tim, "tim-1", true)

	// A 3x3 subscription gets the retained message once.
	car := dial(t, s, "car")
	car.subscribe(grid("#")...)
	car.expect(tim)

	// Moving: new cells in the same area don't send it again.
	car.subscribe(area+"4/+/#", area+"5/+/#", area+"6/+/#")
	car.expect()

	// An updated message on the same topic is new.
	publish(t, s, tim, "tim-1-updated", true)
	car.expect(tim)
	car.subscribe(area + "7/+/#")
	car.expect()

	// Reconnecting starts again.
	car.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Disconnect}})
	waitGone(t, s, "car")
	car = dial(t, s, "car")
	car.subscribe(grid("#")...)
	car.expect(tim)

	// A level-8 subscription and a level-7 retained message.
	tim7 := area + "x/-/Software/Application/v/j2735/TIM/2"
	publish(t, s, tim7, "tim-2", true)
	car.expect(tim7) // live delivery through the grid
	cell := dial(t, s, "cell")
	cell.subscribe(area + "x/y/+/+/+/+/TIM/#")
	got := cell.received()
	if len(got) != 2 {
		t.Errorf("level-8 subscriber got %q, want both retained messages", got)
	}

	// Outside the area: nothing.
	outside := dial(t, s, "outside")
	outside.subscribe(pfx + "d/n/h/1/d/q/x/+/#")
	outside.expect()

	// An empty payload deletes the retained message.
	publish(t, s, tim, "", true)
	later := dial(t, s, "later")
	later.subscribe(area + "w/+/#")
	later.expect()
}

// indexed counts the index's candidates for the test area.
func indexed(h *Hook) int {
	n := 0
	h.index.candidates(pfx+"d/n/h/1/d/p", func(string, string) { n++ })
	return n
}

func TestIndexFollowsSessions(t *testing.T) {
	s, h := newServer(t)

	// A clean session leaves the index when its connection ends (Mochi calls
	// OnUnsubscribed).
	car := dial(t, s, "car")
	car.subscribe(grid("#")...)
	if n := indexed(h); n != 9 {
		t.Fatalf("indexed %d filters, want 9", n)
	}
	car.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Disconnect}})
	waitGone(t, s, "car")
	deadline := time.Now().Add(2 * time.Second)
	for indexed(h) != 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if n := indexed(h); n != 0 {
		t.Fatalf("after a clean disconnect: %d filters still indexed", n)
	}

	// An expired persistent session leaves it through OnClientExpired.
	cl := s.NewClient(nil, "test", "persistent", false)
	pk := packets.Packet{}
	for _, f := range grid("#") {
		sub := packets.Subscription{Filter: f}
		cl.State.Subscriptions.Add(f, sub)
		pk.Filters = append(pk.Filters, sub)
	}
	h.OnSubscribed(cl, pk, make([]byte, len(pk.Filters)))
	if n := indexed(h); n != 9 {
		t.Fatalf("indexed %d filters, want 9", n)
	}
	h.OnClientExpired(cl)
	if n := indexed(h); n != 0 {
		t.Fatalf("after expiry: %d filters still indexed", n)
	}
}

func waitGone(t *testing.T, s *mqtt.Server, id string) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if cl, ok := s.Clients.Get(id); !ok || cl.Closed() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("client %s still connected", id)
}

func TestOnPublishRefusesInvalidRegionalTopics(t *testing.T) {
	h := NewHook(nil, DefaultLayout(), nil, discard)
	cl := &mqtt.Client{ID: "c"}
	pk := packets.Packet{TopicName: area + "-/y/S/TIM"}

	cl.Properties.ProtocolVersion = 5
	pk.FixedHeader.Qos = 1
	if _, err := h.OnPublish(cl, pk); !errors.Is(err, packets.ErrTopicNameInvalid) {
		t.Errorf("MQTT 5 QoS 1: got %v, want topic name invalid", err)
	}
	cl.Properties.ProtocolVersion = 4
	if _, err := h.OnPublish(cl, pk); !errors.Is(err, packets.CodeSuccessIgnore) {
		t.Errorf("MQTT 3.1.1: got %v, want the publish ignored", err)
	}
	pk.TopicName = area + "x/y/S/TIM"
	if _, err := h.OnPublish(cl, pk); err != nil {
		t.Errorf("valid topic refused: %v", err)
	}
}

func TestInvalidWideAreaPublishIsNotDelivered(t *testing.T) {
	s, _ := newServer(t)
	c := dial(t, s, "c")
	c.subscribe(pfx + "#")
	publish(t, s, area+"-/y/S/TIM", "bad", false)
	c.expect()
}

// BenchmarkWideAreaSelect measures subscriber selection for one level-6
// wide-area publish with 10,000 clients, each subscribed to a 3x3 block of
// level-7 cells, spread over 64 level-6 areas.
func BenchmarkWideAreaSelect(b *testing.B) {
	s, h := newServer(b)
	const clients = 10_000
	for i := 0; i < clients; i++ {
		cl := s.NewClient(nil, "test", fmt.Sprintf("c%d", i), false)
		s.Clients.Add(cl)
		a6 := pfx + "d/n/h/1/" + string(geohashAlphabet[i%8]) + "/" + string(geohashAlphabet[(i/8)%8]) + "/"
		pk := packets.Packet{}
		for j := 0; j < 9; j++ {
			sub := packets.Subscription{Filter: a6 + string(geohashAlphabet[(i+j)%32]) + "/+/#"}
			s.Topics.Subscribe(cl.ID, sub)
			cl.State.Subscriptions.Add(sub.Filter, sub)
			pk.Filters = append(pk.Filters, sub)
		}
		h.OnSubscribed(cl, pk, make([]byte, len(pk.Filters)))
	}
	pk := packets.Packet{TopicName: pfx + "d/n/h/1/0/0/-/-/Software/Application/v/j2735/TIM"}
	want := 0
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		subs := h.OnSelectSubscribers(s.Topics.Subscribers(pk.TopicName), pk)
		want = len(subs.Subscriptions)
	}
	b.ReportMetric(float64(want), "clients")
	if want != clients/64 && want != clients/64+1 {
		b.Fatalf("selected %d clients, want about %d", want, clients/64)
	}
}

func TestOfflineQoS0DoesNotSuppressRetainedReplay(t *testing.T) {
	s, _ := newServer(t)
	car := connectClient(t, s, "car", false)
	car.subscribe(area + "x/+/#")
	cl, _ := s.Clients.Get("car")
	car.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Disconnect}})
	deadline := time.Now().Add(time.Second)
	for !cl.Closed() && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if !cl.Closed() {
		t.Fatal("persistent client did not disconnect")
	}
	tim := area + "-/-/TIM"
	publish(t, s, tim, "tim-1", true)
	car = connectClient(t, s, "car", false)
	car.subscribe(area + "y/+/#")
	car.expect(tim)
}

func TestQoS2InvalidRegionalTopicReturnsPubrec(t *testing.T) {
	s, _ := newServer(t)
	a, b := net.Pipe()
	defer a.Close()
	go func() { _ = s.EstablishConnection("test", b) }()
	if err := a.SetDeadline(time.Now().Add(2 * time.Second)); err != nil {
		t.Fatal(err)
	}
	c := &testClient{t: t, conn: a}
	c.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Connect}, ProtocolVersion: 5,
		Connect: packets.ConnectParams{ProtocolName: []byte("MQTT"), ClientIdentifier: "car", Clean: true, Keepalive: 60}})
	var response [512]byte
	if _, err := a.Read(response[:]); err != nil || response[0] != packets.Connack<<4 {
		t.Fatal("missing CONNACK", err)
	}
	pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 2}, ProtocolVersion: 5,
		PacketID: 1, TopicName: area + "-/y/TIM", Payload: []byte("test")}
	var buf bytes.Buffer
	if err := pk.PublishEncode(&buf); err != nil {
		t.Fatal(err)
	}
	if _, err := a.Write(buf.Bytes()); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(a, response[:5]); err != nil {
		t.Fatal(err)
	}
	if response[0] != packets.Pubrec<<4 || response[4] != packets.ErrTopicNameInvalid.Code {
		t.Fatalf("expected PUBREC with topic name invalid, got %x", response[:5])
	}
}
