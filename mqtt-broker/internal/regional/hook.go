package regional

import (
	"bytes"
	"log/slog"
	"strconv"
	"sync"
	"sync/atomic"

	"github.com/cespare/xxhash/v2"
	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// DefaultSentLimit is how many retained wide-area messages a session
// remembers having received before it starts again from empty.
const DefaultSentLimit = 10_000

// Metrics receives wide-area routing events.
type Metrics interface {
	WideAreaPublish(subscribersAdded int)
	WideAreaRejected()
	WideAreaRetained(added, skipped int)
}

type noMetrics struct{}

func (noMetrics) WideAreaPublish(int)       {}
func (noMetrics) WideAreaRejected()         {}
func (noMetrics) WideAreaRetained(int, int) {}

// Hook is the Mochi hook that routes wide-area publishes. It needs the Mochi
// patches in third_party/mochi (OnSelectSubscribers for every publish, and
// OnSelectRetained).
type Hook struct {
	mqtt.HookBase

	layout    Layout
	log       *slog.Logger
	metrics   Metrics
	sentLimit int

	server atomic.Pointer[mqtt.Server]
	index  *subIndex
	sent   sync.Map // client ID -> *sentSet
}

// NewHook returns the hook for a layout.
func NewHook(layout Layout, metrics Metrics, log *slog.Logger) *Hook {
	if metrics == nil {
		metrics = noMetrics{}
	}
	return &Hook{layout: layout, log: log, metrics: metrics, sentLimit: DefaultSentLimit, index: newSubIndex()}
}

// SetServer gives the hook the server, whose topic index it searches.
func (h *Hook) SetServer(s *mqtt.Server) { h.server.Store(s) }

// ID implements mqtt.Hook.
func (h *Hook) ID() string { return "v2x-regional" }

// Provides implements mqtt.Hook.
func (h *Hook) Provides(b byte) bool {
	switch b {
	case mqtt.OnStarted, mqtt.OnSubscribed, mqtt.OnUnsubscribed,
		mqtt.OnPublish, mqtt.OnSelectSubscribers, mqtt.OnSelectRetained,
		mqtt.OnDisconnect, mqtt.OnClientExpired:
		return true
	}
	return false
}

// OnStarted indexes the subscriptions of sessions restored from storage.
func (h *Hook) OnStarted() {
	server := h.server.Load()
	if server == nil {
		return
	}
	for id, cl := range server.Clients.GetAll() {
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
	h.metrics.WideAreaRejected()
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
	server := h.server.Load()
	if server == nil {
		return subs
	}
	cells, ok := h.layout.Widen(pk.TopicName)
	if !ok {
		return subs
	}
	added := 0
	h.index.candidates(h.layout.areaKey(pk.TopicName), func(id, filter string) {
		if !topic.Intersects(filter, cells) {
			return
		}
		cl, ok := server.Clients.Get(id)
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

	if pk.FixedHeader.Retain && len(pk.Payload) > 0 {
		key := sentKey(pk)
		for id := range subs.Subscriptions {
			h.sentSet(id).add(key, h.sentLimit)
		}
	}
	return subs
}

// OnSelectRetained adds the retained wide-area messages whose area covers a
// new subscription's cells, and leaves out wide-area messages the session has
// already received, so a client that moves and subscribes to new cells
// doesn't get the same message again.
func (h *Hook) OnSelectRetained(cl *mqtt.Client, sub packets.Subscription, pks []packets.Packet) []packets.Packet {
	server := h.server.Load()
	if server == nil || !h.layout.Enabled() {
		return pks
	}
	added := 0
	for _, q := range h.layout.RetainedQueries(sub.Filter) {
		found := server.Topics.Messages(q)
		added += len(found)
		pks = append(pks, found...)
	}

	skipped := 0
	var set *sentSet
	out := pks[:0]
	for _, pk := range pks {
		if !h.layout.IsWide(pk.TopicName) {
			out = append(out, pk)
			continue
		}
		if set == nil {
			set = h.sentSet(cl.ID)
		}
		if !set.add(sentKey(pk), h.sentLimit) {
			skipped++
			continue
		}
		out = append(out, pk)
	}
	if added > 0 || skipped > 0 {
		h.metrics.WideAreaRetained(added, skipped)
	}
	return out
}

// OnDisconnect forgets which retained messages the client received, so it
// gets them all again when it reconnects. This includes a connection taken
// over by a new one with the same client ID: forgetting too much only sends a
// message twice, while keeping a stale record could hide it from the new
// connection.
//
// A session that ends with the connection also leaves the index, unless a new
// connection has already taken over its client ID.
func (h *Hook) OnDisconnect(cl *mqtt.Client, _ error, expire bool) {
	h.sent.Delete(cl.ID)
	if expire {
		h.forgetSubscriptions(cl)
	}
}

// OnClientExpired forgets an expired session.
func (h *Hook) OnClientExpired(cl *mqtt.Client) {
	h.sent.Delete(cl.ID)
	h.forgetSubscriptions(cl)
}

func (h *Hook) forgetSubscriptions(cl *mqtt.Client) {
	if server := h.server.Load(); server != nil {
		if current, ok := server.Clients.Get(cl.ID); ok && current != cl {
			return
		}
	}
	h.index.removeClient(cl.ID)
}

func (h *Hook) sentSet(clientID string) *sentSet {
	if v, ok := h.sent.Load(clientID); ok {
		return v.(*sentSet)
	}
	v, _ := h.sent.LoadOrStore(clientID, &sentSet{keys: map[string]struct{}{}})
	return v.(*sentSet)
}

// sentKey identifies a retained message by topic and payload, so a message
// replaced on the same topic counts as new.
func sentKey(pk packets.Packet) string {
	var b bytes.Buffer
	b.Grow(len(pk.TopicName) + 17)
	b.WriteString(pk.TopicName)
	b.WriteByte(0)
	b.WriteString(strconv.FormatUint(xxhash.Sum64(pk.Payload), 16))
	return b.String()
}

// sentSet holds the retained wide-area messages a session has received.
type sentSet struct {
	mu   sync.Mutex
	keys map[string]struct{}
}

// add records key and reports whether it was new. When the set is full it
// starts again from empty: a message may then be sent twice, never lost.
func (s *sentSet) add(key string, limit int) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.keys[key]; ok {
		return false
	}
	if len(s.keys) >= limit {
		clear(s.keys)
	}
	s.keys[key] = struct{}{}
	return true
}
