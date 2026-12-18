// Package regional delivers ETX-style wide-area publishes.
//
// Regional topics carry a geohash as one topic level per character after a
// prefix, for example
//
//	vzimp/1/Regional/d/n/h/1/d/p/x/y/Vehicle/PassengerCar/vendor/j2735/TIM
//
// A sender reaches a whole level-6 or level-7 area by filling the remaining
// geohash levels with "-" ("d/n/h/1/d/p/-/-"). In MQTT "-" is only a literal,
// so the hook in this package adds the subscribers of the cells inside the
// area to such publishes, and sends retained wide-area messages to new cell
// subscriptions. Each client gets one copy, on the topic as published.
package regional

import (
	"errors"
	"fmt"
	"strings"
)

const (
	// GeohashLevels is the number of geohash levels after a regional prefix.
	GeohashLevels = 8
	// MinWideLevel is the shortest area a wide-area publish may cover: a
	// level-6 geohash, so a publish fills at most the last two levels.
	MinWideLevel = 6
	// Placeholder fills the geohash levels outside a wide-area publish's area.
	Placeholder = "-"

	geohashAlphabet = "0123456789bcdefghjkmnpqrstuvwxyz"
)

// Layout says which topics are regional.
type Layout struct {
	// Prefixes are the topic levels before the geohash, without a trailing
	// '/', such as "vzimp/1/Regional". No prefixes turns the feature off.
	Prefixes []string
}

// DefaultLayout is the ETX Regional namespace.
func DefaultLayout() Layout {
	return Layout{Prefixes: []string{"vzimp/1/Regional"}}
}

// Validate checks the prefixes.
func (l Layout) Validate() error {
	for _, p := range l.Prefixes {
		if p == "" || strings.HasSuffix(p, "/") || strings.ContainsAny(p, "+#") {
			return fmt.Errorf("invalid regional prefix %q", p)
		}
	}
	return nil
}

// Enabled reports whether any prefix is configured.
func (l Layout) Enabled() bool { return len(l.Prefixes) > 0 }

// parsed is a topic or filter split at the geohash levels.
type parsed struct {
	head    string   // the prefix and its trailing '/'
	geohash []string // GeohashLevels levels, or fewer if a filter ends early with '#'
	rest    string   // what follows the geohash levels, without the leading '/'
	hasRest bool
}

// split splits s after a configured prefix. under is false when s isn't under
// a prefix. ok is false when s has fewer than GeohashLevels levels after the
// prefix (unless one of them is '#', which ends a filter).
func (l Layout) split(s string) (p parsed, under, ok bool) {
	for _, prefix := range l.Prefixes {
		if len(s) > len(prefix) && s[len(prefix)] == '/' && strings.HasPrefix(s, prefix) {
			p.head, s, under = s[:len(prefix)+1], s[len(prefix)+1:], true
			break
		}
	}
	if !under {
		return p, false, false
	}
	p.geohash = make([]string, 0, GeohashLevels)
	for len(p.geohash) < GeohashLevels {
		level, next, more := strings.Cut(s, "/")
		p.geohash = append(p.geohash, level)
		if level == "#" {
			return p, true, !more
		}
		if !more {
			return p, true, len(p.geohash) == GeohashLevels
		}
		s = next
	}
	p.rest, p.hasRest = s, true
	return p, true, true
}

// join rebuilds a topic or filter from its parts with the given geohash levels.
func (p parsed) join(geohash []string) string {
	var b strings.Builder
	b.WriteString(p.head)
	b.WriteString(strings.Join(geohash, "/"))
	if p.hasRest {
		b.WriteByte('/')
		b.WriteString(p.rest)
	}
	return b.String()
}

// areaKey is the level-MinWideLevel area of p, which the subscription index
// groups by.
func (p parsed) areaKey() string {
	return p.head + strings.Join(p.geohash[:MinWideLevel], "/")
}

// ErrInvalidTopic is wrapped by ValidatePublish errors.
var ErrInvalidTopic = errors.New("invalid regional topic")

// parseTopic parses a topic name a client publishes to. under is false for
// topics outside the regional prefixes. For the others, area is the number of
// geohash characters before the placeholders (GeohashLevels when there are
// none), and err says why the topic breaks the layout.
func (l Layout) parseTopic(topic string) (p parsed, area int, under bool, err error) {
	p, under, ok := l.split(topic)
	if !under {
		return p, 0, false, nil
	}
	if !ok {
		return p, 0, true, fmt.Errorf("%w: expected %d geohash levels after %q", ErrInvalidTopic, GeohashLevels, strings.TrimSuffix(p.head, "/"))
	}
	area = GeohashLevels
	for i, g := range p.geohash {
		switch {
		case g == Placeholder:
			area = min(area, i)
		case area < GeohashLevels:
			return p, 0, true, fmt.Errorf("%w: %q may only fill the last geohash levels", ErrInvalidTopic, Placeholder)
		case len(g) != 1 || strings.IndexByte(geohashAlphabet, g[0]) < 0:
			return p, 0, true, fmt.Errorf("%w: geohash level %d is %q, not one geohash character", ErrInvalidTopic, i+1, g)
		}
	}
	if area < MinWideLevel {
		return p, 0, true, fmt.Errorf("%w: a wide-area publish must keep at least %d geohash characters", ErrInvalidTopic, MinWideLevel)
	}
	return p, area, true, nil
}

// ValidatePublish checks a topic name a client publishes to. Topics outside
// the regional prefixes are always valid. Under a prefix, each geohash level
// is one geohash character or Placeholder; placeholders may only fill the
// trailing levels, and the area left must be at least MinWideLevel long.
func (l Layout) ValidatePublish(topic string) error {
	_, _, _, err := l.parseTopic(topic)
	return err
}

// wide parses a valid wide-area topic name. ok is false for any other topic,
// and for filters.
func (l Layout) wide(topic string) (p parsed, area int, ok bool) {
	if !strings.Contains(topic, "/"+Placeholder) || strings.ContainsAny(topic, "+#") {
		return p, 0, false // the cheap test for the common case
	}
	p, area, under, err := l.parseTopic(topic)
	return p, area, under && err == nil && area < GeohashLevels
}

// Widen turns a wide-area topic name into the filter of the cells it covers,
// by replacing its placeholders with '+'. ok is false for any other topic,
// and for filters.
func (l Layout) Widen(topic string) (cells string, ok bool) {
	p, area, ok := l.wide(topic)
	if !ok {
		return "", false
	}
	return p.join(widened(p.geohash, area)), true
}

func widened(geohash []string, area int) []string {
	g := append([]string(nil), geohash...)
	for i := area; i < len(g); i++ {
		g[i] = "+"
	}
	return g
}

// missesPlaceholdersFrom reports whether a filter's geohash levels miss
// wide-area topics with placeholders from level `from` on: the filter has a
// literal geohash character there where the topic has "-", and no '#' before
// it ('+' and '#' already match a placeholder).
func missesPlaceholdersFrom(geohash []string, from int) bool {
	if from >= len(geohash) || containsHash(geohash[:from]) {
		return false
	}
	for _, g := range geohash[from:] {
		if g != "+" && g != "#" && g != Placeholder {
			return true
		}
	}
	return false
}

// RetainedQueries returns the filters that find retained wide-area messages
// covering the cells of a subscription filter but that the filter itself
// doesn't match. For example the filter ".../d/n/h/1/d/p/x/+/#" gives
// ".../d/n/h/1/d/p/-/-/#". It returns nil for filters outside the regional
// prefixes.
func (l Layout) RetainedQueries(filter string) []string {
	p, _, ok := l.split(filter)
	if !ok {
		return nil
	}
	if containsHash(p.geohash) {
		p.rest, p.hasRest = "#", true // the filter ends with '#' inside the geohash
	}
	var out []string
	for area := MinWideLevel; area < GeohashLevels; area++ {
		// Only replace a literal cell character. A '+' or '-' already
		// matches the placeholder in the original or a more specific query.
		if area >= len(p.geohash) || p.geohash[area] == "#" {
			break
		}
		if p.geohash[area] == "+" || p.geohash[area] == Placeholder {
			continue
		}
		g := append(make([]string, 0, GeohashLevels), p.geohash[:area]...)
		for len(g) < GeohashLevels {
			g = append(g, Placeholder)
		}
		out = append(out, p.join(g))
	}
	return out
}

func containsHash(levels []string) bool {
	for _, g := range levels {
		if g == "#" {
			return true
		}
	}
	return false
}
