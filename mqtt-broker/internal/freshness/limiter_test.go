package freshness

import (
	"fmt"
	"testing"
	"time"
)

func TestReportLimiter(t *testing.T) {
	l := newReportLimiter()
	now := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	for _, tc := range []struct {
		client, topic, reason string
		after                 time.Duration
		want                  bool
	}{
		{"a", "t1", "stale", 0, true},
		{"a", "t1", "stale", 0, false},
		{"a", "t2", "stale", 30 * time.Second, true},
		{"a", "t1", "invalid_frame", 30 * time.Second, true},
		{"b", "t1", "stale", 30 * time.Second, true},
		{"a", "t1", "stale", 59 * time.Second, false},
		{"a", "t1", "stale", 60 * time.Second, true},
		{"a", "t2", "stale", 60 * time.Second, false},
		{"a", "t2", "stale", 90 * time.Second, true},
	} {
		if got := l.allow(tc.client, tc.topic, tc.reason, now.Add(tc.after)); got != tc.want {
			t.Errorf("%s %s %s after %v: allowed = %v", tc.client, tc.topic, tc.reason, tc.after, got)
		}
	}
}

func TestReportLimiterIsBounded(t *testing.T) {
	l := newReportLimiter()
	now := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	count := func(client func(i int) string) (allowed int) {
		for i := range 2 * maxReports {
			if l.allow(client(i), fmt.Sprint("topic/", i), "stale", now) {
				allowed++
			}
		}
		return allowed
	}
	one := func(int) string { return "one" }
	many := func(i int) string { return fmt.Sprint("client-", i) }

	if n := count(one); n != maxClientReports {
		t.Errorf("one client got %d reports, want %d", n, maxClientReports)
	}
	if n := count(many); n != maxReports-maxClientReports {
		t.Errorf("the other clients got %d reports, want %d", n, maxReports-maxClientReports)
	}
	for range 20 { // memory must not build up over many intervals
		now = now.Add(reportInterval)
		if n := count(many); n != maxReports {
			t.Errorf("after an interval: %d reports, want %d", n, maxReports)
		}
		if len(l.seen) != maxReports || len(l.clients) != maxReports || len(l.order) != maxReports || cap(l.order) > 3*maxReports {
			t.Fatalf("limiter holds %d keys, %d clients and %d (capacity %d) reports", len(l.seen), len(l.clients), len(l.order), cap(l.order))
		}
	}
	now = now.Add(reportInterval)
	if !l.allow("one", "topic", "stale", now) || len(l.seen) != 1 || len(l.clients) != 1 || len(l.order) != 1 {
		t.Errorf("expired reports were kept: %d keys, %d clients, %d reports", len(l.seen), len(l.clients), len(l.order))
	}
}
