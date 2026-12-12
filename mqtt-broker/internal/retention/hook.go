package retention

import (
	"container/heap"
	"context"
	"sync"
	"sync/atomic"
	"time"

	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"
)

// RetainedStore is the part of the broker the hook deletes messages from.
type RetainedStore interface {
	// RetainedMessages returns every retained message, keyed by topic.
	RetainedMessages() map[string]packets.Packet
	// DeleteRetained removes the retained message on a topic if it is still
	// the one published at created (unix seconds), and reports whether it did.
	DeleteRetained(topic string, created int64) bool
}

// Hook schedules the deletion of each retained message when the most specific
// matching policy says it expires. Deadlines are kept in a min-heap, so the
// cost of expiry does not grow with the number of retained messages, unlike
// a periodic scan.
type Hook struct {
	mqtt.HookBase

	store    RetainedStore
	policies atomic.Pointer[Policies]
	now      func() time.Time
	onExpire func(topic string)

	mu      sync.Mutex
	entries map[string]*entry // current deadline per topic
	queue   deadlineHeap
	wake    chan struct{}
}

type entry struct {
	topic   string
	at      time.Time
	created int64 // the retained message's publish time, unix seconds
	index   int
}

// NewHook returns a hook that deletes from store. onExpire, if set, is called
// after each deletion (for metrics).
func NewHook(store RetainedStore, onExpire func(topic string)) *Hook {
	h := &Hook{
		store:    store,
		now:      time.Now,
		onExpire: onExpire,
		entries:  make(map[string]*entry),
		wake:     make(chan struct{}, 1),
	}
	h.policies.Store(NewPolicies(nil))
	return h
}

// ID implements mqtt.Hook.
func (h *Hook) ID() string { return "retained-expiry" }

// Provides implements mqtt.Hook.
func (h *Hook) Provides(b byte) bool { return b == mqtt.OnRetainMessage }

// OnRetainMessage schedules (or cancels) expiry when a retained message is
// stored, replaced or cleared.
func (h *Hook) OnRetainMessage(_ *mqtt.Client, pk packets.Packet, r int64) {
	if r < 0 || len(pk.Payload) == 0 {
		h.cancel(pk.TopicName)
		return
	}
	h.track(h.policies.Load(), pk.TopicName, pk.Created)
}

// SetPolicies replaces the policies and, if they changed, reschedules every
// retained message against them. Deadlines count from when each message was
// published.
func (h *Hook) SetPolicies(p *Policies) {
	old := h.policies.Swap(p)
	if old != nil && old.Equal(p) {
		return
	}
	h.Rescan()
}

// Rescan schedules every retained message currently stored, for example
// after messages were restored from persistent storage.
func (h *Hook) Rescan() {
	policies := h.policies.Load()
	for topicName, pk := range h.store.RetainedMessages() {
		h.track(policies, topicName, pk.Created)
	}
}

// track schedules a retained message to expire its policy's TTL after it was
// published (created, unix seconds; now if unknown), or cancels its expiry
// when no policy matches.
func (h *Hook) track(policies *Policies, topicName string, created int64) {
	ttl, ok := policies.TTL(topicName)
	if !ok {
		h.cancel(topicName)
		return
	}
	if created == 0 {
		created = h.now().Unix()
	}
	h.schedule(topicName, time.Unix(created, 0).Add(ttl), created)
}

// ExpiresAt returns when the retained message on the topic is due to be deleted.
func (h *Hook) ExpiresAt(topicName string) (time.Time, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if e, ok := h.entries[topicName]; ok {
		return e.at, true
	}
	return time.Time{}, false
}

// Scheduled returns the number of retained messages with a deadline.
func (h *Hook) Scheduled() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.entries)
}

func (h *Hook) schedule(topicName string, at time.Time, created int64) {
	h.mu.Lock()
	if e, ok := h.entries[topicName]; ok {
		e.at, e.created = at, created
		heap.Fix(&h.queue, e.index)
	} else {
		e = &entry{topic: topicName, at: at, created: created}
		h.entries[topicName] = e
		heap.Push(&h.queue, e)
	}
	first := h.queue[0].topic == topicName
	h.mu.Unlock()
	if first {
		h.signal()
	}
}

func (h *Hook) cancel(topicName string) {
	h.mu.Lock()
	if e, ok := h.entries[topicName]; ok {
		heap.Remove(&h.queue, e.index)
		delete(h.entries, topicName)
	}
	h.mu.Unlock()
}

func (h *Hook) signal() {
	select {
	case h.wake <- struct{}{}:
	default:
	}
}

// Run deletes messages as they fall due, until ctx is cancelled.
func (h *Hook) Run(ctx context.Context) {
	timer := time.NewTimer(time.Hour)
	defer timer.Stop()
	for {
		wait := h.expireDue()
		timer.Reset(wait)
		select {
		case <-ctx.Done():
			return
		case <-h.wake:
		case <-timer.C:
		}
	}
}

// expireDue deletes every message whose deadline has passed and returns how
// long to wait for the next one.
func (h *Hook) expireDue() time.Duration {
	const idle = time.Hour
	for {
		h.mu.Lock()
		if len(h.queue) == 0 {
			h.mu.Unlock()
			return idle
		}
		e := h.queue[0]
		if wait := e.at.Sub(h.now()); wait > 0 {
			h.mu.Unlock()
			return wait
		}
		heap.Pop(&h.queue)
		delete(h.entries, e.topic)
		// Delete while holding the lock, so a message retained on this topic
		// now waits in OnRetainMessage until the deletion is done. The store
		// only deletes the message the deadline was set for.
		deleted := h.store.DeleteRetained(e.topic, e.created)
		h.mu.Unlock()

		if deleted && h.onExpire != nil {
			h.onExpire(e.topic)
		}
	}
}

// deadlineHeap orders entries by deadline.
type deadlineHeap []*entry

func (q deadlineHeap) Len() int           { return len(q) }
func (q deadlineHeap) Less(i, j int) bool { return q[i].at.Before(q[j].at) }
func (q deadlineHeap) Swap(i, j int) {
	q[i], q[j] = q[j], q[i]
	q[i].index = i
	q[j].index = j
}
func (q *deadlineHeap) Push(x any) {
	e := x.(*entry)
	e.index = len(*q)
	*q = append(*q, e)
}
func (q *deadlineHeap) Pop() any {
	old := *q
	n := len(old)
	e := old[n-1]
	old[n-1] = nil
	e.index = -1
	*q = old[:n-1]
	return e
}

// ServerStore adapts a Mochi server to RetainedStore. Storage, when
// persistence is enabled, is told about each deletion so the message isn't
// restored on restart.
type ServerStore struct {
	Server  *mqtt.Server
	Storage interface{ OnRetainedExpired(filter string) }
}

// RetainedMessages implements RetainedStore.
func (s ServerStore) RetainedMessages() map[string]packets.Packet {
	return s.Server.Topics.Retained.GetAll()
}

// DeleteRetained implements RetainedStore. Setting an empty retained payload
// clears the message and prunes the topic tree without publishing anything.
// A message retained in the same instant as the check can still be removed;
// the window is the few instructions between the check and the delete.
func (s ServerStore) DeleteRetained(topicName string, created int64) bool {
	pk, ok := s.Server.Topics.Retained.Get(topicName)
	if !ok || (created != 0 && pk.Created != 0 && pk.Created != created) {
		return false
	}
	s.Server.Topics.RetainMessage(packets.Packet{TopicName: topicName, Payload: []byte{}})
	atomic.StoreInt64(&s.Server.Info.Retained, int64(s.Server.Topics.Retained.Len()))
	if s.Storage != nil {
		s.Storage.OnRetainedExpired(topicName)
	}
	return true
}

// Delete removes the retained message on a topic whatever its age, and
// reports whether there was one.
func (s ServerStore) Delete(topicName string) bool {
	return s.DeleteRetained(topicName, 0)
}
