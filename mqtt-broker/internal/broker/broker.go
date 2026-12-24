// Package broker assembles the MQTT server, its hooks and listeners, and the
// configuration reload loop.
package broker

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"log/slog"
	"math"
	"net"
	"os"
	"path/filepath"
	"sort"
	"sync/atomic"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/hooks/storage/pebble"
	"github.com/usdot-fhwa-stol/server/v2/listeners"
	"github.com/usdot-fhwa-stol/server/v2/packets"
	"github.com/usdot-fhwa-stol/server/v2/system"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/auth"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/clientstats"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/freshness"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/metrics"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/regional"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/reload"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/retention"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/settings"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/store"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/tlsconf"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// Version is the broker build version, set with -ldflags at build time.
var Version = "dev"

// Listener IDs.
const (
	ListenerTCP = "tcp"
	ListenerTLS = "tls"
	ListenerWS  = "ws"
)

// Broker is a running MQTT broker.
type Broker struct {
	settings  *settings.Settings
	log       *slog.Logger
	server    *mqtt.Server
	auth      *auth.Hook
	traffic   *clientstats.Hook
	retention *retention.Hook
	freshness *freshness.Hook
	config    *reload.Manager
	keys      *kcauth.Keys
	metrics   *metrics.Metrics
	db        configStore
	tls       *tlsconf.Reloader
	listeners []string
	wsStopped chan struct{} // closed when the WebSocket listener stops; nil without one
	ready     atomic.Bool
}

// configStore is what the broker needs from *store.Store.
type configStore interface {
	reload.Loader
	Listen(ctx context.Context, changed func())
	Close()
}

// capabilities turns the settings into Mochi's server capabilities.
func capabilities(s *settings.Settings) *mqtt.Capabilities {
	caps := mqtt.NewDefaultServerCapabilities()
	caps.MaximumClients = s.MaxClients
	if caps.MaximumClients == 0 {
		caps.MaximumClients = math.MaxInt64
	}
	caps.MaximumPacketSize = s.MaxPacketSize
	caps.MaximumInflight = s.MaxInflight
	caps.ReceiveMaximum = s.ReceiveMaximum
	caps.MaximumClientWritesPending = s.MaxClientWritesPending
	caps.MaximumSessionExpiryInterval = s.MaxSessionExpiry
	// 0 means no broker-wide cap. Mochi's default (24h) would also delete every
	// retained message after a day, overriding the retained message policies.
	caps.MaximumMessageExpiryInterval = s.MaxMessageExpiry
	caps.MaximumQos = s.MaxQoS
	// By default Mochi copies a PUBLISH's properties, user properties included,
	// onto its PUBACK/PUBREC. The MQTT 5 spec doesn't allow that, and paho
	// clients fail to parse the result.
	caps.Compatibilities.NoInheritedPropertiesOnAck = true
	return caps
}

// New builds the broker. It binds the TCP and TLS ports, so that a port in use
// fails at once, but connections wait there until Run starts serving them.
func New(ctx context.Context, s *settings.Settings, log *slog.Logger) (*Broker, error) {
	db, err := store.Open(ctx, s.DatabaseURL, log)
	if err != nil {
		return nil, err
	}
	return newBroker(s, db, log)
}

func newBroker(s *settings.Settings, db configStore, log *slog.Logger) (*Broker, error) {
	server := mqtt.New(&mqtt.Options{
		Capabilities:             capabilities(s),
		ClientNetReadBufferSize:  s.ReadBufferSize,
		ClientNetWriteBufferSize: s.WriteBufferSize,
		SysTopicResendInterval:   s.SysTopicInterval,
		Logger:                   newMochiLogger(log),
	})

	b := &Broker{settings: s, log: log, server: server, db: db}
	b.metrics = metrics.New(b.info)
	b.config = reload.NewManager(db, s.ConfigDebounce, s.ConfigRefresh, log)
	b.config.OnResult(b.metrics.ConfigReload)

	b.keys = kcauth.NewKeys(s.JWKSURL, filepath.Join(s.DataDir, "jwks.json"), log)
	b.keys.OnRefresh(b.metrics.JWKSRefresh)
	b.metrics.RegisterJWKS(b.keys.Status)

	if len(s.J2735MaxAge) > 0 {
		b.freshness = freshness.NewHook(s.J2735MaxAge, b.metrics)
	}
	b.auth = auth.NewHook(server, b.config.Current, kcauth.NewValidator(s.JWTIssuer, b.keys), auth.Options{
		AllowAnonymous: s.AllowAnonymous,
		AnonymousRole:  s.AnonymousRole,
		CheckWill:      b.freshness.CheckWill,
		WideArea:       s.Regional.WideArea,
	}, b.metrics, log)
	if err := server.AddHook(b.auth, nil); err != nil {
		return nil, fmt.Errorf("add auth hook: %w", err)
	}
	b.traffic = clientstats.NewHook(b.metrics)
	if err := server.AddHook(b.traffic, nil); err != nil {
		return nil, fmt.Errorf("add client stats hook: %w", err)
	}

	if s.Persistence != settings.PersistenceNone {
		path := filepath.Join(s.DataDir, "pebble")
		if err := os.MkdirAll(path, 0o750); err != nil {
			return nil, fmt.Errorf("create data directory: %w", err)
		}
		mode := pebble.NoSync
		if s.PersistenceSync {
			mode = pebble.Sync
		}
		if err := server.AddHook(&retainedOnly{new(pebble.Hook)}, &pebble.Options{Path: path, Mode: mode}); err != nil {
			return nil, fmt.Errorf("open message store in %s: %w", path, err)
		}
		log.Info("persistence enabled", "mode", s.Persistence, "path", path, "sync", s.PersistenceSync)
	}

	b.retention = retention.NewHook(server, b.metrics.RetainedExpired)
	if err := server.AddHook(b.retention, nil); err != nil {
		return nil, fmt.Errorf("add retention hook: %w", err)
	}

	if s.Regional.Enabled() {
		hook := regional.NewHook(server, s.Regional, b.metrics, log)
		if err := server.AddHook(hook, nil); err != nil {
			return nil, fmt.Errorf("add regional hook: %w", err)
		}
		log.Info("regional wide-area publishing enabled", "prefixes", s.Regional.Prefixes,
			"min_precision", s.Regional.MinPrecision, "max_precision", s.Regional.MaxPrecision)
	}

	if b.freshness != nil {
		if err := server.AddHook(b.freshness, nil); err != nil {
			return nil, fmt.Errorf("add J2735 freshness hook: %w", err)
		}
		log.Info("J2735 age limits enabled", "limits", s.J2735MaxAge)
	}

	b.config.OnChange(func(old, cur *snapshot.Snapshot) {
		b.auth.ConfigChanged(old, cur)
		b.retention.SetPolicies(cur.Retention)
		b.metrics.ConfigVersion.Set(float64(cur.Version))
	})

	if err := b.addListeners(); err != nil {
		return nil, err
	}
	return b, nil
}

func (b *Broker) addListeners() error {
	s := b.settings
	add := func(l listeners.Listener, desc string) error {
		if err := b.server.AddListener(l); err != nil {
			return fmt.Errorf("listen %s: %w", desc, err)
		}
		b.listeners = append(b.listeners, desc)
		return nil
	}
	if s.TCPAddress != "" {
		if err := add(listeners.NewTCP(listeners.Config{ID: ListenerTCP, Address: s.TCPAddress}), "mqtt://"+s.TCPAddress); err != nil { // NOSONAR: configurable internal/dev TCP listener description
			return err
		}
	}
	if s.TLSEnabled() {
		r, err := tlsconf.NewReloader(s.TLSCertFile, s.TLSKeyFile, b.log)
		if err != nil {
			return err
		}
		b.tls = r
		cfg := tlsconf.ServerConfig(s, r)
		if err := add(listeners.NewTCP(listeners.Config{ID: ListenerTLS, Address: s.TLSAddress, TLSConfig: cfg}), "mqtts://"+s.TLSAddress); err != nil {
			return err
		}
	}
	if s.WSAddress != "" {
		l := &wsListener{
			Websocket: listeners.NewWebsocket(listeners.Config{ID: ListenerWS, Address: s.WSAddress}),
			stopped:   make(chan struct{}),
		}
		if err := add(l, "ws://"+s.WSAddress); err != nil { // NOSONAR: opt-in WebSocket listener description (disabled by default)
			return err
		}
		b.wsStopped = l.stopped
	}
	return nil
}

// wsListener makes a WebSocket port that can't be bound an error. Mochi binds it
// in Serve, where a failure is only logged.
type wsListener struct {
	*listeners.Websocket
	stopped chan struct{}
}

// Init checks that the address can be bound.
func (l *wsListener) Init(log *slog.Logger) error {
	ln, err := net.Listen("tcp", l.Address())
	if err != nil {
		return err
	}
	if err := ln.Close(); err != nil {
		return err
	}
	return l.Websocket.Init(log)
}

// Serve closes stopped when it returns, in case the address was taken after Init.
func (l *wsListener) Serve(establish listeners.EstablishFn) {
	defer close(l.stopped)
	l.Websocket.Serve(establish)
}

// Run loads the configuration, starts listening, and blocks until ctx ends.
func (b *Broker) Run(ctx context.Context) error {
	defer b.db.Close()

	go b.keys.Run(ctx) // the broker also starts, and is ready, while Keycloak is down

	initCtx, cancel := context.WithTimeout(ctx, b.settings.StartupDBWait)
	err := b.config.LoadInitial(initCtx)
	cancel()
	if err != nil {
		return err
	}

	if err := b.server.Serve(); err != nil {
		return fmt.Errorf("start MQTT server: %w", err)
	}
	// Retained messages restored from storage need deadlines.
	b.retention.Rescan()

	go b.config.Run(ctx)
	go b.db.Listen(ctx, b.config.Trigger)
	go b.retention.Run(ctx)
	if b.tls != nil {
		go b.tls.Run(ctx, b.settings.TLSReload)
	}
	b.ready.Store(true)
	b.log.Info("MQTT broker ready", "version", Version, "listeners", b.listeners)

	select {
	case <-ctx.Done():
	case <-b.wsStopped:
		err = errors.New("the WebSocket listener stopped")
	}
	b.ready.Store(false)
	b.log.Info("MQTT broker shutting down")
	return errors.Join(err, b.server.Close())
}

// Metrics returns the metrics registry holder.
func (b *Broker) Metrics() *metrics.Metrics { return b.metrics }

// Ready reports whether the broker has its configuration and is listening.
func (b *Broker) Ready() bool { return b.ready.Load() }

// retainedOnly persists retained messages only. Sessions, subscriptions and
// in-flight messages stay in memory, which keeps the write path free of disk
// I/O for ordinary publishes.
type retainedOnly struct {
	*pebble.Hook
}

func (r *retainedOnly) ID() string { return "pebble-retained" }

func (r *retainedOnly) Provides(b byte) bool {
	return b == mqtt.OnRetainMessage || b == mqtt.OnRetainedExpired || b == mqtt.StoredRetainedMessages
}

// ---------------------------------------------------------------- admin view

// Status summarises the broker.
type Status struct {
	Version             string    `json:"version"`
	StartedAt           time.Time `json:"startedAt"`
	UptimeSeconds       int64     `json:"uptimeSeconds"`
	ClientsConnected    int64     `json:"clientsConnected"`
	ClientsDisconnected int64     `json:"clientsDisconnected"`
	ClientsMaximum      int64     `json:"clientsMaximum"`
	Subscriptions       int64     `json:"subscriptions"`
	RetainedMessages    int64     `json:"retainedMessages"`
	RetainedScheduled   int       `json:"retainedMessagesWithExpiry"`
	InflightMessages    int64     `json:"inflightMessages"`
	MessagesReceived    int64     `json:"messagesReceived"`
	MessagesSent        int64     `json:"messagesSent"`
	MessagesDropped     int64     `json:"messagesDropped"`
	BytesReceived       int64     `json:"bytesReceived"`
	BytesSent           int64     `json:"bytesSent"`
	ConfigVersion       uint64    `json:"configVersion"`
	ConfigLoadedAt      time.Time `json:"configLoadedAt"`
	Listeners           []string  `json:"listeners"`
}

// info returns Mochi's counters. Mochi counts its own $SYS topics as retained
// messages; here they are left out.
func (b *Broker) info() *system.Info {
	info := b.server.Info.Clone()
	topics := b.server.Topics
	info.Retained = int64(topics.Retained.Len() - len(topics.Messages(mqtt.SysPrefix+"/#")))
	return info
}

// Status returns the broker status.
func (b *Broker) Status() Status {
	info := b.info()
	st := Status{
		Version:             Version,
		StartedAt:           time.Unix(info.Started, 0).UTC(),
		UptimeSeconds:       time.Now().Unix() - info.Started,
		ClientsConnected:    info.ClientsConnected,
		ClientsDisconnected: info.ClientsDisconnected,
		ClientsMaximum:      info.ClientsMaximum,
		Subscriptions:       info.Subscriptions,
		RetainedMessages:    info.Retained,
		RetainedScheduled:   b.retention.Scheduled(),
		InflightMessages:    info.Inflight,
		MessagesReceived:    info.MessagesReceived,
		MessagesSent:        info.MessagesSent,
		MessagesDropped:     info.MessagesDropped,
		BytesReceived:       info.BytesReceived,
		BytesSent:           info.BytesSent,
		Listeners:           b.listeners,
	}
	if snap := b.config.Current(); snap != nil {
		st.ConfigVersion = snap.Version
		st.ConfigLoadedAt = snap.LoadedAt.UTC()
	}
	return st
}

// Subscription is one of a client's subscriptions.
type Subscription struct {
	Filter string `json:"filter"`
	QoS    byte   `json:"qos"`
}

// Client describes a connected client or the session of a disconnected one.
// Anonymous clients have no username, subject or token expiry.
type Client struct {
	ClientID          string         `json:"clientId"`
	Username          string         `json:"username,omitempty"`
	Subject           string         `json:"subject,omitempty"` // the token's sub; what the denylist takes
	AuthMethod        string         `json:"authMethod,omitempty"`
	Connected         bool           `json:"connected"`
	TokenExpiresAt    *time.Time     `json:"tokenExpiresAt,omitempty"`
	ConnectedAt       *time.Time     `json:"connectedAt,omitempty"`
	DisconnectedAt    *time.Time     `json:"disconnectedAt,omitempty"`
	RemoteAddress     string         `json:"remoteAddress,omitempty"`
	Listener          string         `json:"listener"`
	ProtocolVersion   byte           `json:"protocolVersion"`
	CleanSession      bool           `json:"cleanSession"`
	SubscriptionCount int            `json:"subscriptionCount"`
	InflightMessages  int            `json:"inflightMessages"`
	MessagesReceived  int64          `json:"messagesReceived"`
	MessagesSent      int64          `json:"messagesSent"`
	BytesReceived     int64          `json:"bytesReceived"`
	BytesSent         int64          `json:"bytesSent"`
	MessagesDropped   int64          `json:"messagesDropped"`
	Subscriptions     []Subscription `json:"subscriptions,omitempty"`
}

func (b *Broker) describe(cl *mqtt.Client, withSubs bool) Client {
	c := Client{
		ClientID:          cl.ID,
		Username:          string(cl.Properties.Username),
		Connected:         !cl.Closed(),
		RemoteAddress:     cl.Net.Remote,
		Listener:          cl.Net.Listener,
		ProtocolVersion:   cl.Properties.ProtocolVersion,
		CleanSession:      cl.Properties.Clean,
		SubscriptionCount: cl.State.Subscriptions.Len(),
		InflightMessages:  cl.State.Inflight.Len(),
	}
	if b.traffic != nil {
		t := b.traffic.Totals(cl.ID)
		c.MessagesReceived = t.MessagesReceived
		c.MessagesSent = t.MessagesSent
		c.BytesReceived = t.BytesReceived
		c.BytesSent = t.BytesSent
		c.MessagesDropped = t.MessagesDropped
	}
	if s, ok := b.auth.Session(cl); ok {
		c.AuthMethod = s.Method
		c.Subject = s.Subject
		if !s.ExpiresAt.IsZero() {
			t := s.ExpiresAt.UTC()
			c.TokenExpiresAt = &t
		}
		t := s.ConnectedAt.UTC()
		c.ConnectedAt = &t
	}
	if stop := cl.StopTime(); stop > 0 {
		t := time.Unix(stop, 0).UTC()
		c.DisconnectedAt = &t
	}
	if withSubs {
		for _, sub := range cl.State.Subscriptions.GetAll() {
			c.Subscriptions = append(c.Subscriptions, Subscription{Filter: sub.Filter, QoS: sub.Qos})
		}
		sort.Slice(c.Subscriptions, func(i, j int) bool { return c.Subscriptions[i].Filter < c.Subscriptions[j].Filter })
	}
	return c
}

// Clients lists clients sorted by ID, optionally only one user's, up to limit.
// It returns the number that matched.
func (b *Broker) Clients(username string, limit int) ([]Client, int) {
	all := b.server.Clients.GetAll()
	ids := make([]string, 0, len(all))
	for id, cl := range all {
		if cl.Net.Inline || (username != "" && string(cl.Properties.Username) != username) {
			continue
		}
		ids = append(ids, id)
	}
	sort.Strings(ids)
	out := make([]Client, 0, min(limit, len(ids)))
	for _, id := range ids[:min(limit, len(ids))] {
		out = append(out, b.describe(all[id], false))
	}
	return out, len(ids)
}

// Rejection describes a recent J2735 publish rejection. A rejected MQTT 5 client stays
// connected; an MQTT 3 client is disconnected.
type Rejection = freshness.Rejection

// Rejections returns recent J2735 rejections newest-first, optionally filtered
// by username, up to limit, and the total matching count.
func (b *Broker) Rejections(username string, limit int) ([]Rejection, int) {
	return b.freshness.RecentRejections(username, limit)
}

// Client returns one client with its subscriptions.
func (b *Broker) Client(id string) (Client, bool) {
	cl, ok := b.server.Clients.Get(id)
	if !ok || cl.Net.Inline {
		return Client{}, false
	}
	return b.describe(cl, true), true
}

// Disconnect disconnects a client and, if its session is persistent, removes
// the session too. It reports whether the client existed.
func (b *Broker) Disconnect(id string) bool {
	cl, ok := b.server.Clients.Get(id)
	if !ok || cl.Net.Inline {
		return false
	}
	if !cl.Closed() {
		auth.Disconnect(b.server, cl, packets.ErrAdministrativeAction)
	}
	b.server.DiscardSession(cl)
	return true
}

// RetainedMessage describes a retained message.
type RetainedMessage struct {
	Topic       string     `json:"topic"`
	PayloadSize int        `json:"payloadSize"`
	QoS         byte       `json:"qos"`
	PublishedAt *time.Time `json:"publishedAt,omitempty"`
	ExpiresAt   *time.Time `json:"expiresAt,omitempty"`
	Payload     string     `json:"payloadBase64,omitempty"`
}

// Retained lists retained messages whose topic matches filter, sorted by
// topic, up to limit. It returns the number that matched.
func (b *Broker) Retained(filter string, limit int, withPayload bool) ([]RetainedMessage, int) {
	all := b.server.Topics.Retained.GetAll()
	topics := make([]string, 0, len(all))
	for t := range all {
		if topic.Match(filter, t) {
			topics = append(topics, t)
		}
	}
	sort.Strings(topics)
	out := make([]RetainedMessage, 0, min(limit, len(topics)))
	for _, t := range topics[:min(limit, len(topics))] {
		pk := all[t]
		m := RetainedMessage{Topic: t, PayloadSize: len(pk.Payload), QoS: pk.FixedHeader.Qos}
		if pk.Created > 0 {
			at := time.Unix(pk.Created, 0).UTC()
			m.PublishedAt = &at
		}
		if at, ok := b.retention.ExpiresAt(t); ok {
			at = at.UTC()
			m.ExpiresAt = &at
		}
		if withPayload {
			m.Payload = base64.StdEncoding.EncodeToString(pk.Payload)
		}
		out = append(out, m)
	}
	return out, len(topics)
}

// DeleteRetained deletes the retained message on a topic and reports whether
// there was one.
func (b *Broker) DeleteRetained(topicName string) bool {
	return b.server.DeleteRetained(topicName, nil)
}

// ReloadConfig reloads the configuration now.
func (b *Broker) ReloadConfig(ctx context.Context) (uint64, error) {
	snap, err := b.config.Reload(ctx)
	if err != nil {
		return 0, err
	}
	return snap.Version, nil
}
