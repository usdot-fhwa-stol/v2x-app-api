// Package regional delivers wide-area publishes.
//
// Regional topics carry a geohash after a prefix, as one topic level per
// character:
//
//	{prefix}/d/n/h/1/d/p/x/y/Vehicle/PassengerCar/vendor/j2735/TIM
//
// A sender reaches a whole area by publishing to a shorter geohash, such as
// {prefix}/d/n/h/1/d/p/Vehicle/... for the level-6 area dnh1dp. MQTT matching
// doesn't deliver that to the subscribers of the cells inside the area, so the
// hook in this package adds them, and sends retained wide-area messages to new
// cell subscriptions. Each client gets one copy, on the topic as published.
//
// # Grammar
//
// The levels after the prefix are the geohash up to the first level that isn't
// exactly one lowercase geohash character, and at most MaxPrecision of them.
// The levels after that are the rest of the topic. Its first level, if there is
// one, must be at least two characters long. Otherwise a rest such as "7/TIM"
// would read as a smaller area, and a mistyped cell such as "d/n/h/1/d/p/A"
// would read as a larger one. Such topics are refused, as are those with fewer
// than MinPrecision geohash levels.
//
// A geohash of MaxPrecision levels is a cell. A shorter one is a wide-area
// topic, and stands for the region described by topic.Area. A subscription
// filter or ACL rule applies to a wide-area message if it matches some topic in
// that region, which also settles whether a '+' is a geohash level.
package regional

import (
	"errors"
	"fmt"
	"strings"
	"unicode/utf8"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// MaxGeohash is the longest geohash precision that can be configured.
const MaxGeohash = 12

// Layout says which topics are regional.
type Layout struct {
	// Prefixes are the topic levels before the geohash, without a trailing
	// '/'. No prefixes turns the feature off.
	Prefixes []string
	// MinPrecision is the geohash length of the largest area a publish may cover.
	MinPrecision int
	// MaxPrecision is the geohash length of a cell, the smallest area.
	MaxPrecision int
}

// Validate checks the prefixes and precisions.
func (l Layout) Validate() error {
	if l.MinPrecision < 1 || l.MinPrecision > l.MaxPrecision || l.MaxPrecision > MaxGeohash {
		return fmt.Errorf("precisions must satisfy 1 <= minimum (%d) <= maximum (%d) <= %d",
			l.MinPrecision, l.MaxPrecision, MaxGeohash)
	}
	for i, p := range l.Prefixes {
		if strings.HasSuffix(p, "/") || !topic.ValidTopic(p) {
			return fmt.Errorf("invalid prefix %q", p)
		}
		for _, other := range l.Prefixes[:i] {
			if strings.HasPrefix(p+"/", other+"/") || strings.HasPrefix(other+"/", p+"/") {
				return fmt.Errorf("prefixes %q and %q overlap", other, p)
			}
		}
	}
	return nil
}

// Enabled reports whether any prefix is configured.
func (l Layout) Enabled() bool { return len(l.Prefixes) > 0 }

// ErrInvalidTopic is wrapped by ValidatePublish errors.
var ErrInvalidTopic = errors.New("invalid regional topic")

// parsed is a valid regional topic name.
type parsed struct {
	topic.Area
	key areaKey
}

// parse splits a topic name. under is false for topics outside the regional
// prefixes. For the others, err says why the topic breaks the grammar.
func (l Layout) parse(name string) (p parsed, under bool, err error) {
	prefix, ok := l.prefixOf(name)
	if !ok {
		return p, false, nil
	}
	rest, precision := name[len(prefix):], 0
	if strings.ContainsAny(rest, "+#") {
		return p, true, fmt.Errorf("%w: it has a wildcard", ErrInvalidTopic)
	}
	for precision < l.MaxPrecision {
		next, ok := topic.CutGeohash(rest)
		if !ok {
			break
		}
		rest = next
		precision++
	}
	if rest != "" {
		first, _, _ := strings.Cut(rest[1:], "/")
		if utf8.RuneCountInString(first) < 2 {
			return p, true, fmt.Errorf("%w: level %q after %d geohash levels must have at least two characters",
				ErrInvalidTopic, first, precision)
		}
	}
	if precision < l.MinPrecision {
		return p, true, fmt.Errorf("%w: it has %d geohash levels, fewer than %d", ErrInvalidTopic, precision, l.MinPrecision)
	}
	base := name[:len(name)-len(rest)]
	return parsed{
		Area: topic.Area{Base: base, Rest: rest, Depth: l.MaxPrecision - precision},
		key:  areaKey{prefix: prefix, precision: precision, geohash: base[len(prefix):]},
	}, true, nil
}

func (l Layout) prefixOf(name string) (string, bool) {
	for _, p := range l.Prefixes {
		if len(name) > len(p) && name[len(p)] == '/' && strings.HasPrefix(name, p) {
			return p, true
		}
	}
	return "", false
}

// ValidatePublish checks a topic name a client publishes to. Topics outside
// the regional prefixes are always valid.
func (l Layout) ValidatePublish(name string) error {
	_, _, err := l.parse(name)
	return err
}

// wide parses a valid wide-area topic name. ok is false for any other topic,
// and for filters with wildcards.
func (l Layout) wide(name string) (p parsed, ok bool) {
	p, under, err := l.parse(name)
	return p, under && err == nil && p.Depth > 0
}

// WideArea returns the region of a wide-area topic name. ok is false for any
// other topic, and for filters with wildcards.
func (l Layout) WideArea(name string) (area topic.Area, ok bool) {
	p, ok := l.wide(name)
	return p.Area, ok
}

// filterKeys returns the keys of the wide areas that a filter may only match
// inside, below the wide-area topic: one for each precision at which the filter
// goes on with another geohash level or '+'. It can match several prefixes with
// a '+'. Shared subscriptions have none.
func (l Layout) filterKeys(filter string) []areaKey {
	var keys []areaKey
	for _, prefix := range l.Prefixes {
		all, ok := topic.Tail(filter, prefix)
		if !ok {
			continue
		}
		tail, wildcard := all, false
		for precision := 0; precision < l.MaxPrecision; precision++ {
			next, ok := topic.CutGeohash(tail)
			if !ok {
				break
			}
			if precision >= l.MinPrecision {
				key := areaKey{prefix: prefix, precision: precision}
				if !wildcard {
					key.geohash = all[:len(all)-len(tail)]
				}
				keys = append(keys, key)
			}
			wildcard = wildcard || tail[1] == '+'
			tail = next
		}
	}
	return keys
}
