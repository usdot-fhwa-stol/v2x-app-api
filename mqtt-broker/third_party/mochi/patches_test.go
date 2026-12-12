// Tests for the local patches described in PATCHES.md.

package mqtt

import (
	"io"
	"testing"
	"time"

	"github.com/mochi-mqtt/server/v2/packets"
	"github.com/stretchr/testify/require"
)

// selectHook adds subscribers to every publish and replaces the retained
// messages selected for a subscription.
type selectHook struct {
	HookBase
	addClient string
	retained  func(sub packets.Subscription, pks []packets.Packet) []packets.Packet
	calls     int
}

func (h *selectHook) ID() string { return "select-hook" }

func (h *selectHook) Provides(b byte) bool {
	return b == OnSelectSubscribers || b == OnSelectRetained
}

func (h *selectHook) OnSelectSubscribers(subs *Subscribers, pk packets.Packet) *Subscribers {
	h.calls++
	if h.addClient != "" {
		subs.Subscriptions[h.addClient] = packets.Subscription{Filter: "added/by/hook"}
	}
	return subs
}

func (h *selectHook) OnSelectRetained(cl *Client, sub packets.Subscription, pks []packets.Packet) []packets.Packet {
	if h.retained == nil {
		return pks
	}
	return h.retained(sub, pks)
}

func TestHooksOnSelectRetained(t *testing.T) {
	h := new(Hooks)
	require.NoError(t, h.Add(new(modifiedHookBase), nil))
	pks := []packets.Packet{{TopicName: "a/b/c"}}
	require.Equal(t, pks, h.OnSelectRetained(new(Client), packets.Subscription{Filter: "a/b/c"}, pks))
}

func TestPublishToSubscribersCallsSelectHookWithoutSharedSubscriptions(t *testing.T) {
	s := newServer()
	hook := &selectHook{addClient: "cl2"}
	require.NoError(t, s.AddHook(hook, nil))

	cl, r1, w1 := newTestClient()
	cl.ID = "cl1"
	cl2, r2, w2 := newTestClient()
	cl2.ID = "cl2" // not subscribed: the hook adds it
	s.Clients.Add(cl)
	s.Clients.Add(cl2)
	require.True(t, s.Topics.Subscribe(cl.ID, packets.Subscription{Filter: "a/b/c"}))

	recv1, recv2 := make(chan []byte), make(chan []byte)
	go func() { buf, _ := io.ReadAll(r1); recv1 <- buf }()
	go func() { buf, _ := io.ReadAll(r2); recv2 <- buf }()

	go func() {
		s.publishToSubscribers(*packets.TPacketData[packets.Publish].Get(packets.TPublishBasic).Packet)
		time.Sleep(time.Millisecond)
		_ = w1.Close()
		_ = w2.Close()
	}()

	want := packets.TPacketData[packets.Publish].Get(packets.TPublishBasic).RawBytes
	require.Equal(t, want, <-recv1)
	require.Equal(t, want, <-recv2)
	require.Equal(t, 1, hook.calls)
}

func TestPublishRetainedToClientAddsMessagesFromHook(t *testing.T) {
	s := newServer()
	require.Equal(t, int64(1), s.Topics.RetainMessage(*packets.TPacketData[packets.Publish].Get(packets.TPublishRetainMqtt5).Packet))
	// The subscription doesn't match a/b/c; the hook adds its retained message.
	require.NoError(t, s.AddHook(&selectHook{retained: func(sub packets.Subscription, pks []packets.Packet) []packets.Packet {
		require.Equal(t, "d/e", sub.Filter)
		require.Empty(t, pks)
		return append(pks, s.Topics.Messages("a/b/c")...)
	}}, nil))

	cl, r, w := newTestClient()
	s.Clients.Add(cl)
	go func() {
		s.publishRetainedToClient(cl, packets.Subscription{Filter: "d/e"}, false)
		time.Sleep(time.Millisecond)
		_ = w.Close()
	}()

	buf, err := io.ReadAll(r)
	require.NoError(t, err)
	require.Equal(t, packets.TPacketData[packets.Publish].Get(packets.TPublishRetain).RawBytes, buf)
}

func TestPublishRetainedToClientDropsMessagesRemovedByHook(t *testing.T) {
	s := newServer()
	require.Equal(t, int64(1), s.Topics.RetainMessage(*packets.TPacketData[packets.Publish].Get(packets.TPublishRetainMqtt5).Packet))
	require.NoError(t, s.AddHook(&selectHook{retained: func(sub packets.Subscription, pks []packets.Packet) []packets.Packet {
		require.Len(t, pks, 1)
		return nil
	}}, nil))

	cl, r, w := newTestClient()
	s.Clients.Add(cl)
	go func() {
		s.publishRetainedToClient(cl, packets.Subscription{Filter: "a/b/c"}, false)
		time.Sleep(time.Millisecond)
		_ = w.Close()
	}()

	buf, err := io.ReadAll(r)
	require.NoError(t, err)
	require.Empty(t, buf)
}

func TestRetainedMessagesReadWhileRetaining(t *testing.T) {
	// Run with -race: scanning retained messages must not race with
	// RetainMessage changing a particle's retained path.
	x := NewTopicsIndex()
	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < 500; i++ {
			payload := []byte("x")
			if i%2 == 1 {
				payload = nil
			}
			x.RetainMessage(packets.Packet{TopicName: "a/b/c", Payload: payload, FixedHeader: packets.FixedHeader{Retain: true}})
		}
	}()
	for i := 0; i < 500; i++ {
		_ = x.Messages("a/+/c")
		_ = x.Messages("a/b/+")
	}
	<-done
}
