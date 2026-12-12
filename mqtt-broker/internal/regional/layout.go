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

// Placeholder fills the geohash levels outside a wide-area publish's area.
const Placeholder = "-"

// geohashAlphabet is the geohash base32 alphabet.
const geohashAlphabet = "0123456789bcdefghjkmnpqrstuvwxyz"

// Layout describes where the geohash levels are in regional topics.
type Layout struct {
	// Prefixes are the topic levels before the geohash, without a trailing
	// '/', such as "vzimp/1/Regional". No prefixes turns the feature off.
	Prefixes []string
	// GeohashLevels is the number of geohash levels after the prefix.
	GeohashLevels int
	// MinWideLevel is the shortest area a wide-area publish may cover.
	MinWideLevel int
}

// DefaultLayout is the ETX Regional namespace.
func DefaultLayout() Layout {
	return Layout{Prefixes: []string{"vzimp/1/Regional"}, GeohashLevels: 8, MinWideLevel: 6}
}

// Validate checks the layout's settings.
func (l Layout) Validate() error {
	if len(l.Prefixes) == 0 {
		return nil
	}
	if l.GeohashLevels < 2 || l.GeohashLevels > 12 {
		return fmt.Errorf("geohash levels must be between 2 and 12, got %d", l.GeohashLevels)
	}
	if l.MinWideLevel < 1 || l.MinWideLevel >= l.GeohashLevels {
		return fmt.Errorf("minimum wide-area level must be between 1 and %d, got %d", l.GeohashLevels-1, l.MinWideLevel)
	}
	if l.GeohashLevels-l.MinWideLevel > 3 {
		return fmt.Errorf("a wide-area publish may fill at most 3 geohash levels with %q (geohash levels %d, minimum level %d)",
			Placeholder, l.GeohashLevels, l.MinWideLevel)
	}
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
	geohash []string // GeohashLevels levels, or fewer if the filter ends early with '#'
	rest    string   // what follows the geohash levels, without the leading '/'; "" if nothing
	hasRest bool
}

// split splits s after a configured prefix. ok is false when s isn't under a
// prefix or has fewer than GeohashLevels levels after it (unless one of them
// is '#', which ends a filter).
func (l Layout) split(s string) (p parsed, ok bool) {
	for _, prefix := range l.Prefixes {
		if len(s) > len(prefix) && s[len(prefix)] == '/' && strings.HasPrefix(s, prefix) {
			p.head = s[:len(prefix)+1]
			s = s[len(prefix)+1:]
			ok = true
			break
		}
	}
	if !ok {
		return p, false
	}
	p.geohash = make([]string, 0, l.GeohashLevels)
	for len(p.geohash) < l.GeohashLevels {
		i := strings.IndexByte(s, '/')
		level := s
		if i >= 0 {
			level, s = s[:i], s[i+1:]
		}
		p.geohash = append(p.geohash, level)
		if level == "#" {
			return p, i < 0
		}
		if i < 0 {
			if len(p.geohash) < l.GeohashLevels {
				return p, false
			}
			return p, true
		}
	}
	p.rest, p.hasRest = s, true
	return p, true
}

// join rebuilds a topic or filter from its parts with the given geohash levels.
func (p parsed) join(geohash []string) string {
	var b strings.Builder
	b.WriteString(p.head)
	for i, g := range geohash {
		if i > 0 {
			b.WriteByte('/')
		}
		b.WriteString(g)
	}
	if p.hasRest {
		b.WriteByte('/')
		b.WriteString(p.rest)
	}
	return b.String()
}

// ErrInvalidTopic is wrapped by ValidatePublish errors.
var ErrInvalidTopic = errors.New("invalid regional topic")

// ValidatePublish checks a topic name a client publishes to. Topics outside
// the regional prefixes are always valid. Under a prefix, each geohash level
// is one geohash character or Placeholder; placeholders may only fill the
// trailing levels, and the area left must be at least MinWideLevel long.
func (l Layout) ValidatePublish(topic string) error {
	if !l.Enabled() || !l.under(topic) {
		return nil
	}
	p, ok := l.split(topic)
	if !ok {
		return fmt.Errorf("%w: expected %d geohash levels after %q", ErrInvalidTopic, l.GeohashLevels, strings.TrimSuffix(p.head, "/"))
	}
	area := len(p.geohash)
	for i, g := range p.geohash {
		switch {
		case g == Placeholder:
			if area == len(p.geohash) {
				area = i
			}
		case area != len(p.geohash):
			return fmt.Errorf("%w: %q may only fill the last geohash levels", ErrInvalidTopic, Placeholder)
		case len(g) != 1 || strings.IndexByte(geohashAlphabet, g[0]) < 0:
			return fmt.Errorf("%w: geohash level %d is %q, not one geohash character", ErrInvalidTopic, i+1, g)
		}
	}
	if area < l.MinWideLevel {
		return fmt.Errorf("%w: a wide-area publish must keep at least %d geohash characters", ErrInvalidTopic, l.MinWideLevel)
	}
	return nil
}

// under reports whether s starts with a configured prefix and '/'.
func (l Layout) under(s string) bool {
	for _, prefix := range l.Prefixes {
		if len(s) > len(prefix) && s[len(prefix)] == '/' && strings.HasPrefix(s, prefix) {
			return true
		}
	}
	return false
}

// wide returns the parts of a valid wide-area topic name and the length of
// its area (the geohash characters before the placeholders).
func (l Layout) wide(topic string) (parsed, int, bool) {
	if !l.Enabled() || !strings.Contains(topic, "/"+Placeholder) || strings.ContainsAny(topic, "+#") {
		return parsed{}, 0, false
	}
	p, ok := l.split(topic)
	if !ok || len(p.geohash) != l.GeohashLevels || p.geohash[l.GeohashLevels-1] != Placeholder {
		return parsed{}, 0, false
	}
	if l.ValidatePublish(topic) != nil {
		return parsed{}, 0, false
	}
	area := 0
	for area < len(p.geohash) && p.geohash[area] != Placeholder {
		area++
	}
	return p, area, true
}

// IsWide reports whether topic is a valid wide-area topic name.
func (l Layout) IsWide(topic string) bool {
	_, _, ok := l.wide(topic)
	return ok
}

// Widen turns a wide-area topic name into the filter of the cells it covers,
// by replacing its placeholders with '+'. ok is false for any other topic,
// and for filters.
func (l Layout) Widen(topic string) (string, bool) {
	p, area, ok := l.wide(topic)
	if !ok {
		return "", false
	}
	g := append([]string(nil), p.geohash...)
	for i := area; i < len(g); i++ {
		g[i] = "+"
	}
	return p.join(g), true
}

// RetainedQueries returns the filters that find retained wide-area messages
// covering the cells of a subscription filter but that the filter itself
// doesn't match, because it has a literal where they have a placeholder. For
// example the filter ".../d/n/h/1/d/p/x/+/#" gives ".../d/n/h/1/d/p/-/-/#".
// It returns nil for filters outside the regional prefixes.
func (l Layout) RetainedQueries(filter string) []string {
	if !l.Enabled() {
		return nil
	}
	p, ok := l.split(filter)
	if !ok {
		return nil
	}
	var out []string
	for area := l.MinWideLevel; area < l.GeohashLevels; area++ {
		if area > len(p.geohash) || containsHash(p.geohash[:area]) {
			break // a '#' at or before the area already matches every placeholder
		}
		literal := false
		for _, g := range p.geohash[area:] {
			if g != "+" && g != "#" {
				literal = true
			}
		}
		if !literal {
			continue // '+' and '#' already match the placeholders
		}
		g := make([]string, 0, l.GeohashLevels)
		g = append(g, p.geohash[:area]...)
		for len(g) < l.GeohashLevels {
			g = append(g, Placeholder)
		}
		q := p
		if hashAt := indexHash(p.geohash); hashAt >= 0 {
			q.rest, q.hasRest = "#", true // the filter ended with '#' inside the geohash
		}
		out = append(out, q.join(g))
	}
	return out
}

func containsHash(levels []string) bool { return indexHash(levels) >= 0 }

func indexHash(levels []string) int {
	for i, g := range levels {
		if g == "#" {
			return i
		}
	}
	return -1
}
