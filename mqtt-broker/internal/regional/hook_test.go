package regional

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/hooks/auth"
	"github.com/usdot-fhwa-stol/server/v2/packets"

	brokerauth "github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/auth"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

var discard = slog.New(slog.NewTextHandler(io.Discard, nil))

func newServer(t testing.TB) (*mqtt.Server, *Hook) {
	t.Helper()
	s := mqtt.New(&mqtt.Options{Logger: discard, InlineClient: true})
	return s, addHooks(t, s, new(auth.AllowHook), nil)
}

// addHooks installs an access control hook and the regional hook.
func addHooks(t testing.TB, s *mqtt.Server, access mqtt.Hook, metrics Metrics) *Hook {
	t.Helper()
	return addHooksFor(t, s, access, metrics, layout)
}

func addHooksFor(t testing.TB, s *mqtt.Server, access mqtt.Hook, metrics Metrics, l Layout) *Hook {
	t.Helper()
	if err := s.AddHook(access, nil); err != nil {
		t.Fatal(err)
	}
	h := NewHook(s, l, metrics, discard)
	if err := s.AddHook(h, nil); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return h
}

// testClient is a minimal MQTT client on an in-memory connection.
type testClient struct {
	t       *testing.T
	conn    net.Conn
	version byte
	qos     byte // of subscriptions
	msgs    chan packets.Packet
	acks    chan packets.Packet
	nextID  uint16
}

func dial(t *testing.T, s *mqtt.Server, id string) *testClient {
	return connectClient(t, s, id, true)
}

func connectClient(t *testing.T, s *mqtt.Server, id string, clean bool) *testClient {
	t.Helper()
	return connectWith(t, s, packets.Packet{ProtocolVersion: 4, Connect: packets.ConnectParams{Clean: clean, ClientIdentifier: id}})
}

// connectWith connects with the version, properties and parameters in pk.
func connectWith(t *testing.T, s *mqtt.Server, pk packets.Packet) *testClient {
	t.Helper()
	c, ack := tryConnect(t, s, pk)
	if ack.FixedHeader.Type != packets.Connack || ack.ReasonCode != 0 {
		t.Fatalf("connect %s: %+v", pk.Connect.ClientIdentifier, ack)
	}
	return c
}

// tryConnect sends a CONNECT and returns the client and the CONNACK.
func tryConnect(t *testing.T, s *mqtt.Server, pk packets.Packet) (*testClient, packets.Packet) {
	t.Helper()
	a, b := net.Pipe()
	go func() { _ = s.EstablishConnection("test", b) }()
	c := &testClient{t: t, conn: a, version: pk.ProtocolVersion, msgs: make(chan packets.Packet, 4096), acks: make(chan packets.Packet, 16)}
	go c.read()
	t.Cleanup(func() { _ = a.Close() })
	pk.FixedHeader.Type = packets.Connect
	pk.Connect.ProtocolName, pk.Connect.Keepalive = []byte("MQTT"), 60
	c.send(pk)
	return c, c.ack()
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
	case packets.Publish:
		err = pk.PublishEncode(&buf)
	case packets.Puback:
		err = pk.PubackEncode(&buf)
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
		pk := packets.Packet{FixedHeader: fh, ProtocolVersion: c.version}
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
			_ = pk.UnsubackDecode(body)
			c.acks <- pk
		case packets.Puback:
			_ = pk.PubackDecode(body)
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

// subscribe sends one SUBSCRIBE with all the filters.
func (c *testClient) subscribe(filters ...string) {
	c.t.Helper()
	c.subscribeWith(packets.Properties{}, filters...)
}

func (c *testClient) subscribeWith(props packets.Properties, filters ...string) {
	c.t.Helper()
	c.nextID++
	pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Subscribe, Qos: 1}, PacketID: c.nextID, ProtocolVersion: c.version, Properties: props}
	for _, f := range filters {
		pk.Filters = append(pk.Filters, packets.Subscription{Filter: f, Qos: c.qos})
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
func (c *testClient) unsubscribe(filters ...string) packets.Packet {
	c.t.Helper()
	c.nextID++
	pk := packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Unsubscribe, Qos: 1}, PacketID: c.nextID, ProtocolVersion: c.version}
	for _, f := range filters {
		pk.Filters = append(pk.Filters, packets.Subscription{Filter: f})
	}
	c.send(pk)
	return c.ack()
}

// publish sends a publish at QoS 1 and returns the reason code of its PUBACK.
func (c *testClient) publish(name, payload string) byte {
	c.t.Helper()
	c.nextID++
	c.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 1}, PacketID: c.nextID,
		ProtocolVersion: c.version, TopicName: name, Payload: []byte(payload)})
	return c.ack().ReasonCode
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

func publish(t *testing.T, s *mqtt.Server, topic, payload string, retain bool) {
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

	tim := area + "Software/Application/v/j2735/TIM"
	publish(t, s, tim, "tim", false)
	for _, c := range []*testClient{gridClient, cell, wildcard, monitor} {
		c.expect(tim)
	}
	outside.expect()
	otherType.expect()

	// A level-7 area reaches cells and level-7 subscribers inside it only.
	tim7 := area + "x/Software/Application/v/j2735/TIM"
	publish(t, s, tim7, "tim", false)
	gridClient.expect(tim7)
	cell.expect(tim7)
	wildcard.expect(tim7)
	outside.expect()

	tim7other := area + "q/Software/Application/v/j2735/TIM"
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
	tim := area + "TIM"
	publish(t, s, tim, "tim", true)
	for _, filter := range []string{"+/y/#", "#", "x/#", "+/TIM", "+/+/TIM", "TIM"} {
		car := dial(t, s, filter)
		car.subscribe(area + filter)
		car.expect(tim)
	}
}

func TestRetainedWideAreaMessages(t *testing.T) {
	s, _ := newServer(t)
	tim := area + "Software/Application/v/j2735/TIM/1"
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
	tim7 := area + "x/Software/Application/v/j2735/TIM/2"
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
	h.subs.each(func(subscription) { n++ }, areaKey{"region/v1", 6, "/d/n/h/1/d/p"})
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
	h := NewHook(nil, layout, nil, discard)
	cl := &mqtt.Client{ID: "c"}
	pk := packets.Packet{TopicName: area + "X/y/App/TIM"}

	cl.Properties.ProtocolVersion = 5
	pk.FixedHeader.Qos = 1
	if _, err := h.OnPublish(cl, pk); !errors.Is(err, packets.ErrTopicNameInvalid) {
		t.Errorf("MQTT 5 QoS 1: got %v, want topic name invalid", err)
	}
	cl.Properties.ProtocolVersion = 4
	if _, err := h.OnPublish(cl, pk); !errors.Is(err, packets.CodeSuccessIgnore) {
		t.Errorf("MQTT 3.1.1: got %v, want the publish ignored", err)
	}
	pk.TopicName = area + "x/y/App/TIM"
	if _, err := h.OnPublish(cl, pk); err != nil {
		t.Errorf("valid topic refused: %v", err)
	}
}

func TestInvalidWideAreaPublishIsNotDelivered(t *testing.T) {
	s, _ := newServer(t)
	c := dial(t, s, "c")
	c.subscribe(pfx + "#")
	publish(t, s, area+"X/y/App/TIM", "bad", false)
	c.expect()
}

func TestOtherPrecisions(t *testing.T) {
	s := mqtt.New(&mqtt.Options{Logger: discard, InlineClient: true})
	addHooksFor(t, s, new(auth.AllowHook), nil, Layout{Prefixes: []string{"r"}, MinPrecision: 2, MaxPrecision: 5})
	live, old := "r/d/n/TIM/live", "r/d/n/h/TIM/old"
	publish(t, s, old, "tim", true)
	for filter, want := range map[string][]string{
		"r/d/n/h/1/d/#":       {old, live}, // a cell
		"r/d/n/h/1/#":         {old, live},
		"r/d/n/h/#":           {old, live},
		"r/+/n/h/1/+/TIM/+":   {old, live}, // '+' inside and after the area's levels
		"r/+/+/+/+/+/TIM/#":   {old, live},
		"+/d/n/+/1/d/TIM/old": {old},
		"r/d/n/+/+/live":      {live},
		"r/d/n/q/#":           {live}, // inside the level-2 area only
		"r/d/q/#":             nil,
		"r/d/n/h/1/d/p/#":     nil, // deeper than a cell
		"r/d/n/h/1/D/#":       nil,
		"r/d/n/h/1/MAP/#":     nil,
	} {
		c := dial(t, s, filter)
		c.subscribe(filter)
		publish(t, s, live, "tim", false)
		got := c.received()
		slices.Sort(got) // the two may arrive in either order
		slices.Sort(want)
		if !slices.Equal(got, want) {
			t.Errorf("%s: received %q, want %q", filter, got, want)
		}
	}
	c := dial(t, s, "all")
	c.subscribe("r/#", "r/d/n/h/1/d/#")
	c.expect(old)
	publish(t, s, "r/d/TIM", "below the minimum precision", false)
	publish(t, s, "r/d/n/h/1/d/p/TIM", "deeper than a cell", false)
	c.expect()
}

func TestSharedSubscriptionsAreNotExpanded(t *testing.T) {
	s, _ := newServer(t)
	cell, whole := dial(t, s, "cell"), dial(t, s, "whole")
	cell.subscribe("$share/g/" + area + "x/#")
	whole.subscribe("$share/g/" + area + "#")
	publish(t, s, area+"TIM", "tim", false)
	cell.expect()
	whole.expect(area + "TIM")
}

func TestEmptyRetainedPublishClearsWideTopic(t *testing.T) {
	s, h := newServer(t)
	tim := area + "TIM"
	publish(t, s, tim, "tim", true)
	car := dial(t, s, "car")
	car.subscribe(area + "x/y/#")
	car.expect(tim)
	publish(t, s, tim, "", true) // subscribers of the cells learn of it too
	car.expect(tim)
	if n := len(h.retained.byArea); n != 0 {
		t.Errorf("%d areas still have retained messages", n)
	}
	car.subscribe(area + "x/z/#")
	car.expect()

	// A clear for an invalid topic is refused like any other publish.
	if err := h.layout.ValidatePublish(area + "X/TIM"); err == nil {
		t.Error("an invalid topic was accepted")
	}
}

func TestRetainedMessagesOfOtherAreasAreNotSent(t *testing.T) {
	s, _ := newServer(t)
	for _, name := range []string{"z/TIM", "x/z/TIM", "x/MAP", "MAP"} {
		publish(t, s, area+name, "x", true)
	}
	publish(t, s, area+"x/TIM", "tim", true)
	c := dial(t, s, "c")
	c.subscribe(area + "x/y/TIM/#")
	c.expect(area + "x/TIM")
}

// Messages restored from storage are found by the first client, even before
// Mochi calls OnStarted.
func TestRestoredRetainedMessages(t *testing.T) {
	s := mqtt.New(&mqtt.Options{Logger: discard, InlineClient: true})
	tim := area + "TIM"
	s.Topics.RetainMessage(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Retain: true},
		TopicName: tim, Payload: []byte("tim"), Created: time.Now().Unix()})
	addHooks(t, s, new(auth.AllowHook), nil)
	c := dial(t, s, "c")
	c.subscribe(area + "x/y/#")
	c.expect(tim)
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
		a6 := pfx + "d/n/h/1/" + string(topic.GeohashAlphabet[i%8]) + "/" + string(topic.GeohashAlphabet[(i/8)%8]) + "/"
		pk := packets.Packet{}
		for j := 0; j < 9; j++ {
			sub := packets.Subscription{Filter: a6 + string(topic.GeohashAlphabet[(i+j)%32]) + "/+/#"}
			s.Topics.Subscribe(cl.ID, sub)
			cl.State.Subscriptions.Add(sub.Filter, sub)
			pk.Filters = append(pk.Filters, sub)
		}
		h.OnSubscribed(cl, pk, make([]byte, len(pk.Filters)))
	}
	pk := packets.Packet{TopicName: pfx + "d/n/h/1/0/0/Software/Application/v/j2735/TIM"}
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
	tim := area + "TIM"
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
		PacketID: 1, TopicName: area + "X/y/TIM", Payload: []byte("test")}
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

func TestWideDeliveryCarriesSubscriptionIdentifiers(t *testing.T) {
	s, _ := newServer(t)
	c := connectWith(t, s, packets.Packet{ProtocolVersion: 5, Connect: packets.ConnectParams{Clean: true, ClientIdentifier: "c"}})
	var want []int
	for i, filter := range []string{area + "x/y/#", area + "x/+/#"} {
		want = append(want, 7+i)
		c.subscribeWith(packets.Properties{SubscriptionIdentifier: want[i:]}, filter)
		publish(t, s, area+"TIM", "tim", false)
		select {
		case pk := <-c.msgs:
			if got := pk.Properties.SubscriptionIdentifier; !slices.Equal(got, want) {
				t.Errorf("subscription identifiers %v, want %v", got, want)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("not delivered")
		}
	}
}

func TestRetainedMessageIsNewAgainAfterChange(t *testing.T) {
	tim := area + "TIM/1"
	withExpiry := func(t *testing.T, s *mqtt.Server, seconds uint32) {
		cl, _ := s.Clients.Get(mqtt.InlineClientId)
		err := s.InjectPacket(cl, packets.Packet{ProtocolVersion: 5, FixedHeader: packets.FixedHeader{Type: packets.Publish, Retain: true},
			TopicName: tim, Payload: []byte("A"), Properties: packets.Properties{MessageExpiryInterval: seconds}})
		if err != nil {
			t.Fatal(err)
		}
	}
	for _, c := range []struct {
		name         string
		subscribed   func(*testing.T, *mqtt.Server) // changes the client still receives
		unsubscribed func(*testing.T, *mqtt.Server) // changes it misses
		want         []string
	}{
		{"unchanged", nil, func(t *testing.T, s *mqtt.Server) { publish(t, s, tim, "A", true) }, nil},
		{"reverted", func(t *testing.T, s *mqtt.Server) { publish(t, s, tim, "B", true) },
			func(t *testing.T, s *mqtt.Server) { publish(t, s, tim, "A", true) }, []string{tim}},
		{"cleared and published again", func(t *testing.T, s *mqtt.Server) { publish(t, s, tim, "", true) },
			func(t *testing.T, s *mqtt.Server) { publish(t, s, tim, "A", true) }, []string{tim}},
		{"clear missed", nil, func(t *testing.T, s *mqtt.Server) {
			publish(t, s, tim, "", true)
			publish(t, s, tim, "A", true)
		}, []string{tim}},
		{"expired or deleted through the admin API", nil, func(t *testing.T, s *mqtt.Server) {
			s.DeleteRetained(tim, nil)
			publish(t, s, tim, "A", true)
		}, []string{tim}},
		{"later expiry", func(t *testing.T, s *mqtt.Server) { withExpiry(t, s, 60) },
			func(t *testing.T, s *mqtt.Server) { withExpiry(t, s, 120) }, []string{tim}},
	} {
		t.Run(c.name, func(t *testing.T) {
			s, _ := newServer(t)
			publish(t, s, tim, "A", true)
			car := dial(t, s, "car")
			car.subscribe(area + "x/+/#")
			car.expect(tim)
			if c.subscribed != nil {
				c.subscribed(t, s)
				car.expect(tim)
			}
			car.unsubscribe(area + "x/+/#")
			c.unsubscribed(t, s)
			car.subscribe(area + "y/+/#")
			car.expect(c.want...)
		})
	}
}

func TestRefusedUnsubscribeKeepsWideDelivery(t *testing.T) {
	s, _ := newServer(t)
	c := connectWith(t, s, packets.Packet{ProtocolVersion: 5, Connect: packets.ConnectParams{Clean: true, ClientIdentifier: "c"}})
	c.subscribe(area + "x/y/#")
	// The UNSUBSCRIBE reuses the packet ID of a QoS 2 publish that still waits for its PUBREL.
	c.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Publish, Qos: 2}, PacketID: c.nextID + 1,
		ProtocolVersion: 5, TopicName: "other", Payload: []byte("x")})
	if ack := c.unsubscribe(area + "x/y/#"); !bytes.Equal(ack.ReasonCodes, []byte{packets.ErrPacketIdentifierInUse.Code}) {
		t.Fatalf("UNSUBACK %v, want packet identifier in use", ack.ReasonCodes)
	}
	publish(t, s, area+"TIM", "tim", false)
	c.expect(area + "TIM")
}

func TestFailedConnectsLeaveNoHistory(t *testing.T) {
	s, h := newServer(t)
	for i := 0; i < 20; i++ {
		a, b := net.Pipe()
		done := make(chan struct{})
		go func() {
			defer close(done)
			_ = s.EstablishConnection("test", b)
		}()
		c := &testClient{t: t, conn: a}
		c.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Connect}, ProtocolVersion: 4,
			Connect: packets.ConnectParams{ProtocolName: []byte("MQTT"), ClientIdentifier: "car", Keepalive: 60}})
		_ = a.Close() // before reading the CONNACK
		<-done
	}
	n := 0
	h.sent.Range(func(any, any) bool { n++; return true })
	if n != 0 {
		t.Errorf("%d delivery histories left, want none", n)
	}
}

func TestReceiveMaximumDoesNotRepeatRetainedMessages(t *testing.T) {
	s, _ := newServer(t)
	want := []string{area + "TIM/1", area + "TIM/2", area + "TIM/3"}
	for _, topic := range want {
		if err := s.Publish(topic, []byte("tim"), true, 1); err != nil {
			t.Fatal(err)
		}
	}
	car := connectWith(t, s, packets.Packet{ProtocolVersion: 5, Properties: packets.Properties{ReceiveMaximum: 2},
		Connect: packets.ConnectParams{Clean: true, ClientIdentifier: "car"}})
	car.qos = 1
	car.subscribe(grid("#")...)
	var got []string
	for {
		select {
		case pk := <-car.msgs:
			got = append(got, pk.TopicName)
			car.send(packets.Packet{FixedHeader: packets.FixedHeader{Type: packets.Puback}, ProtocolVersion: 5, PacketID: pk.PacketID})
			continue
		case <-time.After(200 * time.Millisecond):
		}
		break
	}
	slices.Sort(got)
	if !slices.Equal(got, want) {
		t.Errorf("received %q, want each message once", got)
	}
}

func TestDroppedPublishIsNotCountedAsSent(t *testing.T) {
	s, h := newServer(t)
	tim := area + "TIM"
	publish(t, s, tim, "tim", true)
	cl := s.NewClient(nil, "test", "car", false)
	h.OnSessionEstablish(cl, packets.Packet{})
	pk, _ := s.Topics.Retained.Get(tim)
	sub := packets.Subscription{Filter: area + "x/+/#", Qos: 1}

	h.OnQosPublish(cl, pk, 0, 0) // queued behind the client's Receive Maximum
	if out := h.OnSelectRetained(cl, sub, nil); len(out) != 0 {
		t.Errorf("a queued message was selected again: %v", out)
	}
	h.OnQosDropped(cl, pk)
	if out := h.OnSelectRetained(cl, sub, nil); len(out) != 1 {
		t.Errorf("after the drop: %d messages selected, want 1", len(out))
	}
}

type rejections struct {
	noMetrics
	n int
}

func (r *rejections) RegionalRejected() { r.n++ }

func TestInvalidRegionalWillIsRefused(t *testing.T) {
	s := mqtt.New(&mqtt.Options{Logger: discard})
	m := &rejections{}
	addHooks(t, s, new(auth.AllowHook), m)
	for version, want := range map[byte]packets.Code{5: packets.ErrTopicNameInvalid, 4: packets.Err3NotAuthorized} {
		_, ack := tryConnect(t, s, packets.Packet{ProtocolVersion: version, Connect: packets.ConnectParams{
			Clean: true, ClientIdentifier: "c", WillFlag: true, WillTopic: pfx + "d/n/h/1/status", WillPayload: []byte("offline")}})
		if ack.ReasonCode != want.Code {
			t.Errorf("MQTT version %d: CONNACK 0x%x, want 0x%x", version, ack.ReasonCode, want.Code)
		}
	}
	if m.n != 2 {
		t.Errorf("counted %d rejections, want 2", m.n)
	}
}

func TestWildcardInPrefix(t *testing.T) {
	s, _ := newServer(t)
	tim, other := area+"TIM", "region2/v1/d/n/h/1/d/p/TIM"
	publish(t, s, tim, "tim", true)
	publish(t, s, other, "tim", true) // not under a regional prefix
	c := dial(t, s, "c")
	c.subscribe("+/v1/d/n/h/1/d/p/x/+/#")
	c.expect(tim)
	publish(t, s, tim, "tim 2", true)
	c.expect(tim)
}

// nameTokens accepts any token as the name of a user with the role of that name.
type nameTokens struct{}

func (nameTokens) Validate(token string) (kcauth.Identity, error) {
	return kcauth.Identity{Subject: token, Username: token, Roles: []string{token}, ExpiresAt: time.Now().Add(time.Hour)}, nil
}

// TestAccessRules checks wide-area publishes, live delivery and retained
// delivery with the broker's own auth hook.
func TestAccessRules(t *testing.T) {
	rows := snapshot.Rows{}
	addRole := func(name string, rules ...snapshot.RuleRow) {
		id := int64(len(rows.Roles) + 1)
		rows.Roles = append(rows.Roles, snapshot.RoleRow{ID: id, Name: name})
		for _, r := range rules {
			r.RoleID = id
			rows.Rules = append(rows.Rules, r)
		}
	}
	allow := func(action, filter string) snapshot.RuleRow {
		return snapshot.RuleRow{TopicFilter: filter, Action: action, Permission: "ALLOW"}
	}
	deny := func(action, filter string) snapshot.RuleRow {
		return snapshot.RuleRow{TopicFilter: filter, Action: action, Permission: "DENY"}
	}
	denyChildren := func(except string) (rules []snapshot.RuleRow) {
		for _, ch := range strings.ReplaceAll(topic.GeohashAlphabet, except, "") {
			rules = append(rules, deny("SUBSCRIBE", area+string(ch)+"/#"))
		}
		return rules
	}
	cell := area + "x/+/#"
	readers := []struct {
		name, filter string
		rules        []snapshot.RuleRow
		want         bool
	}{
		{"reads-all", cell, []snapshot.RuleRow{allow("SUBSCRIBE", pfx+"#")}, true},
		{"reads-its-cells", cell, []snapshot.RuleRow{allow("SUBSCRIBE", cell)}, true},
		{"reads-wide-topic", area + "TIM/#", []snapshot.RuleRow{allow("SUBSCRIBE", area+"TIM/#")}, true},
		{"reads-other-cells", pfx + "d/n/h/1/d/q/x/#", []snapshot.RuleRow{allow("SUBSCRIBE", pfx+"d/n/h/1/d/q/#")}, false},
		{"denied-one-cell", cell, []snapshot.RuleRow{allow("SUBSCRIBE", pfx+"#"), deny("SUBSCRIBE", area+"x/y/#")}, true},
		{"denied-its-cells", cell, []snapshot.RuleRow{allow("SUBSCRIBE", cell), deny("SUBSCRIBE", area+"x/+/TIM/#")}, false},
		{"denied-wide-topic", cell, []snapshot.RuleRow{allow("SUBSCRIBE", pfx+"#"), deny("SUBSCRIBE", area+"TIM/#")}, false},
		{"denied-every-cell", area + "+/+/#", append(denyChildren(""), allow("SUBSCRIBE", pfx+"#")), false},
		{"denied-all-but-one", area + "+/+/#", append(denyChildren("x"), allow("SUBSCRIBE", pfx+"#")), true},
	}
	for _, r := range readers {
		addRole(r.name, r.rules...)
	}
	addRole("publishes-all", allow("PUBLISH", pfx+"#"))
	addRole("publishes-cells", allow("PUBLISH", area+"+/y/#"))
	addRole("denied-publish", allow("PUBLISH", pfx+"#"), deny("PUBLISH", area+"x/#"))
	snap, err := snapshot.Build(rows, 1, discard)
	if err != nil {
		t.Fatal(err)
	}

	s := mqtt.New(&mqtt.Options{Logger: discard, InlineClient: true})
	addHooks(t, s, brokerauth.NewHook(s, func() *snapshot.Snapshot { return snap }, nameTokens{},
		brokerauth.Options{WideArea: layout.WideArea}, nil, discard), nil)
	login := func(name, will string) packets.Packet {
		return packets.Packet{ProtocolVersion: 5, Connect: packets.ConnectParams{Clean: true, ClientIdentifier: name,
			UsernameFlag: true, Username: []byte(name), PasswordFlag: true, Password: []byte(name),
			WillFlag: will != "", WillTopic: will, WillPayload: []byte("offline")}}
	}

	tim, retained := area+"TIM", area+"TIM/1"
	publish(t, s, retained, "tim", true)
	var clients []*testClient
	for _, r := range readers {
		c := connectWith(t, s, login(r.name, ""))
		clients = append(clients, c)
		c.subscribe(r.filter)
		if got := len(c.received()) == 1; got != r.want {
			t.Errorf("%s: retained message delivered = %v, want %v", r.name, got, r.want)
		}
	}
	if code := connectWith(t, s, login("publishes-all", "")).publish(tim, "tim"); code >= packets.ErrUnspecifiedError.Code {
		t.Errorf("publishes-all: refused with 0x%x", code)
	}
	for i, r := range readers {
		if got := len(clients[i].received()) == 1; got != r.want {
			t.Errorf("%s: live message delivered = %v, want %v", r.name, got, r.want)
		}
	}

	for _, name := range []string{"publishes-cells", "denied-publish"} {
		c := connectWith(t, s, login(name, ""))
		if code := c.publish(tim, "tim"); code != packets.ErrNotAuthorized.Code {
			t.Errorf("%s: wide-area publish got 0x%x, want not authorized", name, code)
		}
		// The rule for the cells, area + "+/y/#", also matches this wide-area topic.
		if code := c.publish(area+"App/y/TIM", "tim"); code != packets.ErrNotAuthorized.Code {
			t.Errorf("%s: wide-area publish through '+' got 0x%x, want not authorized", name, code)
		}
		if code := c.publish(area+"z/y/TIM", "tim"); code >= packets.ErrUnspecifiedError.Code {
			t.Errorf("%s: publish to an allowed cell got 0x%x", name, code)
		}
		if _, ack := tryConnect(t, s, login(name, tim)); ack.ReasonCode == 0 {
			t.Errorf("%s: a wide-area Will was accepted", name)
		}
	}
	for i, r := range readers {
		if got := clients[i].received(); len(got) != 0 {
			t.Errorf("%s: received %q from refused publishes", r.name, got)
		}
	}
}

func TestRetainedMessageIsSentAgainAfterNonRetained(t *testing.T) {
	tim := area + "TIM"
	for name, filter := range map[string]string{
		"direct": area + "w/+/#",
		"shared": "$share/group/" + area + "#",
	} {
		t.Run(name, func(t *testing.T) {
			s, _ := newServer(t)
			publish(t, s, tim, "retained", true)
			car := dial(t, s, "car")
			car.subscribe(area + "w/+/#")
			car.expect(tim)
			car.unsubscribe(area + "w/+/#")
			car.subscribe(filter)
			car.expect()

			publish(t, s, tim, "live", false)
			car.expect(tim)
			car.subscribe(area + "4/+/#")
			select {
			case pk := <-car.msgs:
				if string(pk.Payload) != "retained" {
					t.Errorf("got %q, want the retained message", pk.Payload)
				}
			case <-time.After(2 * time.Second):
				t.Error("the retained message was withheld after a non-retained one replaced it")
			}
		})
	}
}

// A retained delivery may be recorded after a concurrent non-retained publish chose
// its subscribers, although the client receives it first.
func TestRetainedDeliveryDuringNonRetainedPublish(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		set := &sentSet{}
		pk := packets.Packet{TopicName: area + "TIM", Payload: []byte("retained")}
		set.replaced(pk.TopicName)
		set.put(pk)
		if set.has(pk) {
			t.Error("a delivery that may precede the non-retained publish was remembered")
		}
		time.Sleep(settleTime)
		set.put(pk)
		if !set.has(pk) {
			t.Error("a later delivery was not remembered")
		}
	})
}
