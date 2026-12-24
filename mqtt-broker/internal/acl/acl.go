// Package acl evaluates role-based publish and subscribe rules.
//
// Rules come from the roles in a client's token. A rule allows or denies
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
// variable level replaced by '#' so a missing value can never open access. The
// same applies to a value that starts with '$' at the start of a filter, which
// would reach $SYS topics; a DENY rule then also keeps the value as it is,
// because '#' doesn't match those topics.
func Compile(rules []Rule, username, clientID string) *RuleSet {
	rs := &RuleSet{}
	for _, r := range rules {
		f, ok := substitute(r.Filter, username, clientID)
		if !ok {
			if r.Allow {
				continue
			}
			f = widen(r.Filter)
		} else if strings.HasPrefix(r.Filter, "${") && strings.HasPrefix(f, "$") {
			if r.Allow {
				continue
			}
			rs.add(r, widen(r.Filter))
		}
		if !topic.ValidFilter(f) {
			continue
		}
		rs.add(r, f)
	}
	return rs
}
func (rs *RuleSet) add(r Rule, f string) {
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

// CanPublishWide reports whether the client may publish to a wide-area topic.
//
// An ALLOW rule must name the area or a larger one: rights to some of the
// cells, or to all of them one by one, aren't rights to the area. A '+' right
// after the area's geohash may stand for a smaller area, so a rule such as
// "p/+/#" doesn't allow publishing to "p/App/TIM" although it matches.
//
// A DENY rule that matches any topic in the region refuses the publish, because
// the message would reach that part of the area.
func (rs *RuleSet) CanPublishWide(area topic.Area) bool {
	if rs == nil {
		return false
	}
	for _, d := range rs.pubDeny {
		if area.Reached(d) {
			return false
		}
	}
	for _, a := range rs.pubAllow {
		tail, ok := topic.Tail(a, area.Base)
		if ok && !strings.HasPrefix(tail, "/+") && topic.Match(tail, area.Rest) {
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

// maxAreasChecked bounds the work of one CanReceiveWide. It is well above the
// 1,057 areas it takes to check a two-level region cell by cell. Only hundreds of
// rules, or rules that mix '+' with geohash characters over many levels, reach it.
const maxAreasChecked = 4096

// CanReceiveWide reports whether the client may receive a wide-area message:
// at least one cell in the area must be allowed and not denied, considering all
// rules together. A rule that matches a topic of the region applies to every
// cell below that topic. So a DENY rule for the wide-area topic itself refuses
// the message, and an ALLOW rule for it allows all cells that aren't denied.
// If the answer takes more than maxAreasChecked steps to find, it is no.
func (rs *RuleSet) CanReceiveWide(area topic.Area) bool {
	if rs == nil {
		return false
	}
	var buf [2][8]string // keeps the common case off the heap
	c := cellCheck{rest: area.Rest, budget: maxAreasChecked}
	return c.anyCell(tails(buf[0][:0], rs.subAllow, area.Base), tails(buf[1][:0], rs.subDeny, area.Base), area.Depth, false)
}

func tails(out, filters []string, base string) []string {
	for _, f := range filters {
		if tail, ok := topic.Tail(f, base); ok {
			out = append(out, tail)
		}
	}
	return out
}

type cellCheck struct {
	rest   string
	budget int
}

// anyCell reports whether some cell in an area is allowed and not denied.
// allow and deny are the tails of the rules that can still match there, depth is
// the number of geohash levels between the area and its cells, and allowed says
// whether an ALLOW rule already covers the area.
func (c *cellCheck) anyCell(allow, deny []string, depth int, allowed bool) bool {
	if c.budget == 0 {
		return false
	}
	c.budget--
	for _, d := range deny {
		if topic.Match(d, c.rest) {
			return false
		}
	}
	for i := 0; i < len(allow) && !allowed; i++ {
		allowed = topic.Match(allow[i], c.rest)
	}
	if allowed {
		allow = nil
	}
	if depth == 0 || (allowed && len(deny) == 0) || (!allowed && len(allow) == 0) {
		return allowed
	}

	// The children that no rule names all give the same answer, so check one of
	// them, and then each named one.
	var named uint32
	for _, rules := range [2][]string{allow, deny} {
		for _, tail := range rules {
			if _, ok := topic.CutGeohash(tail); ok && tail[1] != '+' {
				named |= 1 << strings.IndexByte(topic.GeohashAlphabet, tail[1])
			}
		}
	}
	other := false
	for i := range len(topic.GeohashAlphabet) {
		if named&(1<<i) == 0 {
			if other {
				continue
			}
			other = true
		}
		ch := topic.GeohashAlphabet[i]
		if c.anyCell(below(allow, ch), below(deny, ch), depth-1, allowed) {
			return true
		}
	}
	return false
}

// below returns the tails of the rules that can match in the child area ch.
func below(tails []string, ch byte) []string {
	var out []string
	for _, tail := range tails {
		if rest, ok := topic.CutGeohash(tail); ok && (tail[1] == '+' || tail[1] == ch) {
			out = append(out, rest)
		}
	}
	return out
}
