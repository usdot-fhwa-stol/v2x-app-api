package broker

import (
	"testing"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/hooks/storage/pebble"
)

func TestDisconnectDiscardsPersistentSession(t *testing.T) {
	s := mqtt.New(nil)
	store := new(pebble.Hook)
	if err := s.AddHook(store, &pebble.Options{Path: t.TempDir()}); err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	b := Broker{server: s}
	c := s.NewClient(nil, "test", "persistent", false)
	c.Properties.ProtocolVersion = 4
	s.Clients.Add(c)
	c.Stop(nil)
	store.OnDisconnect(c, nil, false)
	if clients, err := store.StoredClients(); err != nil || len(clients) != 1 {
		t.Fatalf("before delete: %d clients, err %v", len(clients), err)
	}
	if !b.Disconnect(c.ID) || b.Disconnect(c.ID) {
		t.Fatal("expected only the first delete to succeed")
	}
	if clients, err := store.StoredClients(); err != nil || len(clients) != 0 {
		t.Fatalf("after delete: %d clients, err %v", len(clients), err)
	}
}
