package regional

import (
	"log/slog"
	"slices"
	"sync"
	"time"

	"github.com/cespare/xxhash/v2"
	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// sentLimit is how many topics' wide-area messages a session remembers having
// received before it starts again from empty.
const sentLimit = 10_000

// settleTime is how long after a non-retained publish the session's retained
// messages on that topic aren't remembered. It is far longer than Mochi needs to
// queue the publish for every subscriber.
const settleTime = 5 * time.Second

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

// Hook routes wide-area publishes using the FHWA Mochi fork's OnSelectSubscribers
// hook for every publish and OnSelectRetained for retained messages.
type Hook struct {
	mqtt.HookBase

	layout  Layout
	log     *slog.Logger
	metrics Metrics

	server   *mqtt.Server
	subs     *index[subscription]
	retained *index[string] // topic names of retained wide-area messages
	restored sync.Once
	sent     sync.Map // *mqtt.Client -> *sentSet for this connection
}

// NewHook returns the hook for a layout.
//
// server's clients and retained messages are searched for wide-area
// deliveries.
func NewHook(server *mqtt.Server, layout Layout, metrics Metrics, log *slog.Logger) *Hook {
	if metrics == nil {
		metrics = noMetrics{}
	}
	return &Hook{server: server, layout: layout, log: log, metrics: metrics,
		subs: newIndex[subscription](), retained: newIndex[string]()}
}

// ID implements mqtt.Hook.
func (h *Hook) ID() string { return "v2x-regional" }

// Provides implements mqtt.Hook.
func (h *Hook) Provides(b byte) bool {
	switch b {
	case mqtt.OnConnect, mqtt.OnStarted, mqtt.OnSubscribed, mqtt.OnUnsubscribed,
		mqtt.OnPublish, mqtt.OnSelectSubscribers, mqtt.OnSelectRetained,
		mqtt.OnSessionEstablish, mqtt.OnRetainPublished, mqtt.OnQosPublish, mqtt.OnQosDropped,
		mqtt.OnRetainMessage, mqtt.OnRetainedExpired, mqtt.OnDisconnect, mqtt.OnClientExpired:
		return true
	}
	return false
}

// OnConnect checks Will topics because Mochi bypasses OnPublish for Wills. The
// client gets a CONNACK with the reason code "topic name invalid", or "not
// authorized" on MQTT 3, which has no closer code.
func (h *Hook) OnConnect(cl *mqtt.Client, pk packets.Packet) error {
	h.restore() // Mochi accepts clients shortly before it calls OnStarted.
	if !pk.Connect.WillFlag {
		return nil
	}
	err := h.layout.ValidatePublish(pk.Connect.WillTopic)
	if err == nil {
		return nil
	}
	h.metrics.RegionalRejected()
	h.log.Debug("regional Will refused", "client", cl.ID, "topic", pk.Connect.WillTopic, "error", err)
	return packets.ErrTopicNameInvalid
}

// OnStarted indexes what was restored from storage.
func (h *Hook) OnStarted() { h.restore() }

func (h *Hook) restore() {
	h.restored.Do(func() {
		for _, cl := range h.server.Clients.GetAll() {
			for filter := range cl.State.Subscriptions.GetAll() {
				h.indexSubscription(cl, filter)
			}
		}
		for name := range h.server.Topics.Retained.GetAll() {
			h.indexRetained(name)
		}
	})
}

// indexSubscription files or removes a filter, depending on whether the client
// has the subscription now.
func (h *Hook) indexSubscription(cl *mqtt.Client, filter string) {
	h.subs.set(subscription{cl.ID, filter}, func() bool {
		_, active := cl.State.Subscriptions.Get(filter)
		return active
	}, h.layout.filterKeys(filter)...)
}

// indexRetained files or removes a wide-area topic, depending on whether it
// has a retained message now.
func (h *Hook) indexRetained(name string) {
	if p, ok := h.layout.wide(name); ok {
		h.retained.set(name, func() bool {
			_, exists := h.server.Topics.Retained.Get(name)
			return exists
		}, p.key, p.key.all())
	}
}

// OnSubscribed indexes the granted subscriptions that wide-area publishes
// must reach.
func (h *Hook) OnSubscribed(cl *mqtt.Client, pk packets.Packet, reasonCodes []byte) {
	for i, sub := range pk.Filters {
		if i < len(reasonCodes) && reasonCodes[i] <= packets.CodeGrantedQos2.Code {
			h.indexSubscription(cl, sub.Filter)
		}
	}
}

// OnUnsubscribed removes subscriptions from the index. Mochi also calls it for
// an UNSUBSCRIBE it refused, which leaves the subscriptions in place.
func (h *Hook) OnUnsubscribed(cl *mqtt.Client, pk packets.Packet) {
	for _, sub := range pk.Filters {
		h.indexSubscription(cl, sub.Filter)
	}
}

// OnPublish refuses regional topics that break the grammar. MQTT 5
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
//
// Mochi doesn't report the delivery of a non-retained publish at QoS 0, so its
// subscribers are noted here, before it is queued for them.
func (h *Hook) OnSelectSubscribers(subs *mqtt.Subscribers, pk packets.Packet) *mqtt.Subscribers {
	p, ok := h.layout.wide(pk.TopicName)
	if !ok {
		return subs
	}
	added := 0
	h.subs.each(func(s subscription) {
		if !p.Reached(s.filter) {
			return
		}
		cl, ok := h.server.Clients.Get(s.clientID)
		if !ok {
			return
		}
		sub, ok := cl.State.Subscriptions.Get(s.filter)
		if !ok {
			return // a stale index entry
		}
		have, ok := subs.Subscriptions[s.clientID]
		if !ok {
			have = sub
			added++
		}
		subs.Subscriptions[s.clientID] = have.Merge(sub) // also collects the subscription identifiers
	}, p.key, p.key.all())
	h.metrics.WideAreaPublish(added)

	if !pk.FixedHeader.Retain {
		h.replaceRetained(subs.Subscriptions, pk.TopicName)
		for _, group := range subs.Shared { // Mochi picks the receiving member later
			h.replaceRetained(group, pk.TopicName)
		}
	}
	return subs
}

// replaceRetained notes that these clients are about to get a non-retained
// publish on the topic.
func (h *Hook) replaceRetained(clients map[string]packets.Subscription, topicName string) {
	for id := range clients {
		if cl, ok := h.server.Clients.Get(id); ok {
			if set := h.sentFor(cl, topicName); set != nil {
				set.replaced(topicName)
			}
		}
	}
}

// OnSessionEstablish starts an independent delivery history on each connection.
func (h *Hook) OnSessionEstablish(cl *mqtt.Client, _ packets.Packet) {
	h.sent.Store(cl, &sentSet{})
}

// OnRetainPublished runs only after Mochi queues a retained publish for this
// connection, including live delivery to an existing subscription.
func (h *Hook) OnRetainPublished(cl *mqtt.Client, pk packets.Packet) {
	if set := h.sentFor(cl, pk.TopicName); set != nil {
		set.put(pk)
	}
}

// OnQosPublish records QoS 1 and 2 publishes that wait for the client's Receive
// Maximum. Mochi doesn't call OnRetainPublished for these. The client gets them
// later, unless Mochi calls OnQosDropped or the connection ends.
func (h *Hook) OnQosPublish(cl *mqtt.Client, pk packets.Packet, _ int64, _ int) {
	h.OnRetainPublished(cl, pk)
}

// OnQosDropped forgets a publish the client may never get.
func (h *Hook) OnQosDropped(cl *mqtt.Client, pk packets.Packet) {
	if set := h.sentFor(cl, pk.TopicName); set != nil {
		set.drop(pk)
	}
}

// OnRetainMessage indexes a retained wide-area message. It also forgets a
// cleared one in every session, so the same message counts as new when it is published again. A session without a
// matching subscription doesn't receive the clear itself. r is negative only if
// there was a message to clear.
func (h *Hook) OnRetainMessage(_ *mqtt.Client, pk packets.Packet, r int64) {
	if len(pk.Payload) == 0 && r < 0 {
		h.OnRetainedExpired(pk.TopicName)
		return
	}
	h.indexRetained(pk.TopicName)
}

// OnRetainedExpired forgets a retained message that expired or that the admin
// API or a retention policy deleted.
func (h *Hook) OnRetainedExpired(topicName string) {
	if _, wide := h.layout.wide(topicName); !wide {
		return
	}
	h.indexRetained(topicName)
	h.sent.Range(func(_, v any) bool {
		v.(*sentSet).forget(topicName)
		return true
	})
}

// sentFor returns the client's delivery history for a wide-area topic, and nil
// for any other topic or a client that isn't connected.
func (h *Hook) sentFor(cl *mqtt.Client, topicName string) *sentSet {
	if _, wide := h.layout.wide(topicName); !wide {
		return nil
	}
	v, _ := h.sent.Load(cl)
	set, _ := v.(*sentSet)
	return set
}

// OnSelectRetained adds the retained wide-area messages whose area covers a
// new subscription's cells. It leaves out each one that is the last message the
// session received on its topic, so a client that moves and subscribes to new
// cells doesn't get the same message again.
func (h *Hook) OnSelectRetained(cl *mqtt.Client, sub packets.Subscription, pks []packets.Packet) []packets.Packet {
	h.retained.each(func(name string) {
		p, ok := h.layout.wide(name)
		if !ok || !p.Reached(sub.Filter) {
			return
		}
		// Mochi finds what the filter itself matches, except that it misses
		// the topic "a/b" for filters such as "a/b/#" and "a/+/#".
		if topic.Match(sub.Filter, name) &&
			slices.ContainsFunc(pks, func(pk packets.Packet) bool { return pk.TopicName == name }) {
			return
		}
		if pk, ok := h.server.Topics.Retained.Get(name); ok {
			pks = append(pks, pk)
		}
	}, h.layout.filterKeys(sub.Filter)...)

	sent, skipped := 0, 0
	v, _ := h.sent.Load(cl)
	set, _ := v.(*sentSet)
	out := pks[:0]
	for _, pk := range pks {
		if _, wide := h.layout.wide(pk.TopicName); wide {
			if set != nil && set.has(pk) {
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
		h.subs.set(subscription{cl.ID, filter}, func() bool { return false }, h.layout.filterKeys(filter)...)
	}
}

// version identifies one message among those on the same topic.
type version struct {
	payload uint64 // xxhash of the payload
	expires int64  // from the publisher's Message Expiry Interval; 0 if it set none
}

func versionOf(pk packets.Packet) version {
	v := version{payload: xxhash.Sum64(pk.Payload)}
	if interval := pk.Properties.MessageExpiryInterval; interval > 0 {
		v.expires = pk.Created + int64(interval)
	}
	return v
}

// sentSet holds the last wide-area message a session received on each topic.
type sentSet struct {
	mu   sync.Mutex
	last map[string]version
	live map[string]time.Time // topic -> when a non-retained publish was last routed
}

func (s *sentSet) has(pk packets.Packet) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	v, ok := s.last[pk.TopicName]
	return ok && v == versionOf(pk)
}

// put records a delivery. An empty payload clears the topic. Shortly after a
// non-retained publish, put records nothing: the two may be queued for the client in
// either order, and sending a retained message twice is better than withholding it.
func (s *sentSet) put(pk packets.Packet) {
	if len(pk.Payload) == 0 {
		s.forget(pk.TopicName)
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if at, ok := s.live[pk.TopicName]; ok {
		if time.Since(at) < settleTime {
			return
		}
		delete(s.live, pk.TopicName)
	}
	if s.last == nil || len(s.last) >= sentLimit {
		s.last = make(map[string]version)
	}
	s.last[pk.TopicName] = versionOf(pk)
}

// replaced forgets the topic because a non-retained publish follows.
func (s *sentSet) replaced(topicName string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.last, topicName)
	if s.live == nil || len(s.live) >= sentLimit {
		s.live = make(map[string]time.Time)
	}
	s.live[topicName] = time.Now()
}

// drop undoes put, unless a newer message was put since.
func (s *sentSet) drop(pk packets.Packet) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if v, ok := s.last[pk.TopicName]; ok && v == versionOf(pk) {
		delete(s.last, pk.TopicName)
	}
}

func (s *sentSet) forget(topicName string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.last, topicName)
}
