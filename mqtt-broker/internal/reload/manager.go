// Package reload keeps the current configuration snapshot and replaces it when
// the database changes.
package reload

import (
	"context"
	"crypto/x509"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
)

// Loader reads the configuration rows.
type Loader interface {
	Load(ctx context.Context) (snapshot.Rows, error)
}

// Listener is told about every new snapshot. old is nil for the first one.
type Listener func(old, cur *snapshot.Snapshot)

// Manager owns the current snapshot.
type Manager struct {
	loader   Loader
	fileCAs  []*x509.Certificate
	log      *slog.Logger
	debounce time.Duration
	refresh  time.Duration

	current   atomic.Pointer[snapshot.Snapshot]
	version   atomic.Uint64
	trigger   chan struct{}
	mu        sync.Mutex // serialises reloads
	listeners []Listener
	onResult  func(err error)
}

// NewManager returns a manager. fileCAs are added to the trusted client CAs
// of every snapshot.
func NewManager(loader Loader, fileCAs []*x509.Certificate, debounce, refresh time.Duration, log *slog.Logger) *Manager {
	return &Manager{
		loader:   loader,
		fileCAs:  fileCAs,
		log:      log,
		debounce: debounce,
		refresh:  refresh,
		trigger:  make(chan struct{}, 1),
	}
}

// Current returns the current snapshot, or nil before the first load.
func (m *Manager) Current() *snapshot.Snapshot { return m.current.Load() }

// OnChange registers a listener. Register listeners before the first load.
func (m *Manager) OnChange(l Listener) { m.listeners = append(m.listeners, l) }

// OnResult sets a function called after every reload attempt, with its error.
// Set it before the first load.
func (m *Manager) OnResult(fn func(err error)) { m.onResult = fn }

// Reload loads a new snapshot now and tells the listeners.
func (m *Manager) Reload(ctx context.Context) (*snapshot.Snapshot, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	rows, err := m.loader.Load(ctx)
	if m.onResult != nil {
		m.onResult(err)
	}
	if err != nil {
		return nil, err
	}
	cur := snapshot.Build(rows, m.fileCAs, m.version.Add(1), m.log)
	old := m.current.Swap(cur)
	for _, l := range m.listeners {
		l(old, cur)
	}
	m.log.Info("configuration loaded", "version", cur.Version, "users", len(cur.Users),
		"roles", len(cur.RoleRules), "client_certificates", len(cur.CertUsers),
		"trusted_cas", cur.CACount, "retained_policies", cur.Retention.Len())
	return cur, nil
}

// LoadInitial loads the first snapshot, retrying until it succeeds or ctx ends.
func (m *Manager) LoadInitial(ctx context.Context) error {
	backoff := 500 * time.Millisecond
	for {
		_, err := m.Reload(ctx)
		if err == nil {
			return nil
		}
		m.log.Warn("cannot load configuration from the database yet", "error", err, "retry_in", backoff)
		select {
		case <-ctx.Done():
			return errors.Join(fmt.Errorf("configuration not loaded: %w", ctx.Err()), err)
		case <-time.After(backoff):
		}
		backoff = min(backoff*2, 10*time.Second)
	}
}

// Trigger asks for a reload soon. Calls within the debounce window are folded
// into one reload.
func (m *Manager) Trigger() {
	select {
	case m.trigger <- struct{}{}:
	default:
	}
}

// Run reloads when triggered and on the refresh interval until ctx ends.
func (m *Manager) Run(ctx context.Context) {
	ticker := time.NewTicker(m.refresh)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		case <-m.trigger:
			select {
			case <-ctx.Done():
				return
			case <-time.After(m.debounce):
			}
			// Fold triggers that arrived while waiting.
			select {
			case <-m.trigger:
			default:
			}
		}
		if _, err := m.Reload(ctx); err != nil && ctx.Err() == nil {
			m.log.Error("configuration reload failed; keeping the previous configuration", "error", err)
		}
	}
}
