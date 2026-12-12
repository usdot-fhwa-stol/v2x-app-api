// Package retention deletes retained messages after a per-topic time to live.
package retention

import (
	"slices"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// Policy deletes retained messages on topics matching Filter TTL after they
// were published.
type Policy struct {
	Filter string
	TTL    time.Duration
}

// Policies is an immutable, specificity-ordered policy list.
type Policies struct {
	list []Policy
}

// NewPolicies orders the policies so the most specific matching filter wins.
// Invalid filters and non-positive TTLs are dropped.
func NewPolicies(in []Policy) *Policies {
	list := make([]Policy, 0, len(in))
	for _, p := range in {
		if p.TTL > 0 && topic.ValidFilter(p.Filter) {
			list = append(list, p)
		}
	}
	slices.SortFunc(list, func(a, b Policy) int {
		return topic.CompareSpecificity(b.Filter, a.Filter)
	})
	return &Policies{list: list}
}

// TTL returns the time to live for retained messages on the topic, from the
// most specific matching policy.
func (p *Policies) TTL(topicName string) (time.Duration, bool) {
	if p == nil {
		return 0, false
	}
	for _, policy := range p.list {
		if topic.Match(policy.Filter, topicName) {
			return policy.TTL, true
		}
	}
	return 0, false
}

// Len returns the number of policies.
func (p *Policies) Len() int {
	if p == nil {
		return 0
	}
	return len(p.list)
}

// Equal reports whether both lists hold the same policies.
func (p *Policies) Equal(o *Policies) bool {
	if p.Len() != o.Len() {
		return false
	}
	if p.Len() == 0 {
		return true
	}
	return slices.Equal(p.list, o.list)
}
