package regional

import (
	"log/slog"
	"sync"

	"github.com/cespare/xxhash/v2"
	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// sentLimit is how many retained wide-area messages a session remembers
// having received before it starts again from empty.
const sentLimit = 10_000

// Metrics receives wide-area routing events.
type Metrics interface {
	WideAreaPublish(subscribersAdded int)
	RegionalRejected()
	WideAreaRetained(sent, skipped int) // retained wide-area messages sent to, or skipped for, a new subscription
}

type noMetrics struct{}

func (noMetrics) WideAreaPublish(int)       { /* Metrics are optional. */ }
func (noMetrics) RegionalRejected()         { /* Metrics are optional. */ }
func (noMetrics) WideAreaRetained(int, int) { /* Metrics are optional. */ }

// Hook is the Mochi hook that routes wide-area publishes. It needs the Mochi
// patches in third_party/mochi (OnSelectSubscribers for every publish, and
// OnSelectRetained).
type Hook struct {
	mqtt.HookBase

	layout  Layout
	log     *slog.Logger
	metrics Metrics

	server *mqtt.Server
	index  *subIndex
	sent   sync.Map // *mqtt.Client -> *sentSet for this connection
}

// NewHook returns the hook for a layout.
//
// server's clients and retained messages are searched for wide-area
// deliveries.
func NewHook(server *mqtt.Server, layout Layout, metrics Metrics, log *slog.Logger) *Hook {
	if metrics == nil {
		metrics = noMetrics{}
	}
	return &Hook{server: server, layout: layout, log: log, metrics: metrics, index: newSubIndex()}
}

// ID implements mqtt.Hook.
func (h *Hook) ID() string { return "v2x-regional" }

// Provides implements mqtt.Hook.
func (h *Hook) Provides(b byte) bool {
	switch b {
	case mqtt.OnConnect, mqtt.OnStarted, mqtt.OnSubscribed, mqtt.OnUnsubscribed,
		mqtt.OnPublish, mqtt.OnSelectSubscribers, mqtt.OnSelectRetained,
		mqtt.OnSessionEstablish, mqtt.OnRetainPublished, mqtt.OnDisconnect, mqtt.OnClientExpired:
		return true
	}
	return false
}

// OnConnect checks Will topics because Mochi bypasses OnPublish for Wills.
func (h *Hook) OnConnect(_ *mqtt.Client, pk packets.Packet) error {
	if pk.Connect.WillFlag {
		return h.layout.ValidatePublish(pk.Connect.WillTopic)
	}
	return nil
}

// OnStarted indexes the subscriptions of sessions restored from storage.
func (h *Hook) OnStarted() {
	for id, cl := range h.server.Clients.GetAll() {
		for filter := range cl.State.Subscriptions.GetAll() {
			h.index.add(h.layout, id, filter)
		}
	}
}

// OnSubscribed indexes the granted subscriptions that wide-area publishes
// must reach.
func (h *Hook) OnSubscribed(cl *mqtt.Client, pk packets.Packet, reasonCodes []byte) {
	for i, sub := range pk.Filters {
		if i < len(reasonCodes) && reasonCodes[i] <= packets.CodeGrantedQos2.Code {
			h.index.add(h.layout, cl.ID, sub.Filter)
		}
	}
}

// OnUnsubscribed removes subscriptions from the index.
func (h *Hook) OnUnsubscribed(cl *mqtt.Client, pk packets.Packet) {
	for _, sub := range pk.Filters {
		h.index.remove(h.layout, cl.ID, sub.Filter)
	}
}

// OnPublish refuses regional topics that don't follow the layout. MQTT 5
// clients publishing at QoS 1 or 2 get the reason code "topic name invalid";
// other publishes are acknowledged and dropped, because MQTT 3 has no way to
// refuse a single publish.
func (h *Hook) OnPublish(cl *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	err := h.layout.ValidatePublish(pk.TopicName)
	if err == nil {
		return pk, nil
	}
	h.metrics.RegionalRejected()
	h.log.Debug("regional publish refused", "client", cl.ID, "topic", pk.TopicName, "error", err)
	if cl.Properties.ProtocolVersion == 5 && pk.FixedHeader.Qos > 0 {
		return pk, packets.ErrTopicNameInvalid
	}
	return pk, packets.CodeSuccessIgnore
}

// OnSelectSubscribers adds the subscribers of the cells inside a wide-area
// publish's area. Subscribers are keyed by client ID, so each client gets the
// message once however many of its subscriptions match. Shared subscriptions
// get only what MQTT matching gives them.
func (h *Hook) OnSelectSubscribers(subs *mqtt.Subscribers, pk packets.Packet) *mqtt.Subscribers {
	p, area, ok := h.layout.wide(pk.TopicName)
	if !ok {
		return subs
	}
	cells := p.join(widened(p.geohash, area))
	added := 0
	h.index.candidates(p.areaKey(), func(id, filter string) {
		if !topic.Intersects(filter, cells) {
			return
		}
		cl, ok := h.server.Clients.Get(id)
		if !ok {
			return
		}
		sub, ok := cl.State.Subscriptions.Get(filter)
		if !ok {
			return // a stale index entry
		}
		if have, ok := subs.Subscriptions[id]; ok {
			subs.Subscriptions[id] = have.Merge(sub)
			return
		}
		subs.Subscriptions[id] = sub
		added++
	})
	h.metrics.WideAreaPublish(added)

	return subs
}

// OnSessionEstablish starts an independent delivery history on each connection.
func (h *Hook) OnSessionEstablish(cl *mqtt.Client, _ packets.Packet) {
	h.sent.Store(cl, &sentSet{})
}

// OnRetainPublished runs only after Mochi queues a retained publish for this
// connection, including live delivery to an existing subscription.
func (h *Hook) OnRetainPublished(cl *mqtt.Client, pk packets.Packet) {
	if _, _, wide := h.layout.wide(pk.TopicName); !wide || len(pk.Payload) == 0 {
		return
	}
	if v, ok := h.sent.Load(cl); ok {
		v.(*sentSet).add(sentKey(pk))
	}
}

// OnSelectRetained adds the retained wide-area messages whose area covers a
// new subscription's cells, and leaves out wide-area messages the session has
// already received, so a client that moves and subscribes to new cells
// doesn't get the same message again.
func (h *Hook) OnSelectRetained(cl *mqtt.Client, sub packets.Subscription, pks []packets.Packet) []packets.Packet {
	for _, q := range h.layout.RetainedQueries(sub.Filter) {
		pks = append(pks, h.server.Topics.Messages(q)...)
	}

	sent, skipped := 0, 0
	v, _ := h.sent.Load(cl)
	set, _ := v.(*sentSet)
	out := pks[:0]
	for _, pk := range pks {
		if _, _, wide := h.layout.wide(pk.TopicName); wide {
			if set != nil && set.contains(sentKey(pk)) {
				skipped++
				continue
			}
			sent++
		}
		out = append(out, pk)
	}
	if sent > 0 || skipped > 0 {
		h.metrics.WideAreaRetained(sent, skipped)
	}
	return out
}

func (h *Hook) OnDisconnect(cl *mqtt.Client, _ error, _ bool) {
	h.sent.Delete(cl)
}

// OnClientExpired removes an expired persistent session from the index. Mochi
// doesn't call OnUnsubscribed for these.
func (h *Hook) OnClientExpired(cl *mqtt.Client) {
	h.sent.Delete(cl)
	for filter := range cl.State.Subscriptions.GetAll() {
		h.index.remove(h.layout, cl.ID, filter)
	}
}

// sentKeyT identifies a retained message by topic and payload, so a message
// replaced on the same topic counts as new.
type sentKeyT struct {
	topic   string
	payload uint64 // xxhash of the payload
}

func sentKey(pk packets.Packet) sentKeyT {
	return sentKeyT{topic: pk.TopicName, payload: xxhash.Sum64(pk.Payload)}
}

// sentSet holds the retained wide-area messages a session has received.
type sentSet struct {
	mu   sync.Mutex
	keys map[sentKeyT]struct{}
}

func (s *sentSet) contains(key sentKeyT) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, ok := s.keys[key]
	return ok
}

func (s *sentSet) add(key sentKeyT) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.keys == nil || len(s.keys) >= sentLimit {
		s.keys = make(map[sentKeyT]struct{})
	}
	s.keys[key] = struct{}{}
}
