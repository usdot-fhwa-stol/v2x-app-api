// Package acl evaluates role-based publish and subscribe rules.
//
// Rules come from the roles assigned to a user. A rule allows or denies
// publishing, subscribing (which includes receiving), or both, on the topics
// matched by its filter. Any matching DENY wins over any matching ALLOW, and a
// topic no rule matches is denied.
package acl

import (
	"strings"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// Action says what a rule applies to.
type Action uint8

const (
	Publish   Action = 1 << iota // publishing to a topic
	Subscribe                    // subscribing to a filter and receiving messages
	All       = Publish | Subscribe
)

// ParseAction converts the database value (PUBLISH, SUBSCRIBE, ALL).
func ParseAction(s string) (Action, bool) {
	switch strings.ToUpper(s) {
	case "PUBLISH":
		return Publish, true
	case "SUBSCRIBE":
		return Subscribe, true
	case "ALL":
		return All, true
	}
	return 0, false
}

// Rule is one ACL entry. Filter may contain ${username} and ${clientid}.
type Rule struct {
	Filter string
	Action Action
	Allow  bool
}

const (
	usernameVar = "${username}"
	clientIDVar = "${clientid}"
)

// RuleSet is a compiled rule list for one client, with variables replaced.
// It is immutable and safe for concurrent use.
type RuleSet struct {
	pubAllow, pubDeny []string
	subAllow, subDeny []string
}

// Compile replaces ${username} and ${clientid} in the rules and groups them for
// fast evaluation. A rule whose variable can't be filled safely (the value is
// empty or contains '/', '+', '#' or NUL) is dropped: an ALLOW rule then
// grants nothing, and a DENY rule is widened to deny the whole filter with the
// variable level replaced by '#' so a missing value can never open access.
func Compile(rules []Rule, username, clientID string) *RuleSet {
	rs := &RuleSet{}
	for _, r := range rules {
		f, ok := substitute(r.Filter, username, clientID)
		if !ok {
			if r.Allow {
				continue
			}
			f = widen(r.Filter)
		}
		if !topic.ValidFilter(f) {
			continue
		}
		if r.Action&Publish != 0 {
			if r.Allow {
				rs.pubAllow = append(rs.pubAllow, f)
			} else {
				rs.pubDeny = append(rs.pubDeny, f)
			}
		}
		if r.Action&Subscribe != 0 {
			if r.Allow {
				rs.subAllow = append(rs.subAllow, f)
			} else {
				rs.subDeny = append(rs.subDeny, f)
			}
		}
	}
	return rs
}

func safeValue(v string) bool {
	return v != "" && !strings.ContainsAny(v, "/+#\x00")
}

func substitute(filter, username, clientID string) (string, bool) {
	if !strings.Contains(filter, "${") {
		return filter, true
	}
	if strings.Contains(filter, usernameVar) {
		if !safeValue(username) {
			return "", false
		}
		filter = strings.ReplaceAll(filter, usernameVar, username)
	}
	if strings.Contains(filter, clientIDVar) {
		if !safeValue(clientID) {
			return "", false
		}
		filter = strings.ReplaceAll(filter, clientIDVar, clientID)
	}
	return filter, true
}

// widen replaces everything from the first level holding a variable with '#'.
func widen(filter string) string {
	levels := strings.Split(filter, "/")
	for i, l := range levels {
		if strings.Contains(l, "${") {
			return strings.Join(append(levels[:i:i], "#"), "/")
		}
	}
	return filter
}

// CanPublish reports whether the client may publish to the topic name.
func (rs *RuleSet) CanPublish(topicName string) bool {
	if rs == nil {
		return false
	}
	for _, f := range rs.pubDeny {
		if topic.Match(f, topicName) {
			return false
		}
	}
	for _, f := range rs.pubAllow {
		if topic.Match(f, topicName) {
			return true
		}
	}
	return false
}

// CanRead reports whether the client may subscribe to a filter, or receive a
// message published to a topic name (a topic name is a filter without
// wildcards). A subscription must lie entirely inside an ALLOW rule. It is
// refused when it lies entirely inside a DENY rule; when it only overlaps a
// DENY rule it is accepted, and the denied topics are filtered out on delivery
// because the broker checks each delivered message with CanRead too.
func (rs *RuleSet) CanRead(filter string) bool {
	if rs == nil {
		return false
	}
	f, _ := topic.StripShare(filter)
	for _, d := range rs.subDeny {
		if topic.Covers(d, f) {
			return false
		}
	}
	for _, a := range rs.subAllow {
		if topic.Covers(a, f) {
			return true
		}
	}
	return false
}

// CanReceiveWide reports whether the client may receive a wide-area message,
// given the filter of the cells the message covers (its placeholder levels
// replaced by '+'). The message applies to every cell in the area, so it is
// allowed when an ALLOW rule includes any of them, and refused when a DENY
// rule covers the whole area.
func (rs *RuleSet) CanReceiveWide(cells string) bool {
	if rs == nil {
		return false
	}
	for _, d := range rs.subDeny {
		if topic.Covers(d, cells) {
			return false
		}
	}
	for _, a := range rs.subAllow {
		if topic.Intersects(a, cells) {
			return true
		}
	}
	return false
}

// Empty reports whether the rule set grants nothing.
func (rs *RuleSet) Empty() bool {
	return rs == nil || (len(rs.pubAllow) == 0 && len(rs.subAllow) == 0)
}
