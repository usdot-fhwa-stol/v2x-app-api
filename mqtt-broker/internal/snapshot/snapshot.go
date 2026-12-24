// Package snapshot holds an immutable copy of the broker configuration loaded
// from PostgreSQL. A new snapshot replaces the old one atomically on reload, so
// the connection and message paths never lock.
package snapshot

import (
	"fmt"
	"log/slog"
	"strings"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/acl"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/retention"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// Database rows, as loaded by the store.
type (
	RoleRow struct {
		ID   int64
		Name string
	}
	RuleRow struct {
		RoleID      int64
		TopicFilter string
		Action      string
		Permission  string
	}
	PolicyRow struct {
		TopicFilter string
		TTLSeconds  int64
	}
	DeniedRow struct {
		Subject   string
		ExpiresAt time.Time
	}
)

// Rows is everything the broker reads from the database, from one consistent
// transaction.
type Rows struct {
	Roles    []RoleRow
	Rules    []RuleRow
	Policies []PolicyRow
	Denied   []DeniedRow
}

// Snapshot is one immutable configuration version.
type Snapshot struct {
	Version  uint64
	LoadedAt time.Time
	// RoleRules maps a role name to its rules. Every role has an entry.
	RoleRules map[string][]acl.Rule
	// DeniedSubjects maps a token subject to when its denylist entry expires.
	DeniedSubjects map[string]time.Time
	Retention      *retention.Policies
}

// Rules returns the rules of all the roles. It returns false if a role doesn't
// exist: its DENY rules are then unknown, so the others must not be used alone.
func (s *Snapshot) Rules(roles []string) ([]acl.Rule, bool) {
	var rules []acl.Rule
	for _, role := range roles {
		r, ok := s.RoleRules[role]
		if !ok {
			return nil, false
		}
		rules = append(rules, r...)
	}
	return rules, true
}

// Denied reports whether the subject is on the denylist at the given time.
func (s *Snapshot) Denied(subject string, now time.Time) bool {
	expires, ok := s.DeniedSubjects[subject]
	return ok && now.Before(expires)
}

// Build turns database rows into a snapshot. Rows that fail validation are
// skipped and logged, except a DENY rule: skipping one would open access, so it
// fails the build.
func Build(rows Rows, version uint64, log *slog.Logger) (*Snapshot, error) {
	s := &Snapshot{
		Version:        version,
		LoadedAt:       time.Now(),
		RoleRules:      make(map[string][]acl.Rule, len(rows.Roles)),
		DeniedSubjects: make(map[string]time.Time, len(rows.Denied)),
	}
	if err := s.buildRoles(rows, log); err != nil {
		return nil, err
	}
	for _, d := range rows.Denied {
		s.DeniedSubjects[d.Subject] = d.ExpiresAt
	}

	policies := make([]retention.Policy, 0, len(rows.Policies))
	for _, p := range rows.Policies {
		if !topic.ValidFilter(p.TopicFilter) || p.TTLSeconds <= 0 {
			log.Warn("skipping invalid retained message policy", "filter", p.TopicFilter)
			continue
		}
		policies = append(policies, retention.Policy{Filter: p.TopicFilter, TTL: time.Duration(p.TTLSeconds) * time.Second})
	}
	s.Retention = retention.NewPolicies(policies)
	return s, nil
}

func (s *Snapshot) buildRoles(rows Rows, log *slog.Logger) error {
	roleNames := make(map[int64]string, len(rows.Roles))
	for _, r := range rows.Roles {
		roleNames[r.ID] = r.Name
		s.RoleRules[r.Name] = nil
	}
	for _, r := range rows.Rules {
		name, ok := roleNames[r.RoleID]
		if !ok {
			continue
		}
		// Anything but an exact ALLOW denies.
		allow := r.Permission == "ALLOW"
		action, ok := acl.ParseAction(r.Action)
		if !ok {
			if !allow {
				return fmt.Errorf("role %q has a DENY rule on topic filter %q with unknown action %q", name, r.TopicFilter, r.Action)
			}
			log.Warn("skipping ACL rule with unknown action", "role", name, "action", r.Action)
			continue
		}
		if !validRuleFilter(r.TopicFilter) {
			if !allow {
				return fmt.Errorf("role %q has a DENY rule with invalid topic filter %q", name, r.TopicFilter)
			}
			log.Warn("skipping ACL rule with invalid topic filter", "role", name, "filter", r.TopicFilter)
			continue
		}
		s.RoleRules[name] = append(s.RoleRules[name], acl.Rule{
			Filter: r.TopicFilter,
			Action: action,
			Allow:  allow,
		})
	}
	return nil
}

// validRuleFilter reports whether f is a valid topic filter whose only
// variables are ${username} and ${clientid}.
func validRuleFilter(f string) bool {
	f = strings.NewReplacer("${username}", "u", "${clientid}", "c").Replace(f)
	return topic.ValidFilter(f) && !strings.Contains(f, "${")
}
