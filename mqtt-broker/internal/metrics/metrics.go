// Package metrics exposes broker metrics in the Prometheus format.
package metrics

import (
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"

	"github.com/usdot-fhwa-stol/server/v2/system"
)

const namespace = "mqtt_broker"

// Metrics holds the broker's own counters and a registry to serve.
type Metrics struct {
	Registry *prometheus.Registry

	authResults      *prometheus.CounterVec
	aclDenied        *prometheus.CounterVec
	retainedExpired  prometheus.Counter
	configReloads    *prometheus.CounterVec
	widePublishes    prometheus.Counter
	wideAdded        prometheus.Counter
	regionalRejected prometheus.Counter
	j2735Rejected    *prometheus.CounterVec
	wideRetained     *prometheus.CounterVec
	jwksRefreshes    *prometheus.CounterVec
	listenerBytesIn  *prometheus.CounterVec
	listenerBytesOut *prometheus.CounterVec
	listenerPubsIn   *prometheus.CounterVec
	listenerPubsOut  *prometheus.CounterVec
	disconnects      *prometheus.CounterVec
	ConfigVersion    prometheus.Gauge
}

// New registers the metrics. info returns the broker's current counters.
func New(info func() *system.Info) *Metrics {
	reg := prometheus.NewRegistry()
	m := &Metrics{
		Registry: reg,
		authResults: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "auth_attempts_total",
			Help: "Client authentication attempts by method and result.",
		}, []string{"method", "result"}),
		aclDenied: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "acl_denied_total",
			Help: "Publishes, subscriptions and deliveries refused by ACL rules.",
		}, []string{"action"}),
		retainedExpired: prometheus.NewCounter(prometheus.CounterOpts{
			Namespace: namespace, Name: "retained_expired_total",
			Help: "Retained messages deleted by a retained message policy.",
		}),
		configReloads: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "config_reloads_total",
			Help: "Configuration reloads from the database by result.",
		}, []string{"result"}),
		widePublishes: prometheus.NewCounter(prometheus.CounterOpts{
			Namespace: namespace, Name: "wide_area_publishes_total",
			Help: "Regional wide-area publishes routed to the cells in their area.",
		}),
		wideAdded: prometheus.NewCounter(prometheus.CounterOpts{
			Namespace: namespace, Name: "wide_area_subscribers_added_total",
			Help: "Subscribers added to wide-area publishes because they subscribe to a cell inside the area.",
		}),
		regionalRejected: prometheus.NewCounter(prometheus.CounterOpts{
			Namespace: namespace, Name: "regional_publishes_rejected_total",
			Help: "Publishes and Wills on regional topics refused because the geohash levels were invalid.",
		}),
		j2735Rejected: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "j2735_publishes_rejected_total",
			Help: "J2735 publishes rejected because the frame was stale or invalid.",
		}, []string{"message_type", "reason"}),
		wideRetained: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "wide_area_retained_total",
			Help: "Retained wide-area messages added to new cell subscriptions, or skipped because the session already had them.",
		}, []string{"result"}),
		jwksRefreshes: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "jwks_refreshes_total",
			Help: "Attempts to fetch Keycloak's signing keys by result.",
		}, []string{"result"}),
		listenerBytesIn: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "listener_bytes_received_total",
			Help: "Bytes received on a listener (tcp, tls, ws, or other).",
		}, []string{"listener"}),
		listenerBytesOut: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "listener_bytes_sent_total",
			Help: "Bytes sent on a listener (tcp, tls, ws, or other).",
		}, []string{"listener"}),
		listenerPubsIn: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "listener_publishes_received_total",
			Help: "PUBLISH packets received on a listener.",
		}, []string{"listener"}),
		listenerPubsOut: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "listener_publishes_sent_total",
			Help: "PUBLISH packets sent on a listener.",
		}, []string{"listener"}),
		disconnects: prometheus.NewCounterVec(prometheus.CounterOpts{
			Namespace: namespace, Name: "disconnects_total",
			Help: "Client disconnects by reason.",
		}, []string{"reason"}),
		ConfigVersion: prometheus.NewGauge(prometheus.GaugeOpts{
			Namespace: namespace, Name: "config_version",
			Help: "Version number of the loaded configuration (increments on each reload).",
		}),
	}
	reg.MustRegister(m.authResults, m.aclDenied, m.retainedExpired, m.configReloads, m.jwksRefreshes, m.ConfigVersion,
		m.widePublishes, m.wideAdded, m.regionalRejected, m.j2735Rejected, m.wideRetained,
		m.listenerBytesIn, m.listenerBytesOut, m.listenerPubsIn, m.listenerPubsOut, m.disconnects,
		collectors.NewGoCollector(), collectors.NewProcessCollector(collectors.ProcessCollectorOpts{}),
		&infoCollector{info: info})
	return m
}

// AuthResult implements auth.Metrics.
func (m *Metrics) AuthResult(method, result string) {
	m.authResults.WithLabelValues(method, result).Inc()
}

// ACLDenied implements auth.Metrics.
func (m *Metrics) ACLDenied(action string) { m.aclDenied.WithLabelValues(action).Inc() }

// RetainedExpired counts a retained message deleted by policy.
func (m *Metrics) RetainedExpired(string) { m.retainedExpired.Inc() }

// WideAreaPublish implements regional.Metrics.
func (m *Metrics) WideAreaPublish(subscribersAdded int) {
	m.widePublishes.Inc()
	m.wideAdded.Add(float64(subscribersAdded))
}

// RegionalRejected implements regional.Metrics.
func (m *Metrics) RegionalRejected() { m.regionalRejected.Inc() }

// J2735Rejected implements freshness.Metrics.
func (m *Metrics) J2735Rejected(messageType, reason string) {
	m.j2735Rejected.WithLabelValues(messageType, reason).Inc()
}

// WideAreaRetained implements regional.Metrics.
func (m *Metrics) WideAreaRetained(sent, skipped int) {
	m.wideRetained.WithLabelValues("sent").Add(float64(sent))
	m.wideRetained.WithLabelValues("skipped").Add(float64(skipped))
}

// ListenerReceived counts bytes and publishes read on a listener.
func (m *Metrics) ListenerReceived(listener string, publishes, bytes int64) {
	if publishes > 0 {
		m.listenerPubsIn.WithLabelValues(listener).Add(float64(publishes))
	}
	if bytes > 0 {
		m.listenerBytesIn.WithLabelValues(listener).Add(float64(bytes))
	}
}

// ListenerSent counts bytes and publishes written on a listener.
func (m *Metrics) ListenerSent(listener string, publishes, bytes int64) {
	if publishes > 0 {
		m.listenerPubsOut.WithLabelValues(listener).Add(float64(publishes))
	}
	if bytes > 0 {
		m.listenerBytesOut.WithLabelValues(listener).Add(float64(bytes))
	}
}

// Disconnect counts a client disconnect by a fixed reason label.
func (m *Metrics) Disconnect(reason string) { m.disconnects.WithLabelValues(reason).Inc() }

// ConfigReload counts a reload attempt.
func (m *Metrics) ConfigReload(err error) {
	if err != nil {
		m.configReloads.WithLabelValues("error").Inc()
		return
	}
	m.configReloads.WithLabelValues("success").Inc()
}

// JWKSRefresh counts an attempt to fetch Keycloak's signing keys.
func (m *Metrics) JWKSRefresh(err error) {
	if err != nil {
		m.jwksRefreshes.WithLabelValues("error").Inc()
		return
	}
	m.jwksRefreshes.WithLabelValues("success").Inc()
}

// RegisterJWKS reports the key set that status returns at scrape time.
func (m *Metrics) RegisterJWKS(status func() (keys int, fetchedAt time.Time)) {
	m.Registry.MustRegister(&jwksCollector{status: status})
}

type jwksCollector struct {
	status func() (int, time.Time)
}

var (
	jwksKeys = desc("jwks_keys", "Keycloak signing keys in use. Token logins are refused while it is 0.")
	jwksAge  = desc("jwks_age_seconds", "Seconds since Keycloak last served the signing keys in use. Absent without keys.")
)

func (c *jwksCollector) Describe(ch chan<- *prometheus.Desc) {
	ch <- jwksKeys
	ch <- jwksAge
}

func (c *jwksCollector) Collect(ch chan<- prometheus.Metric) {
	keys, fetchedAt := c.status()
	ch <- prometheus.MustNewConstMetric(jwksKeys, prometheus.GaugeValue, float64(keys))
	if keys > 0 {
		ch <- prometheus.MustNewConstMetric(jwksAge, prometheus.GaugeValue, time.Since(fetchedAt).Seconds())
	}
}

// infoCollector reports the broker's own counters at scrape time.
type infoCollector struct {
	info func() *system.Info
}

type infoMetric struct {
	desc  *prometheus.Desc
	kind  prometheus.ValueType
	value func(*system.Info) int64
}

var infoMetrics = []infoMetric{
	{desc("clients_connected", "Connected clients."), prometheus.GaugeValue, func(i *system.Info) int64 { return i.ClientsConnected }},
	{desc("clients_disconnected", "Persistent sessions whose client is disconnected."), prometheus.GaugeValue, func(i *system.Info) int64 { return i.ClientsDisconnected }},
	{desc("clients_maximum", "Most clients connected at once since start."), prometheus.GaugeValue, func(i *system.Info) int64 { return i.ClientsMaximum }},
	{desc("subscriptions", "Active subscriptions."), prometheus.GaugeValue, func(i *system.Info) int64 { return i.Subscriptions }},
	{desc("retained_messages", "Retained messages stored."), prometheus.GaugeValue, func(i *system.Info) int64 { return i.Retained }},
	{desc("inflight_messages", "QoS 1 and 2 messages in flight."), prometheus.GaugeValue, func(i *system.Info) int64 { return i.Inflight }},
	{desc("messages_received_total", "PUBLISH packets received."), prometheus.CounterValue, func(i *system.Info) int64 { return i.MessagesReceived }},
	{desc("messages_sent_total", "PUBLISH packets sent."), prometheus.CounterValue, func(i *system.Info) int64 { return i.MessagesSent }},
	{desc("messages_dropped_total", "Messages dropped because a subscriber was too slow."), prometheus.CounterValue, func(i *system.Info) int64 { return i.MessagesDropped }},
	{desc("inflight_dropped_total", "In-flight messages dropped."), prometheus.CounterValue, func(i *system.Info) int64 { return i.InflightDropped }},
	{desc("packets_received_total", "Packets of any type received."), prometheus.CounterValue, func(i *system.Info) int64 { return i.PacketsReceived }},
	{desc("packets_sent_total", "Packets of any type sent."), prometheus.CounterValue, func(i *system.Info) int64 { return i.PacketsSent }},
	{desc("bytes_received_total", "Bytes received."), prometheus.CounterValue, func(i *system.Info) int64 { return i.BytesReceived }},
	{desc("bytes_sent_total", "Bytes sent."), prometheus.CounterValue, func(i *system.Info) int64 { return i.BytesSent }},
	{desc("uptime_seconds", "Seconds since the broker started."), prometheus.GaugeValue, func(i *system.Info) int64 { return i.Uptime }},
}

func desc(name, help string) *prometheus.Desc {
	return prometheus.NewDesc(prometheus.BuildFQName(namespace, "", name), help, nil, nil)
}

func (c *infoCollector) Describe(ch chan<- *prometheus.Desc) {
	for _, m := range infoMetrics {
		ch <- m.desc
	}
}

func (c *infoCollector) Collect(ch chan<- prometheus.Metric) {
	info := c.info()
	for _, m := range infoMetrics {
		ch <- prometheus.MustNewConstMetric(m.desc, m.kind, float64(m.value(info)))
	}
}
