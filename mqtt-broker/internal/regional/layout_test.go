package regional

import (
	"errors"
	"math/rand/v2"
	"slices"
	"testing"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

const (
	pfx  = "region/v1/"
	area = pfx + "d/n/h/1/d/p/"
)

var layout = Layout{Prefixes: []string{"region/v1"}, MinPrecision: 6, MaxPrecision: 8}

func TestLayoutValidate(t *testing.T) {
	good := []Layout{
		layout,
		{MinPrecision: 1, MaxPrecision: 12}, // off
		{Prefixes: []string{"a"}, MinPrecision: 7, MaxPrecision: 7},
		{Prefixes: []string{"a/b", "a/bc"}, MinPrecision: 6, MaxPrecision: 8}, // they only share characters
	}
	for _, l := range good {
		if err := l.Validate(); err != nil {
			t.Errorf("%+v: %v", l, err)
		}
	}
	bad := []Layout{
		{MinPrecision: 0, MaxPrecision: 8},
		{MinPrecision: 8, MaxPrecision: 7},
		{MinPrecision: 6, MaxPrecision: 13},
	}
	for _, prefixes := range [][]string{{"a/"}, {"a/+"}, {"a/#"}, {""}, {"a/b", "a/b"}, {"a/b", "a"}, {"a", "a/b"}} {
		bad = append(bad, Layout{Prefixes: prefixes, MinPrecision: 6, MaxPrecision: 8})
	}
	for _, l := range bad {
		if l.Validate() == nil {
			t.Errorf("%+v: want an error", l)
		}
	}
}

func TestParse(t *testing.T) {
	const rest = "/Software/Application/v/j2735/TIM"
	valid := []struct {
		topic, base, rest string
		depth             int
	}{
		{area + "x/y" + rest, area + "x/y", rest, 0},
		{area + "x" + rest, area + "x", rest, 1},
		{pfx + "d/n/h/1/d/p" + rest, pfx + "d/n/h/1/d/p", rest, 2},
		{pfx + "d/n/h/1/d/p", pfx + "d/n/h/1/d/p", "", 2},
		{area + "x/y", area + "x/y", "", 0},
		{area + "xy/z", pfx + "d/n/h/1/d/p", "/xy/z", 2},           // a level of two characters starts the rest
		{area + "TIM/7/A/-", pfx + "d/n/h/1/d/p", "/TIM/7/A/-", 2}, // only its first level is checked
		{area + "x/y/20", area + "x/y", "/20", 0},                  // a numeric message ID
		{area + "x/\u00e9\u00e9", area + "x", "/\u00e9\u00e9", 1},  // characters, not bytes
	}
	for _, c := range valid {
		p, under, err := layout.parse(c.topic)
		if !under || err != nil || p.Area != (topic.Area{Base: c.base, Rest: c.rest, Depth: c.depth}) {
			t.Errorf("parse(%s) = %+v, %v, %v", c.topic, p.Area, under, err)
		}
		if _, wide := layout.WideArea(c.topic); wide != (c.depth > 0) {
			t.Errorf("WideArea(%s) = %v", c.topic, wide)
		}
	}
	invalid := []string{
		pfx + "d/n/h/1/d" + rest,    // below the minimum precision
		pfx + "status",              // no geohash
		pfx,                         // an empty level
		area + "A/y" + rest,         // uppercase
		area + "X" + rest,           // uppercase: must not widen to level 6
		area + "a/y" + rest,         // not a geohash character
		area + "-/-" + rest,         // not a geohash character
		area + "x/y/z" + rest,       // more geohash levels than a cell has
		area + "x/y/7/TIM",          // the rest could be a geohash level
		area + "x//TIM",             // an empty level
		area + "x/",                 // the same at the end
		area + "\u00e9/TIM",         // one character of two bytes
		pfx + "D/N/H/1/D/P/X/Y/TIM", // uppercase throughout
		area + "x/+/TIM",            // a wildcard
	}
	for _, name := range invalid {
		if err := layout.ValidatePublish(name); !errors.Is(err, ErrInvalidTopic) {
			t.Errorf("%s: got %v, want ErrInvalidTopic", name, err)
		}
		if _, wide := layout.WideArea(name); wide {
			t.Errorf("%s: taken for a wide-area topic", name)
		}
	}
	for _, name := range []string{"v1/g32/d/n/h/20", "region/v1", "region/v10/d/TIM", "other"} {
		if _, under, err := layout.parse(name); under || err != nil {
			t.Errorf("%s: under the prefix = %v, %v", name, under, err)
		}
	}
	if err := (Layout{MinPrecision: 6, MaxPrecision: 8}).ValidatePublish(pfx + "x"); err != nil {
		t.Errorf("feature off: %v", err)
	}
}

func TestParseOtherPrecisions(t *testing.T) {
	l := Layout{Prefixes: []string{"r"}, MinPrecision: 2, MaxPrecision: 5}
	for name, depth := range map[string]int{"r/d/n/TIM": 3, "r/d/n/h/1/TIM": 1, "r/d/n/h/1/d/TIM": 0} {
		if p, _, err := l.parse(name); err != nil || p.Depth != depth {
			t.Errorf("parse(%s): depth %d, %v; want %d", name, p.Depth, err, depth)
		}
	}
	for _, name := range []string{"r/d/TIM", "r/d/n/h/1/d/p/TIM"} {
		if l.ValidatePublish(name) == nil {
			t.Errorf("%s accepted", name)
		}
	}
}

func TestFilterKeys(t *testing.T) {
	l := layout
	l.Prefixes = []string{"region/v1", "region/v2", "$v2x/v1"}
	key := func(prefix string, precision int, geohash string) areaKey { return areaKey{prefix, precision, geohash} }
	const g6, g7 = "/d/n/h/1/d/p", "/d/n/h/1/d/p/x"
	both := []areaKey{key("region/v1", 6, g6), key("region/v1", 7, g7)}
	cases := []struct {
		filter string
		keys   []areaKey
	}{
		{area + "x/+/#", both},
		{area + "x/y/+/+/+/+/TIM", both},
		{area + "x/y", both},
		{area + "x/#", both[:1]},
		{area + "x/TIM", both[:1]},
		{area + "+/y/#", []areaKey{both[0], key("region/v1", 7, "")}},
		{pfx + "d/n/h/1/+/p/x/#", []areaKey{key("region/v1", 6, "")}},
		{"region/+/d/n/h/1/d/p/x/#", []areaKey{both[0], key("region/v2", 6, g6)}},
		{"+/v1/d/n/h/1/d/p/x/#", both[:1]}, // '+' doesn't match "$v2x"
		{area + "#", nil},                  // MQTT matching already reaches it
		{area + "TIM/#", nil},
		{area + "X/#", nil}, // not a geohash character
		{pfx + "d/n/h/#", nil},
		{pfx + "d/n/h/1/d/p", nil},
		{"#", nil},
		{"region/+", nil},
		{"region/v3/d/n/h/1/d/p/x/#", nil},
		{"$share/g/" + area + "x/+/#", nil},
	}
	for _, c := range cases {
		if keys := l.filterKeys(c.filter); !slices.Equal(keys, c.keys) {
			t.Errorf("filterKeys(%s) = %+v, want %+v", c.filter, keys, c.keys)
		}
	}
}

func TestIndex(t *testing.T) {
	x := newIndex[string]()
	k6, k7 := areaKey{"r", 6, "/d"}, areaKey{"r", 7, "/d/x"}
	yes, no := func() bool { return true }, func() bool { return false }
	x.set("a", yes, k6, k7)
	x.set("b", yes, k6)
	x.set("b", yes, k6)
	count := func(keys ...areaKey) (n int) {
		x.each(func(string) { n++ }, keys...)
		return n
	}
	if count(k6) != 2 || count(k7) != 1 || count(k6.all()) != 0 {
		t.Fatalf("index %+v", x.byArea)
	}
	x.set("a", no, k6, k7)
	x.set("b", no, k6)
	x.set("c", no, k6)
	if len(x.byArea) != 0 {
		t.Fatalf("after removing everything: %+v", x.byArea)
	}
}

// Every filter that reaches a wide-area topic must either match it as MQTT
// does or be filed under one of the topic's keys.
func TestIndexMissesNothing(t *testing.T) {
	rng := rand.New(rand.NewPCG(1, 2))
	l := Layout{Prefixes: []string{"r/1", "r/2"}, MinPrecision: 2, MaxPrecision: 4}
	levels := []string{"x", "y", "+", "+", "A", "App"}
	indexed := 0
	for range 100_000 {
		name := []string{"r/1", "r/2"}[rng.IntN(2)]
		for range 2 + rng.IntN(2) {
			name += "/" + levels[rng.IntN(2)]
		}
		name += []string{"", "/App", "/App/x"}[rng.IntN(3)]
		filter := []string{"r/1", "r/+", "+/2", "+/+"}[rng.IntN(4)]
		for range rng.IntN(7) {
			filter += "/" + levels[rng.IntN(len(levels))]
		}
		filter += []string{"", "/#"}[rng.IntN(2)]

		p, ok := l.wide(name)
		if !ok {
			t.Fatalf("%s isn't wide", name)
		}
		if !p.Reached(filter) || topic.Match(filter, name) {
			continue
		}
		indexed++
		keys := l.filterKeys(filter)
		if !slices.Contains(keys, p.key) && !slices.Contains(keys, p.key.all()) {
			t.Fatalf("filter %s reaches %s but has the keys %+v", filter, name, keys)
		}
	}
	if indexed < 1000 {
		t.Errorf("only %d filters needed the index", indexed)
	}
}
