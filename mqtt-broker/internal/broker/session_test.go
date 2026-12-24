package broker

import (
	"testing"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
)

func TestDisconnectDiscardsPersistentSession(t *testing.T) {
	s := mqtt.New(nil)
	defer s.Close()
	b := Broker{server: s}
	c := s.NewClient(nil, "test", "persistent", false)
	c.Properties.ProtocolVersion = 4
	s.Clients.Add(c)
	c.Stop(nil)
	if !b.Disconnect(c.ID) || b.Disconnect(c.ID) {
		t.Fatal("expected only the first delete to succeed")
	}
	if _, ok := s.Clients.Get(c.ID); ok {
		t.Fatal("the session is still there")
	}
}
