package reload

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
)

var discard = slog.New(slog.NewTextHandler(io.Discard, nil))

type loaderFunc func(ctx context.Context) (snapshot.Rows, error)

func (f loaderFunc) Load(ctx context.Context) (snapshot.Rows, error) { return f(ctx) }

func TestStalledLoadFailsAndIsRetried(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		var stalled atomic.Bool // also orders the accesses to results below
		stalled.Store(true)
		m := NewManager(loaderFunc(func(ctx context.Context) (snapshot.Rows, error) {
			if stalled.Load() {
				<-ctx.Done()
				return snapshot.Rows{}, ctx.Err()
			}
			return snapshot.Rows{}, nil
		}), time.Second, 5*time.Minute, discard)
		var results []error
		m.OnResult(func(err error) { results = append(results, err) })

		go m.Run(ctx)
		m.Trigger()
		time.Sleep(time.Minute)
		synctest.Wait()
		if len(results) != 1 || !errors.Is(results[0], context.DeadlineExceeded) {
			t.Fatalf("results after a stalled load: %v, want one deadline error", results)
		}

		stalled.Store(false)
		time.Sleep(5 * time.Minute)
		synctest.Wait()
		if len(results) != 2 || results[1] != nil || m.Current() == nil {
			t.Fatalf("results after the next refresh: %v, want a successful retry", results)
		}
	})
}

func TestFailedLoadKeepsPreviousSnapshot(t *testing.T) {
	var loadErr error
	m := NewManager(loaderFunc(func(context.Context) (snapshot.Rows, error) {
		return snapshot.Rows{}, loadErr
	}), 0, time.Hour, discard)
	changes := 0
	m.OnChange(func(_, _ *snapshot.Snapshot) { changes++ })

	first, err := m.Reload(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	loadErr = errors.New("database down")
	if _, err := m.Reload(t.Context()); !errors.Is(err, loadErr) {
		t.Errorf("got error %v, want %v", err, loadErr)
	}
	if m.Current() != first || changes != 1 {
		t.Error("a failed load must keep the previous snapshot and not call listeners")
	}
}

func TestTriggersAreFolded(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		loads := 0
		m := NewManager(loaderFunc(func(context.Context) (snapshot.Rows, error) {
			loads++
			return snapshot.Rows{}, nil
		}), time.Second, time.Hour, discard)

		go m.Run(ctx)
		for range 5 {
			m.Trigger()
			time.Sleep(100 * time.Millisecond)
		}
		time.Sleep(time.Minute)
		synctest.Wait()
		if loads != 1 {
			t.Errorf("%d loads for triggers within the debounce window, want 1", loads)
		}
	})
}

func TestInvalidDenyRuleKeepsPreviousSnapshot(t *testing.T) {
	rows := snapshot.Rows{Roles: []snapshot.RoleRow{{ID: 1, Name: "fleet"}}}
	m := NewManager(loaderFunc(func(context.Context) (snapshot.Rows, error) { return rows, nil }), 0, time.Hour, discard)
	var result error
	m.OnResult(func(err error) { result = err })
	first, err := m.Reload(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	rows.Rules = []snapshot.RuleRow{{RoleID: 1, TopicFilter: "secret/#/x", Action: "ALL", Permission: "DENY"}}
	if _, err := m.Reload(t.Context()); err == nil || result == nil {
		t.Errorf("returned %v and reported %v, want an error for both", err, result)
	}
	if m.Current() != first {
		t.Error("the previous snapshot must stay current")
	}
}

func TestInitialLoadNamesInvalidDenyRule(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		rows := snapshot.Rows{
			Roles: []snapshot.RoleRow{{ID: 1, Name: "fleet"}},
			Rules: []snapshot.RuleRow{{RoleID: 1, TopicFilter: "secret/#/x", Action: "ALL", Permission: "DENY"}},
		}
		var log bytes.Buffer
		m := NewManager(loaderFunc(func(context.Context) (snapshot.Rows, error) { return rows, nil }),
			0, time.Hour, slog.New(slog.NewTextHandler(&log, nil)))
		ctx, cancel := context.WithTimeout(t.Context(), time.Minute)
		defer cancel()
		err := m.LoadInitial(ctx)
		if err == nil {
			t.Fatal("started with an invalid DENY rule")
		}
		for _, s := range []string{log.String(), err.Error()} {
			if !strings.Contains(s, "fleet") || !strings.Contains(s, "secret/#/x") {
				t.Errorf("must name the role and filter: %s", s)
			}
		}
	})
}
