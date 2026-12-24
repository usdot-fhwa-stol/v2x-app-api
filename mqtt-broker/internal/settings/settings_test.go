package settings

import (
	"maps"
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

// withRequired adds the settings that have no default.
func withRequired(m map[string]string) map[string]string {
	out := map[string]string{
		"MQTT_BROKER_JWT_ISSUER": "https://keycloak.example/realms/v2x-app",
		"MQTT_BROKER_JWKS_URL":   "http://keycloak:8080/realms/v2x-app/protocol/openid-connect/certs",
	}
	maps.Copy(out, m)
	return out
}

func TestDefaults(t *testing.T) {
	s, err := LoadFrom(env(withRequired(nil)))
	if err != nil {
		t.Fatal(err)
	}
	if s.TCPAddress != ":1883" || s.TLSEnabled() || s.Persistence != PersistenceRetained ||
		s.MaxMessageExpiry != 0 || s.ConfigRefresh != 5*time.Minute ||
		s.MaxPacketSize != 1<<20 || s.AllowAnonymous || len(s.J2735MaxAge) != 0 {
		t.Errorf("unexpected defaults: %+v", s)
	}
}

func TestOverrides(t *testing.T) {
	s, err := LoadFrom(env(withRequired(map[string]string{
		"MQTT_BROKER_TCP_ADDRESS":        "",
		"MQTT_BROKER_TLS_CERT_FILE":      "/c.pem",
		"MQTT_BROKER_TLS_KEY_FILE":       "/k.pem",
		"MQTT_BROKER_TLS_MIN_VERSION":    "1.3",
		"MQTT_BROKER_PERSISTENCE":        "none",
		"MQTT_BROKER_ALLOW_ANONYMOUS":    "true",
		"MQTT_BROKER_MAX_CLIENTS":        "5000",
		"MQTT_BROKER_CONFIG_DEBOUNCE":    "1s",
		"MQTT_BROKER_MAX_PACKET_SIZE":    "0",
		"MQTT_BROKER_MAX_SESSION_EXPIRY": "3600",
	})))
	if err != nil {
		t.Fatal(err)
	}
	if s.TCPAddress != "" || !s.TLSEnabled() || s.TLSMinVersion != 0x0304 ||
		s.Persistence != PersistenceNone || !s.AllowAnonymous || s.MaxClients != 5000 ||
		s.ConfigDebounce != time.Second || s.MaxPacketSize != 0 || s.MaxSessionExpiry != 3600 {
		t.Errorf("overrides not applied: %+v", s)
	}
}

func TestInvalidValuesAreReported(t *testing.T) {
	_, err := LoadFrom(env(map[string]string{
		"MQTT_BROKER_PERSISTENCE":             "disk",
		"MQTT_BROKER_MAX_QOS":                 "3",
		"MQTT_BROKER_TLS_CERT_FILE":           "/c.pem",
		"MQTT_BROKER_ALLOW_ANONYMOUS":         "maybe",
		"MQTT_BROKER_CONFIG_REFRESH_INTERVAL": "-1s",
	}))
	if err == nil {
		t.Fatal("expected errors")
	}
	for _, want := range []string{"JWT_ISSUER", "JWKS_URL", "PERSISTENCE", "MAX_QOS", "TLS_KEY_FILE", "ALLOW_ANONYMOUS", "CONFIG_REFRESH_INTERVAL"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("error %q doesn't mention %s", err, want)
		}
	}
}

func TestRegional(t *testing.T) {
	s, err := LoadFrom(env(withRequired(nil)))
	if err != nil {
		t.Fatal(err)
	}
	if want := (regional.Layout{MinPrecision: 6, MaxPrecision: 8}); !reflect.DeepEqual(s.Regional, want) || s.Regional.Enabled() {
		t.Errorf("wide-area publishing must be off by default: %+v", s.Regional)
	}

	s, err = LoadFrom(env(withRequired(map[string]string{
		"MQTT_BROKER_REGIONAL_PREFIXES":      " region/v1 , region/v2 ,",
		"MQTT_BROKER_REGIONAL_MIN_PRECISION": "4",
		"MQTT_BROKER_REGIONAL_MAX_PRECISION": "7",
	})))
	if err != nil {
		t.Fatal(err)
	}
	want := regional.Layout{Prefixes: []string{"region/v1", "region/v2"}, MinPrecision: 4, MaxPrecision: 7}
	if !reflect.DeepEqual(s.Regional, want) {
		t.Errorf("regional overrides: %+v", s.Regional)
	}

	for key, value := range map[string]string{
		"MQTT_BROKER_REGIONAL_PREFIXES":      "region/+/v1",
		"MQTT_BROKER_REGIONAL_MIN_PRECISION": "9", // above the default maximum
		"MQTT_BROKER_REGIONAL_MAX_PRECISION": "13",
	} {
		if _, err = LoadFrom(env(withRequired(map[string]string{key: value}))); err == nil || !strings.Contains(err.Error(), "MQTT_BROKER_REGIONAL_") {
			t.Errorf("%s=%s: got %v, want an error", key, value, err)
		}
	}
}

func TestJ2735MaxAge(t *testing.T) {
	s, err := LoadFrom(env(withRequired(map[string]string{"MQTT_BROKER_J2735_MAX_AGE": "BSM=2s,SPAT=5s"})))
	if err != nil {
		t.Fatal(err)
	}
	if len(s.J2735MaxAge) != 2 || s.J2735MaxAge["BSM"] != 2*time.Second || s.J2735MaxAge["SPAT"] != 5*time.Second {
		t.Errorf("unexpected age limits: %v", s.J2735MaxAge)
	}
	_, err = LoadFrom(env(withRequired(map[string]string{"MQTT_BROKER_J2735_MAX_AGE": "BSM=invalid"})))
	if err == nil || !strings.Contains(err.Error(), "MQTT_BROKER_J2735_MAX_AGE") {
		t.Errorf("expected an age limit configuration error, got %v", err)
	}
}

func TestNoListener(t *testing.T) {
	if _, err := LoadFrom(env(withRequired(map[string]string{"MQTT_BROKER_TCP_ADDRESS": ""}))); err == nil {
		t.Error("a broker without listeners must not start")
	}
}

func TestFullPersistenceIsRefused(t *testing.T) {
	_, err := LoadFrom(env(withRequired(map[string]string{"MQTT_BROKER_PERSISTENCE": "full"})))
	if err == nil || !strings.Contains(err.Error(), "MQTT_BROKER_PERSISTENCE=full") {
		t.Errorf("error = %v", err)
	}
}

func TestJWKSURLMustBeHTTP(t *testing.T) {
	for _, u := range []string{"", "keycloak:8080/certs", "file:///certs.json", "http://"} {
		if _, err := LoadFrom(env(withRequired(map[string]string{"MQTT_BROKER_JWKS_URL": u}))); err == nil {
			t.Errorf("%q accepted", u)
		}
	}
}
