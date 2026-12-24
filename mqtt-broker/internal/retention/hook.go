package retention

import (
	"container/heap"
	"context"
	"sync"
	"sync/atomic"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"
)

// RetainedStore is the part of the broker the hook deletes messages from.
type RetainedStore interface {
	// RetainedMessages returns every retained message, keyed by topic.
	RetainedMessages() map[string]packets.Packet
	// DeleteRetained checks match and deletes under the same lock as writes.
	DeleteRetained(topic string, match func(packets.Packet) bool) bool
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
	index   int   // -1 when Mochi owns the expiry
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
func (h *Hook) Provides(b byte) bool {
	return b == mqtt.OnRetainMessage || b == mqtt.OnRetainedExpired
}

func (h *Hook) OnRetainedExpired(topic string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.cancel(topic)
}

// OnRetainMessage schedules (or cancels) expiry when a retained message is
// stored, replaced or cleared.
func (h *Hook) OnRetainMessage(_ *mqtt.Client, pk packets.Packet, r int64) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if r < 0 || len(pk.Payload) == 0 {
		h.cancel(pk.TopicName)
		return
	}
	h.track(h.policies.Load(), pk.TopicName, pk.Created, pk.Expiry)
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
	h.mu.Lock()
	defer h.mu.Unlock()
	policies := h.policies.Load()
	for topicName, pk := range h.store.RetainedMessages() {
		h.track(policies, topicName, pk.Created, pk.Expiry)
	}
}

// track reports the earliest deadline. Only policy deadlines need a timer here.
// Mochi already enforces packet expiry, including after a persistence restore.
func (h *Hook) track(policies *Policies, topicName string, created, expiry int64) {
	if created == 0 {
		created = h.now().Unix()
	}
	ttl, ok := policies.TTL(topicName)
	at := time.Unix(created, 0).Add(ttl)
	if expiry > 0 && (!ok || expiry <= at.Unix()) {
		h.cancel(topicName)
		h.entries[topicName] = &entry{topic: topicName, at: time.Unix(expiry, 0), index: -1}
		return
	}
	if !ok {
		h.cancel(topicName)
		return
	}
	h.schedule(topicName, at, created)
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
	if e, ok := h.entries[topicName]; ok && e.index >= 0 {
		e.at, e.created = at, created
		heap.Fix(&h.queue, e.index)
	} else {
		e = &entry{topic: topicName, at: at, created: created}
		h.entries[topicName] = e
		heap.Push(&h.queue, e)
	}
	if h.queue[0].topic == topicName {
		h.signal()
	}
}

func (h *Hook) cancel(topicName string) {
	if e, ok := h.entries[topicName]; ok {
		if e.index >= 0 {
			heap.Remove(&h.queue, e.index)
		}
		delete(h.entries, topicName)
	}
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
		h.mu.Unlock()
		// Mochi locks retained writes before calling OnRetainMessage. Release
		// the heap lock before taking that same write lock for deletion.
		deleted := h.store.DeleteRetained(e.topic, func(pk packets.Packet) bool {
			h.mu.Lock()
			defer h.mu.Unlock()
			// A replacement may have the same second-resolution timestamp.
			// A fresh deadline supersedes this one even in that case.
			_, replaced := h.entries[e.topic]
			ttl, enabled := h.policies.Load().TTL(e.topic)
			due := !time.Unix(e.created, 0).Add(ttl).After(h.now()) // the policy may have changed since
			return !replaced && enabled && due && (pk.Created == 0 || pk.Created == e.created)
		})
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
