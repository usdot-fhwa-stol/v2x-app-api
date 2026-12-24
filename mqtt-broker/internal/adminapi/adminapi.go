// Package adminapi serves the broker's internal HTTP API: health checks,
// Prometheus metrics, and runtime operations for v2x-app-api. It is meant for
// trusted networks. The caller controls the bind address and network access.
package adminapi

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/broker"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

const (
	defaultLimit = 100
	maxLimit     = 10000
	// payloadLimit is the default and the maximum for retained messages with their
	// payloads, which are built in memory and can be 1 MiB each by default.
	payloadLimit = 20
)

// Broker is what the API operates on.
type Broker interface {
	Ready() bool
	Status() broker.Status
	Clients(username string, limit int) ([]broker.Client, int)
	Client(id string) (broker.Client, bool)
	Disconnect(id string) bool
	Rejections(username string, limit int) ([]broker.Rejection, int)
	Retained(filter string, limit int, withPayload bool) ([]broker.RetainedMessage, int)
	DeleteRetained(topic string) bool
	ReloadConfig(ctx context.Context) (uint64, error)
}

// Handler returns the HTTP handler. Without a token, /api/v1 answers 503.
func Handler(b Broker, token string, registry *prometheus.Registry, log *slog.Logger) http.Handler {
	a := &api{b: b, token: []byte(token), log: log}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { writeText(w, http.StatusOK, "ok") })
	mux.HandleFunc("GET /readyz", a.ready)
	mux.Handle("GET /metrics", promhttp.HandlerFor(registry, promhttp.HandlerOpts{}))

	mux.HandleFunc("GET /api/v1/status", a.auth(a.status))
	mux.HandleFunc("GET /api/v1/clients", a.auth(a.clients))
	mux.HandleFunc("GET /api/v1/client", a.auth(a.client))
	mux.HandleFunc("DELETE /api/v1/client", a.auth(a.disconnect))
	mux.HandleFunc("GET /api/v1/clients/{id}", a.auth(a.client))
	mux.HandleFunc("DELETE /api/v1/clients/{id}", a.auth(a.disconnect))
	mux.HandleFunc("GET /api/v1/rejections", a.auth(a.rejections))
	mux.HandleFunc("GET /api/v1/retained", a.auth(a.retained))
	mux.HandleFunc("DELETE /api/v1/retained", a.auth(a.deleteRetained))
	mux.HandleFunc("POST /api/v1/config/reload", a.auth(a.reload))
	return mux
}

type api struct {
	b     Broker
	token []byte
	log   *slog.Logger
}

type errorBody struct {
	Error string `json:"error"`
}

// Disable runtime operations when no token is configured. Probes and metrics bypass this middleware.
func (a *api) auth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if len(a.token) == 0 {
			writeJSON(w, http.StatusServiceUnavailable, errorBody{"admin API disabled: MQTT_BROKER_ADMIN_TOKEN is not set"})
			return
		}
		got, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		if !ok || subtle.ConstantTimeCompare([]byte(got), a.token) != 1 {
			w.Header().Set("WWW-Authenticate", `Bearer realm="mqtt-broker"`)
			writeJSON(w, http.StatusUnauthorized, errorBody{"missing or invalid bearer token"})
			return
		}
		next(w, r)
	}
}

// Return 503 until the broker can accept MQTT connections.
func (a *api) ready(w http.ResponseWriter, _ *http.Request) {
	if a.b.Ready() {
		writeText(w, http.StatusOK, "ready")
		return
	}
	writeText(w, http.StatusServiceUnavailable, "not ready")
}

func (a *api) status(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, a.b.Status())
}

type clientList struct {
	Clients   []broker.Client `json:"clients"`
	Total     int             `json:"total"`
	Truncated bool            `json:"truncated"`
}

// Report the total matching the username filter before applying the response limit.
func (a *api) clients(w http.ResponseWriter, r *http.Request) {
	limit, ok := parseLimit(w, r, defaultLimit, maxLimit)
	if !ok {
		return
	}
	list, total := a.b.Clients(r.URL.Query().Get("username"), limit)
	writeJSON(w, http.StatusOK, clientList{Clients: list, Total: total, Truncated: total > len(list)})
}

// The query form supports client IDs that contain path separators.
func clientID(r *http.Request) string {
	if id := r.PathValue("id"); id != "" {
		return id
	}
	return r.URL.Query().Get("clientId")
}

func (a *api) client(w http.ResponseWriter, r *http.Request) {
	c, ok := a.b.Client(clientID(r))
	if !ok {
		writeJSON(w, http.StatusNotFound, errorBody{"client not found"})
		return
	}
	writeJSON(w, http.StatusOK, c)
}

// Disconnect the current client without revoking its credentials.
func (a *api) disconnect(w http.ResponseWriter, r *http.Request) {
	id := clientID(r)
	if !a.b.Disconnect(id) {
		writeJSON(w, http.StatusNotFound, errorBody{"client not found"})
		return
	}
	a.log.Info("client disconnected by administrator", "client", id)
	w.WriteHeader(http.StatusNoContent)
}

type rejectionList struct {
	Rejections []broker.Rejection `json:"rejections"`
	Total      int                `json:"total"`
	Truncated  bool               `json:"truncated"`
}

func (a *api) rejections(w http.ResponseWriter, r *http.Request) {
	limit, ok := parseLimit(w, r, defaultLimit, maxLimit)
	if !ok {
		return
	}
	list, total := a.b.Rejections(r.URL.Query().Get("username"), limit)
	writeJSON(w, http.StatusOK, rejectionList{Rejections: list, Total: total, Truncated: total > len(list)})
}

type retainedList struct {
	Messages  []broker.RetainedMessage `json:"messages"`
	Total     int                      `json:"total"`
	Truncated bool                     `json:"truncated"`
}

// Default to all matching topics and omit payloads unless explicitly requested.
func (a *api) retained(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	withPayload, _ := strconv.ParseBool(q.Get("includePayload"))
	def, maximum := defaultLimit, maxLimit
	if withPayload {
		def, maximum = payloadLimit, payloadLimit
	}
	limit, ok := parseLimit(w, r, def, maximum)
	if !ok {
		return
	}
	filter := q.Get("filter")
	if filter == "" {
		filter = "#"
	}
	if !topic.ValidFilter(filter) {
		writeJSON(w, http.StatusBadRequest, errorBody{"filter is not a valid MQTT topic filter"})
		return
	}
	list, total := a.b.Retained(filter, limit, withPayload)
	writeJSON(w, http.StatusOK, retainedList{Messages: list, Total: total, Truncated: total > len(list)})
}

// Require an exact topic so a wildcard cannot delete multiple messages.
func (a *api) deleteRetained(w http.ResponseWriter, r *http.Request) {
	t := r.URL.Query().Get("topic")
	if !topic.ValidTopic(t) {
		writeJSON(w, http.StatusBadRequest, errorBody{"topic must be a topic name without wildcards"})
		return
	}
	if !a.b.DeleteRetained(t) {
		writeJSON(w, http.StatusNotFound, errorBody{"no retained message on that topic"})
		return
	}
	a.log.Info("retained message deleted by administrator", "topic", t)
	w.WriteHeader(http.StatusNoContent)
}

type reloadResult struct {
	ConfigVersion uint64 `json:"configVersion"`
}

// Bound the reload time and keep the previous configuration on failure.
func (a *api) reload(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	v, err := a.b.ReloadConfig(ctx)
	if err != nil {
		a.log.Error("configuration reload requested by administrator failed", "error", err)
		writeJSON(w, http.StatusBadGateway, errorBody{"configuration reload failed; the previous configuration is still in use"})
		return
	}
	writeJSON(w, http.StatusOK, reloadResult{ConfigVersion: v})
}

func parseLimit(w http.ResponseWriter, r *http.Request, def, maximum int) (int, bool) {
	v := r.URL.Query().Get("limit")
	if v == "" {
		return def, true
	}
	n, err := strconv.Atoi(v)
	if err != nil || n < 1 || n > maximum {
		writeJSON(w, http.StatusBadRequest, errorBody{"limit must be a whole number from 1 to " + strconv.Itoa(maximum)})
		return 0, false
	}
	return n, true
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeText(w http.ResponseWriter, status int, s string) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(status)
	_, _ = w.Write([]byte(s + "\n"))
}

// Serve runs the HTTP server until ctx ends.
func Serve(ctx context.Context, addr string, h http.Handler, log *slog.Logger) error {
	srv := &http.Server{
		Addr:              addr,
		Handler:           h,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      60 * time.Second,
		IdleTimeout:       2 * time.Minute,
	}
	errc := make(chan error, 1)
	go func() { errc <- srv.ListenAndServe() }()
	log.Info("admin API listening", "address", addr)
	select {
	case err := <-errc:
		return err
	case <-ctx.Done():
		shutdownCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		return srv.Shutdown(shutdownCtx)
	}
}
