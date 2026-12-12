package snapshot

import (
	"io"
	"log/slog"
	"testing"
)

func TestBuildSkipsInvalidRetainedPolicies(t *testing.T) {
	rows := Rows{Policies: []PolicyRow{
		{TopicFilter: "MAP/#", TTLSeconds: 60},
		{TopicFilter: "bad/#/filter", TTLSeconds: 60},
		{TopicFilter: "zero", TTLSeconds: 0},
		{TopicFilter: "negative", TTLSeconds: -1},
	}}
	s := Build(rows, nil, 1, slog.New(slog.NewTextHandler(io.Discard, nil)))
	if n := s.Retention.Len(); n != 1 {
		t.Fatalf("kept %d policies, want 1", n)
	}
	if _, ok := s.Retention.TTL("MAP/x"); !ok {
		t.Error("the valid policy must be kept")
	}
}
