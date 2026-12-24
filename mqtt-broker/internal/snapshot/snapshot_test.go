package snapshot

import (
	"io"
	"log/slog"
	"strings"
	"testing"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/acl"
)

var discard = slog.New(slog.NewTextHandler(io.Discard, nil))

func TestBuildSkipsInvalidRetainedPolicies(t *testing.T) {
	rows := Rows{Policies: []PolicyRow{
		{TopicFilter: "MAP/#", TTLSeconds: 60},
		{TopicFilter: "bad/#/filter", TTLSeconds: 60},
		{TopicFilter: "zero", TTLSeconds: 0},
		{TopicFilter: "negative", TTLSeconds: -1},
	}}
	s, err := Build(rows, 1, discard)
	if err != nil {
		t.Fatal(err)
	}
	if n := s.Retention.Len(); n != 1 {
		t.Fatalf("kept %d policies, want 1", n)
	}
	if _, ok := s.Retention.TTL("MAP/x"); !ok {
		t.Error("the valid policy must be kept")
	}
}

func aclRows(rules ...RuleRow) Rows {
	for i := range rules {
		rules[i].RoleID = 1
	}
	return Rows{Roles: []RoleRow{{ID: 1, Name: "fleet"}}, Rules: rules}
}

func TestBuildRejectsInvalidDenyRule(t *testing.T) {
	for _, bad := range []RuleRow{
		{TopicFilter: "secret/#/x", Action: "ALL", Permission: "DENY"},
		{TopicFilter: "secret/${user}/#", Action: "ALL", Permission: "DENY"},
		{TopicFilter: "secret/#", Action: "READ", Permission: "DENY"},
		{TopicFilter: "secret/#/x", Action: "ALL", Permission: "DENY "},
	} {
		s, err := Build(aclRows(RuleRow{TopicFilter: "#", Action: "ALL", Permission: "ALLOW"}, bad), 1, discard)
		if err == nil || s != nil {
			t.Errorf("%+v: accepted", bad)
			continue
		}
		if !strings.Contains(err.Error(), "fleet") || !strings.Contains(err.Error(), bad.TopicFilter) {
			t.Errorf("error must name the role and filter: %v", err)
		}
	}
}

func TestBuildSkipsInvalidAllowRule(t *testing.T) {
	s, err := Build(aclRows(
		RuleRow{TopicFilter: "MAP/#", Action: "ALL", Permission: "ALLOW"},
		RuleRow{TopicFilter: "secret/#/x", Action: "ALL", Permission: "ALLOW"},
		RuleRow{TopicFilter: "secret/${user}/#", Action: "ALL", Permission: "ALLOW"},
		RuleRow{TopicFilter: "secret/#", Action: "READ", Permission: "ALLOW"},
	), 1, discard)
	if err != nil {
		t.Fatal(err)
	}
	if n := len(s.RoleRules["fleet"]); n != 1 {
		t.Errorf("kept %d rules, want 1", n)
	}
}

func TestOnlyExactAllowGrantsAccess(t *testing.T) {
	for _, permission := range []string{"DENY", "DENY ", "deny", "allow", ""} {
		s, err := Build(aclRows(
			RuleRow{TopicFilter: "#", Action: "ALL", Permission: "ALLOW"},
			RuleRow{TopicFilter: "secret/#", Action: "ALL", Permission: permission},
		), 1, discard)
		if err != nil {
			t.Fatal(err)
		}
		if acl.Compile(s.RoleRules["fleet"], "u", "c").CanRead("secret/a/x") {
			t.Errorf("permission %q granted access", permission)
		}
	}
}

func TestRulesNeedEveryRole(t *testing.T) {
	rows := aclRows(RuleRow{TopicFilter: "#", Action: "ALL", Permission: "ALLOW"})
	rows.Roles = append(rows.Roles, RoleRow{ID: 2, Name: "restricted"}, RoleRow{ID: 3, Name: "empty"})
	rows.Rules = append(rows.Rules, RuleRow{RoleID: 2, TopicFilter: "secret/#", Action: "ALL", Permission: "DENY"})
	s, err := Build(rows, 1, discard)
	if err != nil {
		t.Fatal(err)
	}
	if rules, ok := s.Rules([]string{"fleet", "restricted", "empty"}); !ok || len(rules) != 2 {
		t.Errorf("rules = %v, %v, want both roles' rules", rules, ok)
	}
	if rules, ok := s.Rules([]string{"fleet", "deleted"}); ok || rules != nil {
		t.Errorf("an unknown role must give no rules, got %v", rules)
	}
}

func TestDeniedUntilExpiry(t *testing.T) {
	now := time.Now()
	s, err := Build(Rows{Denied: []DeniedRow{{Subject: "a", ExpiresAt: now.Add(time.Hour)}}}, 1, discard)
	if err != nil {
		t.Fatal(err)
	}
	if !s.Denied("a", now) || s.Denied("a", now.Add(time.Hour)) || s.Denied("b", now) {
		t.Error("only the listed subject must be denied, until its entry expires")
	}
}
