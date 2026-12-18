package settings

import (
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/regional"
)

func env(m map[string]string) func(string) (string, bool) {
	return func(k string) (string, bool) {
		v, ok := m[k]
		return v, ok
	}
}

func TestDefaults(t *testing.T) {
	s, err := LoadFrom(env(nil))
	if err != nil {
		t.Fatal(err)
	}
	if s.TCPAddress != ":1883" || s.TLSEnabled() || s.Persistence != PersistenceRetained ||
		s.TLSClientAuth != ClientAuthOptional || s.MaxMessageExpiry != 0 || s.ConfigRefresh != 5*time.Minute ||
		s.MaxPacketSize != 1<<20 || s.AllowAnonymous || len(s.J2735MaxAge) != 0 {
		t.Errorf("unexpected defaults: %+v", s)
	}
}

func TestOverrides(t *testing.T) {
	s, err := LoadFrom(env(map[string]string{
		"MQTT_BROKER_TCP_ADDRESS":        "",
		"MQTT_BROKER_TLS_CERT_FILE":      "/c.pem",
		"MQTT_BROKER_TLS_KEY_FILE":       "/k.pem",
		"MQTT_BROKER_TLS_CLIENT_AUTH":    "REQUIRED",
		"MQTT_BROKER_TLS_MIN_VERSION":    "1.3",
		"MQTT_BROKER_PERSISTENCE":        "full",
		"MQTT_BROKER_ALLOW_ANONYMOUS":    "true",
		"MQTT_BROKER_MAX_CLIENTS":        "5000",
		"MQTT_BROKER_CONFIG_DEBOUNCE":    "1s",
		"MQTT_BROKER_MAX_PACKET_SIZE":    "0",
		"MQTT_BROKER_MAX_SESSION_EXPIRY": "3600",
	}))
	if err != nil {
		t.Fatal(err)
	}
	if s.TCPAddress != "" || !s.TLSEnabled() || s.TLSClientAuth != ClientAuthRequired || s.TLSMinVersion != 0x0304 ||
		s.Persistence != PersistenceFull || !s.AllowAnonymous || s.MaxClients != 5000 ||
		s.ConfigDebounce != time.Second || s.MaxPacketSize != 0 || s.MaxSessionExpiry != 3600 {
		t.Errorf("overrides not applied: %+v", s)
	}
}

func TestInvalidValuesAreReported(t *testing.T) {
	_, err := LoadFrom(env(map[string]string{
		"MQTT_BROKER_TLS_CLIENT_AUTH":         "sometimes",
		"MQTT_BROKER_PERSISTENCE":             "disk",
		"MQTT_BROKER_MAX_QOS":                 "3",
		"MQTT_BROKER_TLS_CERT_FILE":           "/c.pem",
		"MQTT_BROKER_ALLOW_ANONYMOUS":         "maybe",
		"MQTT_BROKER_CONFIG_REFRESH_INTERVAL": "-1s",
	}))
	if err == nil {
		t.Fatal("expected errors")
	}
	for _, want := range []string{"TLS_CLIENT_AUTH", "PERSISTENCE", "MAX_QOS", "TLS_KEY_FILE", "ALLOW_ANONYMOUS", "CONFIG_REFRESH_INTERVAL"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("error %q doesn't mention %s", err, want)
		}
	}
}

func TestRegional(t *testing.T) {
	s, err := LoadFrom(env(nil))
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(s.Regional, regional.DefaultLayout()) {
		t.Errorf("default regional layout: %+v", s.Regional)
	}

	s, err = LoadFrom(env(map[string]string{
		"MQTT_BROKER_REGIONAL_PREFIXES": " vzimp/1/Regional , vzimp/1/RegionalStatic ,",
	}))
	if err != nil {
		t.Fatal(err)
	}
	want := regional.Layout{Prefixes: []string{"vzimp/1/Regional", "vzimp/1/RegionalStatic"}}
	if !reflect.DeepEqual(s.Regional, want) {
		t.Errorf("regional overrides: %+v", s.Regional)
	}

	s, err = LoadFrom(env(map[string]string{"MQTT_BROKER_REGIONAL_PREFIXES": ""}))
	if err != nil || s.Regional.Enabled() {
		t.Errorf("an empty prefix list must turn the feature off: %+v, %v", s.Regional, err)
	}

	_, err = LoadFrom(env(map[string]string{"MQTT_BROKER_REGIONAL_PREFIXES": "vzimp/+/Regional"}))
	if err == nil || !strings.Contains(err.Error(), "MQTT_BROKER_REGIONAL_PREFIXES") {
		t.Errorf("a prefix with a wildcard must be refused, got %v", err)
	}
}

func TestJ2735MaxAge(t *testing.T) {
	s, err := LoadFrom(env(map[string]string{"MQTT_BROKER_J2735_MAX_AGE": "BSM=2s,SPAT=5s"}))
	if err != nil {
		t.Fatal(err)
	}
	if len(s.J2735MaxAge) != 2 || s.J2735MaxAge["BSM"] != 2*time.Second || s.J2735MaxAge["SPAT"] != 5*time.Second {
		t.Errorf("unexpected age limits: %v", s.J2735MaxAge)
	}
	_, err = LoadFrom(env(map[string]string{"MQTT_BROKER_J2735_MAX_AGE": "BSM=invalid"}))
	if err == nil || !strings.Contains(err.Error(), "MQTT_BROKER_J2735_MAX_AGE") {
		t.Errorf("expected an age limit configuration error, got %v", err)
	}
}

func TestNoListener(t *testing.T) {
	if _, err := LoadFrom(env(map[string]string{"MQTT_BROKER_TCP_ADDRESS": ""})); err == nil {
		t.Error("a broker without listeners must not start")
	}
}
