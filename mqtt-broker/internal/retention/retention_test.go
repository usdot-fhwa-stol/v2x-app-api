package retention

import (
	"sync"
	"testing"
	"time"

	"github.com/usdot-fhwa-stol/server/v2/packets"
)

func TestMostSpecificPolicyWins(t *testing.T) {
	p := NewPolicies([]Policy{
		{Filter: "#", TTL: time.Hour},
		{Filter: "MAP/#", TTL: 24 * time.Hour},
		{Filter: "MAP/+/DDOT/#", TTL: time.Minute},
	})
	cases := map[string]time.Duration{
		"TIM/x":                 time.Hour,
		"MAP/unsigned/Raven/1":  24 * time.Hour,
		"MAP/unsigned/DDOT/1":   time.Minute,
		"MAP":                   24 * time.Hour,
		"$SYS/broker/clients/x": 0,
	}
	for topicName, want := range cases {
		got, ok := p.TTL(topicName)
		if want == 0 {
			if ok {
				t.Errorf("TTL(%q) matched, want no policy", topicName)
			}
			continue
		}
		if !ok || got != want {
			t.Errorf("TTL(%q) = %v %v, want %v", topicName, got, ok, want)
		}
	}
	if !p.Equal(NewPolicies([]Policy{{"MAP/#", 24 * time.Hour}, {"#", time.Hour}, {"MAP/+/DDOT/#", time.Minute}})) {
		t.Error("Equal must ignore input order")
	}
}

type fakeStore struct {
	mu       sync.Mutex
	messages map[string]packets.Packet
}

func (f *fakeStore) RetainedMessages() map[string]packets.Packet {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make(map[string]packets.Packet, len(f.messages))
	for k, v := range f.messages {
		out[k] = v
	}
	return out
}

func (f *fakeStore) DeleteRetained(topicName string, match func(packets.Packet) bool) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	pk, ok := f.messages[topicName]
	if !ok || !match(pk) {
		return false
	}
	delete(f.messages, topicName)
	return true
}

func (f *fakeStore) retain(topicName string, created int64) packets.Packet {
	f.mu.Lock()
	defer f.mu.Unlock()
	pk := packets.Packet{TopicName: topicName, Payload: []byte("x"), Created: created}
	f.messages[topicName] = pk
	return pk
}

func (f *fakeStore) has(topicName string) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	_, ok := f.messages[topicName]
	return ok
}

type clock struct{ t time.Time }

func (c *clock) now() time.Time      { return c.t }
func (c *clock) add(d time.Duration) { c.t = c.t.Add(d) }

func newTestHook() (*Hook, *fakeStore, *clock, *[]string) {
	store := &fakeStore{messages: map[string]packets.Packet{}}
	c := &clock{t: time.Unix(1_700_000_000, 0)}
	var expired []string
	h := NewHook(store, func(topicName string) { expired = append(expired, topicName) })
	h.now = c.now
	return h, store, c, &expired
}

func TestPublisherExpiryReporting(t *testing.T) {
	h, store, c, _ := newTestHook()
	pk := store.retain("tim/1", c.t.Unix())
	pk.Expiry = c.t.Add(time.Minute).Unix()
	store.messages[pk.TopicName] = pk
	h.OnRetainMessage(nil, pk, 1)

	check := func(want time.Duration, queued int) {
		t.Helper()
		at, ok := h.ExpiresAt(pk.TopicName)
		if !ok || !at.Equal(c.t.Add(want)) || h.Scheduled() != 1 || len(h.queue) != queued {
			t.Fatalf("expiry %v, scheduled %d, queued %d", at, h.Scheduled(), len(h.queue))
		}
	}
	check(time.Minute, 0)
	h.SetPolicies(NewPolicies([]Policy{{Filter: "tim/#", TTL: time.Second}}))
	check(time.Second, 1)
	h.SetPolicies(NewPolicies([]Policy{{Filter: "tim/#", TTL: time.Hour}}))
	check(time.Minute, 0)
	h.OnRetainedExpired(pk.TopicName)
	if h.Scheduled() != 0 {
		t.Fatal("expired message still counted")
	}
}

func TestExpiresRetainedMessages(t *testing.T) {
	h, store, c, expired := newTestHook()
	h.SetPolicies(NewPolicies([]Policy{{Filter: "a/#", TTL: 10 * time.Second}}))

	h.OnRetainMessage(nil, store.retain("a/1", c.t.Unix()), 1)
	h.OnRetainMessage(nil, store.retain("b/1", c.t.Unix()), 1)
	if h.Scheduled() != 1 {
		t.Fatalf("scheduled = %d, want 1 (b/1 has no policy)", h.Scheduled())
	}

	c.add(9 * time.Second)
	if wait := h.expireDue(); wait != time.Second {
		t.Errorf("wait = %v, want 1s", wait)
	}
	if !store.has("a/1") {
		t.Fatal("expired too early")
	}

	c.add(time.Second)
	h.expireDue()
	if store.has("a/1") || !store.has("b/1") {
		t.Fatal("wrong messages deleted")
	}
	if len(*expired) != 1 || (*expired)[0] != "a/1" {
		t.Errorf("expired = %v", *expired)
	}
}

func TestNewMessageResetsDeadline(t *testing.T) {
	h, store, c, _ := newTestHook()
	h.SetPolicies(NewPolicies([]Policy{{Filter: "#", TTL: 10 * time.Second}}))

	h.OnRetainMessage(nil, store.retain("t", c.t.Unix()), 1)
	c.add(8 * time.Second)
	h.OnRetainMessage(nil, store.retain("t", c.t.Unix()), 1)
	c.add(5 * time.Second)
	h.expireDue()
	if !store.has("t") {
		t.Fatal("replacement message deleted on the old deadline")
	}
	c.add(5 * time.Second)
	h.expireDue()
	if store.has("t") {
		t.Fatal("replacement message not deleted on its own deadline")
	}
}

func TestClearingMessageCancelsDeadline(t *testing.T) {
	h, store, c, _ := newTestHook()
	h.SetPolicies(NewPolicies([]Policy{{Filter: "#", TTL: time.Second}}))
	h.OnRetainMessage(nil, store.retain("t", c.t.Unix()), 1)
	h.OnRetainMessage(nil, packets.Packet{TopicName: "t"}, -1)
	if h.Scheduled() != 0 {
		t.Fatal("cleared message still scheduled")
	}
}

func TestPolicyChangeReschedulesFromPublishTime(t *testing.T) {
	h, store, c, _ := newTestHook()
	store.retain("old", c.t.Unix())
	c.add(time.Hour)
	store.retain("new", c.t.Unix())

	// No policies yet: nothing scheduled.
	h.Rescan()
	if h.Scheduled() != 0 {
		t.Fatal("scheduled without a policy")
	}

	h.SetPolicies(NewPolicies([]Policy{{Filter: "#", TTL: 30 * time.Minute}}))
	if at, ok := h.ExpiresAt("new"); !ok || !at.Equal(c.t.Add(30*time.Minute)) {
		t.Errorf("new expires at %v %v", at, ok)
	}
	h.expireDue()
	if store.has("old") || !store.has("new") {
		t.Fatal("message older than the new TTL must be deleted at once")
	}

	h.SetPolicies(NewPolicies(nil))
	if h.Scheduled() != 0 {
		t.Fatal("removing policies must cancel deadlines")
	}
}

type replacingStore struct {
	*fakeStore
	replace func()
}

func (s replacingStore) DeleteRetained(topic string, match func(packets.Packet) bool) bool {
	s.replace()
	return s.fakeStore.DeleteRetained(topic, match)
}

func TestExpiryRechecksDeadlineAfterConcurrentReplacement(t *testing.T) {
	h, store, c, expired := newTestHook()
	h.SetPolicies(NewPolicies([]Policy{{Filter: "#", TTL: time.Second}}))
	created := c.t.Unix()
	h.OnRetainMessage(nil, store.retain("t", created), 1)
	c.add(time.Second)
	h.store = replacingStore{store, func() {
		h.SetPolicies(NewPolicies([]Policy{{Filter: "#", TTL: time.Minute}}))
		h.OnRetainMessage(nil, store.retain("t", created), 1)
	}}
	h.expireDue()
	if !store.has("t") || len(*expired) != 0 || h.Scheduled() != 1 {
		t.Fatal("old deadline removed the replacement")
	}
}

// SetPolicies stores the new policies before it reschedules the messages.
func TestExpiryRechecksPolicyBeforeRescan(t *testing.T) {
	h, store, c, _ := newTestHook()
	h.SetPolicies(NewPolicies([]Policy{{Filter: "#", TTL: time.Second}}))
	h.OnRetainMessage(nil, store.retain("t", c.t.Unix()), 1)
	c.add(time.Second)
	h.store = replacingStore{store, func() {
		h.policies.Store(NewPolicies([]Policy{{Filter: "#", TTL: time.Minute}}))
	}}
	h.expireDue()
	if !store.has("t") {
		t.Fatal("deleted under the old policy")
	}
	h.Rescan()
	if h.Scheduled() != 1 {
		t.Fatal("not rescheduled under the new policy")
	}
}
