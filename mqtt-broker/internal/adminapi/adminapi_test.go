package adminapi

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/prometheus/client_golang/prometheus"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/broker"
)

type fakeBroker struct {
	ready         bool
	reloadErr     error
	deletedTopic  string
	disconnected  string
	lastFilter    string
	lastLimit     int
	lastWithBytes bool
}

func (f *fakeBroker) Ready() bool { return f.ready }
func (f *fakeBroker) Status() broker.Status {
	return broker.Status{Version: "test", ClientsConnected: 2}
}
func (f *fakeBroker) Clients(username string, limit int) ([]broker.Client, int) {
	f.lastLimit = limit
	return []broker.Client{{ClientID: "a", Username: username}}, 3
}
func (f *fakeBroker) Client(id string) (broker.Client, bool) {
	return broker.Client{ClientID: id}, id == "known"
}
func (f *fakeBroker) Disconnect(id string) bool {
	f.disconnected = id
	return id == "known"
}
func (f *fakeBroker) Rejections(username string, limit int) ([]broker.Rejection, int) {
	f.lastLimit = limit
	return []broker.Rejection{{ClientID: "c1", Username: username, MessageType: "BSM", Reason: "stale"}}, 2
}
func (f *fakeBroker) Retained(filter string, limit int, withPayload bool) ([]broker.RetainedMessage, int) {
	f.lastFilter, f.lastLimit, f.lastWithBytes = filter, limit, withPayload
	return []broker.RetainedMessage{{Topic: "a/b", PayloadSize: 1}}, 1
}
func (f *fakeBroker) DeleteRetained(topic string) bool {
	f.deletedTopic = topic
	return topic == "a/b"
}
func (f *fakeBroker) ReloadConfig(context.Context) (uint64, error) { return 7, f.reloadErr }

func serve(t *testing.T, b Broker, token, method, target, auth string) *httptest.ResponseRecorder {
	t.Helper()
	h := Handler(b, token, prometheus.NewRegistry(), slog.New(slog.NewTextHandler(io.Discard, nil)))
	req := httptest.NewRequest(method, target, nil)
	if auth != "" {
		req.Header.Set("Authorization", "Bearer "+auth)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestHealthAndReadiness(t *testing.T) {
	b := &fakeBroker{}
	if rec := serve(t, b, "", http.MethodGet, "/healthz", ""); rec.Code != http.StatusOK {
		t.Errorf("healthz = %d", rec.Code)
	}
	if rec := serve(t, b, "", http.MethodGet, "/readyz", ""); rec.Code != http.StatusServiceUnavailable {
		t.Errorf("readyz before ready = %d", rec.Code)
	}
	b.ready = true
	if rec := serve(t, b, "", http.MethodGet, "/readyz", ""); rec.Code != http.StatusOK {
		t.Errorf("readyz when ready = %d", rec.Code)
	}
	if rec := serve(t, b, "", http.MethodGet, "/metrics", ""); rec.Code != http.StatusOK {
		t.Errorf("metrics = %d", rec.Code)
	}
}

func TestTokenIsRequired(t *testing.T) {
	b := &fakeBroker{}
	if rec := serve(t, b, "", http.MethodGet, "/api/v1/status", "anything"); rec.Code != http.StatusServiceUnavailable {
		t.Errorf("without a configured token = %d, want 503", rec.Code)
	}
	if rec := serve(t, b, "s3cret", http.MethodGet, "/api/v1/status", ""); rec.Code != http.StatusUnauthorized {
		t.Errorf("no token = %d, want 401", rec.Code)
	}
	if rec := serve(t, b, "s3cret", http.MethodGet, "/api/v1/status", "wrong"); rec.Code != http.StatusUnauthorized {
		t.Errorf("wrong token = %d, want 401", rec.Code)
	}
	rec := serve(t, b, "s3cret", http.MethodGet, "/api/v1/status", "s3cret")
	if rec.Code != http.StatusOK {
		t.Fatalf("right token = %d", rec.Code)
	}
	var st broker.Status
	if err := json.Unmarshal(rec.Body.Bytes(), &st); err != nil || st.ClientsConnected != 2 {
		t.Errorf("status body = %s", rec.Body)
	}
}

func TestClients(t *testing.T) {
	b := &fakeBroker{}
	rec := serve(t, b, "t", http.MethodGet, "/api/v1/clients?username=alice&limit=1", "t")
	var list clientList
	if err := json.Unmarshal(rec.Body.Bytes(), &list); err != nil {
		t.Fatal(err)
	}
	if list.Total != 3 || !list.Truncated || list.Clients[0].Username != "alice" || b.lastLimit != 1 {
		t.Errorf("list = %+v", list)
	}
	if rec := serve(t, b, "t", http.MethodGet, "/api/v1/clients?limit=0", "t"); rec.Code != http.StatusBadRequest {
		t.Errorf("limit=0 = %d", rec.Code)
	}
	if rec := serve(t, b, "t", http.MethodGet, "/api/v1/clients/missing", "t"); rec.Code != http.StatusNotFound {
		t.Errorf("unknown client = %d", rec.Code)
	}
	if rec := serve(t, b, "t", http.MethodDelete, "/api/v1/clients/known", "t"); rec.Code != http.StatusNoContent || b.disconnected != "known" {
		t.Errorf("disconnect = %d", rec.Code)
	}
}

func TestRejections(t *testing.T) {
	b := &fakeBroker{}
	rec := serve(t, b, "t", http.MethodGet, "/api/v1/rejections?username=obu-1&limit=1", "t")
	if rec.Code != http.StatusOK {
		t.Fatalf("rejections = %d", rec.Code)
	}
	var list rejectionList
	if err := json.Unmarshal(rec.Body.Bytes(), &list); err != nil {
		t.Fatal(err)
	}
	if list.Total != 2 || !list.Truncated || len(list.Rejections) != 1 || list.Rejections[0].Username != "obu-1" || b.lastLimit != 1 {
		t.Errorf("list = %+v", list)
	}
	if rec := serve(t, b, "t", http.MethodGet, "/api/v1/rejections?limit=0", "t"); rec.Code != http.StatusBadRequest {
		t.Errorf("limit=0 = %d", rec.Code)
	}
}

func TestRetained(t *testing.T) {
	b := &fakeBroker{}
	rec := serve(t, b, "t", http.MethodGet, "/api/v1/retained?includePayload=true", "t")
	if rec.Code != http.StatusOK || b.lastFilter != "#" || !b.lastWithBytes || b.lastLimit != 20 {
		t.Errorf("default retained query with payloads: %d %q %v %d", rec.Code, b.lastFilter, b.lastWithBytes, b.lastLimit)
	}
	if rec := serve(t, b, "t", http.MethodGet, "/api/v1/retained?includePayload=true&limit=21", "t"); rec.Code != http.StatusBadRequest {
		t.Errorf("limit=21 with payloads = %d", rec.Code)
	}
	if rec := serve(t, b, "t", http.MethodGet, "/api/v1/retained", "t"); rec.Code != http.StatusOK || b.lastLimit != defaultLimit {
		t.Errorf("default retained query: %d %d", rec.Code, b.lastLimit)
	}
	if rec := serve(t, b, "t", http.MethodGet, "/api/v1/retained?limit=10000", "t"); rec.Code != http.StatusOK || b.lastLimit != maxLimit {
		t.Errorf("limit=10000 without payloads: %d %d", rec.Code, b.lastLimit)
	}
	if rec := serve(t, b, "t", http.MethodGet, "/api/v1/retained?filter=a/%23/b", "t"); rec.Code != http.StatusBadRequest {
		t.Errorf("invalid filter = %d", rec.Code)
	}
	if rec := serve(t, b, "t", http.MethodDelete, "/api/v1/retained?topic=a/%2B", "t"); rec.Code != http.StatusBadRequest {
		t.Errorf("wildcard topic = %d", rec.Code)
	}
	if rec := serve(t, b, "t", http.MethodDelete, "/api/v1/retained?topic=a/b", "t"); rec.Code != http.StatusNoContent || b.deletedTopic != "a/b" {
		t.Errorf("delete = %d", rec.Code)
	}
	if rec := serve(t, b, "t", http.MethodDelete, "/api/v1/retained?topic=a/c", "t"); rec.Code != http.StatusNotFound {
		t.Errorf("delete missing = %d", rec.Code)
	}
}

func TestReload(t *testing.T) {
	b := &fakeBroker{}
	rec := serve(t, b, "t", http.MethodPost, "/api/v1/config/reload", "t")
	if rec.Code != http.StatusOK || rec.Body.String() != "{\"configVersion\":7}\n" {
		t.Errorf("reload = %d %s", rec.Code, rec.Body)
	}
	b.reloadErr = errors.New("db down")
	if rec := serve(t, b, "t", http.MethodPost, "/api/v1/config/reload", "t"); rec.Code != http.StatusBadGateway {
		t.Errorf("failed reload = %d", rec.Code)
	}
}
