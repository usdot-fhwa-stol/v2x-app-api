// Package settings reads the broker's environment variables.
package settings

import (
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/regional"
)

// ClientAuth says whether the TLS listener asks for client certificates.
type ClientAuth string

const (
	ClientAuthNone     ClientAuth = "none"     // never ask for a certificate
	ClientAuthOptional ClientAuth = "optional" // ask; clients without one log in with a password
	ClientAuthRequired ClientAuth = "required" // every TLS client must log in with a certificate
)

// Persistence says what survives a broker restart.
type Persistence string

const (
	PersistenceNone     Persistence = "none"     // nothing; everything is in memory
	PersistenceRetained Persistence = "retained" // retained messages only
	PersistenceFull     Persistence = "full"     // retained messages, sessions, subscriptions and in-flight messages
)

// Settings is the broker configuration from the environment. Users, roles,
// ACL rules, certificates and retained message policies come from the
// database instead, and change at runtime.
type Settings struct {
	// Listeners. An empty address disables the listener.
	TCPAddress string // MQTT_BROKER_TCP_ADDRESS, default ":1883"
	TLSAddress string // MQTT_BROKER_TLS_ADDRESS, default ":8883"; needs a certificate and key
	WSAddress  string // MQTT_BROKER_WS_ADDRESS, default "" (MQTT over WebSocket)
	// AdminAddress serves health, metrics and the internal admin API.
	AdminAddress string // MQTT_BROKER_ADMIN_ADDRESS, default ":8081"
	// AdminToken protects /api/v1 on the admin listener. When empty, /api/v1 is disabled.
	AdminToken string // MQTT_BROKER_ADMIN_TOKEN

	// TLS
	TLSCertFile     string        // MQTT_BROKER_TLS_CERT_FILE (PEM, may include the chain)
	TLSKeyFile      string        // MQTT_BROKER_TLS_KEY_FILE
	TLSClientCAFile string        // MQTT_BROKER_TLS_CLIENT_CA_FILE: CAs trusted for client certificates, besides those in the database
	TLSClientAuth   ClientAuth    // MQTT_BROKER_TLS_CLIENT_AUTH: none, optional (default) or required
	TLSCNAuth       bool          // MQTT_BROKER_TLS_CN_AUTH: a CA-signed client certificate logs in as the user named by its common name
	TLSMinVersion   uint16        // MQTT_BROKER_TLS_MIN_VERSION: 1.2 (default) or 1.3
	TLSReload       time.Duration // MQTT_BROKER_TLS_RELOAD_INTERVAL: how often to check the certificate files for changes, default 1m

	// Authentication
	AllowAnonymous bool   // MQTT_BROKER_ALLOW_ANONYMOUS, default false
	AnonymousRole  string // MQTT_BROKER_ANONYMOUS_ROLE, default "anonymous": the role whose rules apply to anonymous clients

	// Database. DatabaseURL may be empty: the standard PG* variables apply.
	DatabaseURL    string        // MQTT_BROKER_DATABASE_URL
	ConfigRefresh  time.Duration // MQTT_BROKER_CONFIG_REFRESH_INTERVAL: full reload even without notifications, default 5m
	ConfigDebounce time.Duration // MQTT_BROKER_CONFIG_DEBOUNCE: wait for related changes before reloading, default 250ms
	StartupDBWait  time.Duration // MQTT_BROKER_STARTUP_DB_TIMEOUT: how long to wait for the database at start, default 2m

	// Storage
	Persistence     Persistence // MQTT_BROKER_PERSISTENCE: none, retained (default) or full
	DataDir         string      // MQTT_BROKER_DATA_DIR, default /data
	PersistenceSync bool        // MQTT_BROKER_PERSISTENCE_SYNC: fsync every write, default false

	// Limits and performance
	MaxClients             int64  // MQTT_BROKER_MAX_CLIENTS, default 0 (unlimited)
	MaxPacketSize          uint32 // MQTT_BROKER_MAX_PACKET_SIZE in bytes, default 1048576 (0 = no limit)
	MaxInflight            uint16 // MQTT_BROKER_MAX_INFLIGHT per client, default 8192
	ReceiveMaximum         uint16 // MQTT_BROKER_RECEIVE_MAXIMUM, default 1024
	MaxClientWritesPending int32  // MQTT_BROKER_MAX_CLIENT_WRITES_PENDING: messages queued per client before dropping, default 8192
	MaxSessionExpiry       uint32 // MQTT_BROKER_MAX_SESSION_EXPIRY seconds to keep a disconnected persistent session, default 86400
	MaxMessageExpiry       int64  // MQTT_BROKER_MAX_MESSAGE_EXPIRY seconds, default 0 (no limit)
	MaxQoS                 byte   // MQTT_BROKER_MAX_QOS, default 2
	ReadBufferSize         int    // MQTT_BROKER_READ_BUFFER_SIZE per client, default 4096
	WriteBufferSize        int    // MQTT_BROKER_WRITE_BUFFER_SIZE per client, default 4096
	SysTopicInterval       int64  // MQTT_BROKER_SYS_TOPIC_INTERVAL seconds between $SYS updates, default 10

	// Regional wide-area publishing (see internal/regional)
	//   MQTT_BROKER_REGIONAL_PREFIXES: comma-separated topic prefixes, default "vzimp/1/Regional"; empty turns it off
	//   MQTT_BROKER_REGIONAL_GEOHASH_LEVELS: geohash levels after the prefix, default 8
	//   MQTT_BROKER_REGIONAL_MIN_WIDE_LEVEL: shortest area a wide-area publish may cover, default 6
	Regional regional.Layout

	// Logging
	LogLevel  string // MQTT_BROKER_LOG_LEVEL: debug, info (default), warn or error
	LogFormat string // MQTT_BROKER_LOG_FORMAT: json (default) or text
}

// Load reads the settings from the environment.
func Load() (*Settings, error) {
	return LoadFrom(os.LookupEnv)
}

// LoadFrom reads the settings with lookup, which tests can stub.
func LoadFrom(lookup func(string) (string, bool)) (*Settings, error) {
	r := reader{lookup: lookup}
	s := &Settings{
		TCPAddress:   r.str("MQTT_BROKER_TCP_ADDRESS", ":1883"),
		TLSAddress:   r.str("MQTT_BROKER_TLS_ADDRESS", ":8883"),
		WSAddress:    r.str("MQTT_BROKER_WS_ADDRESS", ""),
		AdminAddress: r.str("MQTT_BROKER_ADMIN_ADDRESS", ":8081"),
		AdminToken:   r.str("MQTT_BROKER_ADMIN_TOKEN", ""),

		TLSCertFile:     r.str("MQTT_BROKER_TLS_CERT_FILE", ""),
		TLSKeyFile:      r.str("MQTT_BROKER_TLS_KEY_FILE", ""),
		TLSClientCAFile: r.str("MQTT_BROKER_TLS_CLIENT_CA_FILE", ""),
		TLSClientAuth:   ClientAuth(strings.ToLower(r.str("MQTT_BROKER_TLS_CLIENT_AUTH", string(ClientAuthOptional)))),
		TLSCNAuth:       r.boolean("MQTT_BROKER_TLS_CN_AUTH", false),
		TLSReload:       r.duration("MQTT_BROKER_TLS_RELOAD_INTERVAL", time.Minute),

		AllowAnonymous: r.boolean("MQTT_BROKER_ALLOW_ANONYMOUS", false),
		AnonymousRole:  r.str("MQTT_BROKER_ANONYMOUS_ROLE", "anonymous"),

		DatabaseURL:    r.str("MQTT_BROKER_DATABASE_URL", ""),
		ConfigRefresh:  r.duration("MQTT_BROKER_CONFIG_REFRESH_INTERVAL", 5*time.Minute),
		ConfigDebounce: r.duration("MQTT_BROKER_CONFIG_DEBOUNCE", 250*time.Millisecond),
		StartupDBWait:  r.duration("MQTT_BROKER_STARTUP_DB_TIMEOUT", 2*time.Minute),

		Persistence:     Persistence(strings.ToLower(r.str("MQTT_BROKER_PERSISTENCE", string(PersistenceRetained)))),
		DataDir:         r.str("MQTT_BROKER_DATA_DIR", "/data"),
		PersistenceSync: r.boolean("MQTT_BROKER_PERSISTENCE_SYNC", false),

		MaxClients:             r.int64("MQTT_BROKER_MAX_CLIENTS", 0, 0, 1<<62),
		MaxPacketSize:          uint32(r.int64("MQTT_BROKER_MAX_PACKET_SIZE", 1<<20, 0, 268435455)),
		MaxInflight:            uint16(r.int64("MQTT_BROKER_MAX_INFLIGHT", 8192, 1, 65535)),
		ReceiveMaximum:         uint16(r.int64("MQTT_BROKER_RECEIVE_MAXIMUM", 1024, 1, 65535)),
		MaxClientWritesPending: int32(r.int64("MQTT_BROKER_MAX_CLIENT_WRITES_PENDING", 8192, 1, 1<<24)),
		MaxSessionExpiry:       uint32(r.int64("MQTT_BROKER_MAX_SESSION_EXPIRY", 86400, 0, 4294967295)),
		MaxMessageExpiry:       r.int64("MQTT_BROKER_MAX_MESSAGE_EXPIRY", 0, 0, 4294967295),
		MaxQoS:                 byte(r.int64("MQTT_BROKER_MAX_QOS", 2, 0, 2)),
		ReadBufferSize:         int(r.int64("MQTT_BROKER_READ_BUFFER_SIZE", 4096, 512, 1<<20)),
		WriteBufferSize:        int(r.int64("MQTT_BROKER_WRITE_BUFFER_SIZE", 4096, 512, 1<<20)),
		SysTopicInterval:       r.int64("MQTT_BROKER_SYS_TOPIC_INTERVAL", 10, 1, 3600),

		Regional: regional.Layout{
			Prefixes:      splitList(r.str("MQTT_BROKER_REGIONAL_PREFIXES", strings.Join(regional.DefaultLayout().Prefixes, ","))),
			GeohashLevels: int(r.int64("MQTT_BROKER_REGIONAL_GEOHASH_LEVELS", int64(regional.DefaultLayout().GeohashLevels), 2, 12)),
			MinWideLevel:  int(r.int64("MQTT_BROKER_REGIONAL_MIN_WIDE_LEVEL", int64(regional.DefaultLayout().MinWideLevel), 1, 11)),
		},

		LogLevel:  strings.ToLower(r.str("MQTT_BROKER_LOG_LEVEL", "info")),
		LogFormat: strings.ToLower(r.str("MQTT_BROKER_LOG_FORMAT", "json")),
	}

	switch v := r.str("MQTT_BROKER_TLS_MIN_VERSION", "1.2"); v {
	case "1.2":
		s.TLSMinVersion = 0x0303
	case "1.3":
		s.TLSMinVersion = 0x0304
	default:
		r.errs = append(r.errs, fmt.Errorf("MQTT_BROKER_TLS_MIN_VERSION must be 1.2 or 1.3, not %q", v))
	}

	switch s.TLSClientAuth {
	case ClientAuthNone, ClientAuthOptional, ClientAuthRequired:
	default:
		r.errs = append(r.errs, fmt.Errorf("MQTT_BROKER_TLS_CLIENT_AUTH must be none, optional or required, not %q", s.TLSClientAuth))
	}
	switch s.Persistence {
	case PersistenceNone, PersistenceRetained, PersistenceFull:
	default:
		r.errs = append(r.errs, fmt.Errorf("MQTT_BROKER_PERSISTENCE must be none, retained or full, not %q", s.Persistence))
	}
	if err := s.Regional.Validate(); err != nil {
		r.errs = append(r.errs, fmt.Errorf("MQTT_BROKER_REGIONAL_*: %w", err))
	}
	if (s.TLSCertFile == "") != (s.TLSKeyFile == "") {
		r.errs = append(r.errs, errors.New("set both MQTT_BROKER_TLS_CERT_FILE and MQTT_BROKER_TLS_KEY_FILE, or neither"))
	}
	if s.TCPAddress == "" && s.WSAddress == "" && (s.TLSAddress == "" || s.TLSCertFile == "") {
		r.errs = append(r.errs, errors.New("no MQTT listener is enabled"))
	}
	return s, errors.Join(r.errs...)
}

// TLSEnabled reports whether the TLS listener runs.
func (s *Settings) TLSEnabled() bool {
	return s.TLSAddress != "" && s.TLSCertFile != ""
}

// splitList splits a comma-separated value, dropping empty items.
func splitList(v string) []string {
	var out []string
	for _, item := range strings.Split(v, ",") {
		if item = strings.TrimSpace(item); item != "" {
			out = append(out, item)
		}
	}
	return out
}

type reader struct {
	lookup func(string) (string, bool)
	errs   []error
}

func (r *reader) str(key, def string) string {
	if v, ok := r.lookup(key); ok {
		return strings.TrimSpace(v)
	}
	return def
}

func (r *reader) boolean(key string, def bool) bool {
	v := r.str(key, "")
	if v == "" {
		return def
	}
	b, err := strconv.ParseBool(v)
	if err != nil {
		r.errs = append(r.errs, fmt.Errorf("%s must be true or false, not %q", key, v))
		return def
	}
	return b
}

func (r *reader) int64(key string, def, minimum, maximum int64) int64 {
	v := r.str(key, "")
	if v == "" {
		return def
	}
	n, err := strconv.ParseInt(v, 10, 64)
	if err != nil || n < minimum || n > maximum {
		r.errs = append(r.errs, fmt.Errorf("%s must be a whole number from %d to %d, not %q", key, minimum, maximum, v))
		return def
	}
	return n
}

func (r *reader) duration(key string, def time.Duration) time.Duration {
	v := r.str(key, "")
	if v == "" {
		return def
	}
	d, err := time.ParseDuration(v)
	if err != nil || d <= 0 {
		r.errs = append(r.errs, fmt.Errorf("%s must be a positive duration such as 30s or 5m, not %q", key, v))
		return def
	}
	return d
}
