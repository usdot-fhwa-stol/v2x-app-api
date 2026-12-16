package broker

import (
	"math"
	"testing"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/settings"
)

func TestCapabilities(t *testing.T) {
	s, err := settings.LoadFrom(func(string) (string, bool) { return "", false })
	if err != nil {
		t.Fatal(err)
	}
	caps := capabilities(s)

	// paho clients can't parse acks that carry the PUBLISH's properties
	if !caps.Compatibilities.NoInheritedPropertiesOnAck {
		t.Error("acks must not inherit the PUBLISH's properties")
	}
	// Mochi's 24h default would delete retained messages that have no policy
	if caps.MaximumMessageExpiryInterval != 0 {
		t.Errorf("MaximumMessageExpiryInterval = %d, want 0 (no cap)", caps.MaximumMessageExpiryInterval)
	}
	if caps.MaximumClients != math.MaxInt64 {
		t.Errorf("MaximumClients = %d, want no limit by default", caps.MaximumClients)
	}
	if caps.ReceiveMaximum != s.ReceiveMaximum || caps.MaximumInflight != s.MaxInflight {
		t.Errorf("receive maximum %d / inflight %d not taken from the settings", caps.ReceiveMaximum, caps.MaximumInflight)
	}
}
