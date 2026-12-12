package regional

import (
	"errors"
	"slices"
	"testing"
)

const (
	pfx  = "vzimp/1/Regional/"
	area = pfx + "d/n/h/1/d/p/"
)

func TestLayoutValidate(t *testing.T) {
	if err := DefaultLayout().Validate(); err != nil {
		t.Fatal(err)
	}
	if err := (Layout{}).Validate(); err != nil {
		t.Errorf("an empty layout (feature off) must be valid: %v", err)
	}
	bad := []Layout{
		{Prefixes: []string{"a"}, GeohashLevels: 8, MinWideLevel: 8},
		{Prefixes: []string{"a"}, GeohashLevels: 8, MinWideLevel: 0},
		{Prefixes: []string{"a"}, GeohashLevels: 8, MinWideLevel: 4}, // 4 placeholder levels
		{Prefixes: []string{"a/"}, GeohashLevels: 8, MinWideLevel: 6},
		{Prefixes: []string{"a/+"}, GeohashLevels: 8, MinWideLevel: 6},
		{Prefixes: []string{""}, GeohashLevels: 8, MinWideLevel: 6},
	}
	for _, l := range bad {
		if l.Validate() == nil {
			t.Errorf("%+v: want an error", l)
		}
	}
}

func TestValidatePublish(t *testing.T) {
	l := DefaultLayout()
	valid := []string{
		pfx + "d/n/h/1/d/p/x/y/Vehicle/PassengerCar/v/j2735/BSM",
		pfx + "d/n/h/1/d/p/-/-/Software/Application/v/j2735/TIM",
		pfx + "d/n/h/1/d/p/x/-/Software/Application/v/j2735/TIM/1234",
		pfx + "d/n/h/1/d/p/x/y",
		"v1/g32/d/n/h/-/-/20", // outside the prefix
		"vzimp/1/RegionalStatic/d/n/-/-/-/-/-/-/x",
	}
	for _, topic := range valid {
		if err := l.ValidatePublish(topic); err != nil {
			t.Errorf("%s: %v", topic, err)
		}
	}
	invalid := []string{
		pfx + "d/n/h/1/d/-/-/-/x",  // area shorter than level 6
		pfx + "d/n/h/1/d/p/-/y/x",  // placeholder in the middle
		pfx + "d/n/h/1/d/p/a/y/x",  // 'a' is not a geohash character
		pfx + "d/n/h/1/d/p/xy/z/x", // two characters in one level
		pfx + "d/n/h/1/d/p/x",      // too few geohash levels
		pfx + "d/n/h/1/d/p/x//x",   // empty level
	}
	for _, topic := range invalid {
		if err := l.ValidatePublish(topic); !errors.Is(err, ErrInvalidTopic) {
			t.Errorf("%s: got %v, want ErrInvalidTopic", topic, err)
		}
	}
	if err := (Layout{}).ValidatePublish(pfx + "x"); err != nil {
		t.Errorf("feature off: %v", err)
	}
}

func TestIsWideAndWiden(t *testing.T) {
	l := DefaultLayout()
	cases := []struct {
		topic, cells string
	}{
		{pfx + "d/n/h/1/d/p/-/-/S/A/v/j2735/TIM", pfx + "d/n/h/1/d/p/+/+/S/A/v/j2735/TIM"},
		{pfx + "d/n/h/1/d/p/x/-/S/A/v/j2735/TIM", pfx + "d/n/h/1/d/p/x/+/S/A/v/j2735/TIM"},
		{pfx + "d/n/h/1/d/p/x/-", pfx + "d/n/h/1/d/p/x/+"},
		{pfx + "d/n/h/1/d/p/x/y/S/A/v/j2735/TIM", ""},   // a single cell
		{pfx + "d/n/h/1/d/p/-/-/S/A/v/j2735/+", ""},     // a filter, not a topic name
		{pfx + "d/n/h/1/d/-/-/-/S/A/v/j2735/TIM", ""},   // invalid
		{"v1/g32/d/n/h/1/d/p/-/-/S/A/v/j2735/TIM", ""},  // outside the prefix
		{pfx + "d/n/h/1/d/p/x/y/S/A/v-1/j2735/TIM", ""}, // '-' outside the geohash
		{pfx + "d/n/h/1/d/p/x/y/S/A/v/-/TIM", ""},       // '-' level outside the geohash
	}
	for _, c := range cases {
		cells, ok := l.Widen(c.topic)
		if ok != (c.cells != "") || cells != c.cells {
			t.Errorf("Widen(%s) = %q, %v; want %q", c.topic, cells, ok, c.cells)
		}
		if l.IsWide(c.topic) != (c.cells != "") {
			t.Errorf("IsWide(%s) = %v", c.topic, !ok)
		}
	}
}

func TestIndexKey(t *testing.T) {
	l := DefaultLayout()
	cases := []struct {
		filter, key string
		wildcard    bool
		ok          bool
	}{
		{area + "x/+/#", pfx + "d/n/h/1/d/p", false, true},
		{area + "x/y/+/+/+/+/TIM", pfx + "d/n/h/1/d/p", false, true},
		{area + "+/y/#", pfx + "d/n/h/1/d/p", false, true},
		{pfx + "d/n/h/1/+/p/x/+/#", "", true, true},
		{area + "+/+/#", "", false, false}, // MQTT matching already reaches it
		{area + "#", "", false, false},
		{pfx + "d/n/h/#", "", false, false},
		{"$share/g/" + area + "x/+/#", "", false, false},
		{"v1/g32/d/n/h/1/d/p/x/+/#", "", false, false},
	}
	for _, c := range cases {
		key, wildcard, ok := l.indexKey(c.filter)
		if key != c.key || wildcard != c.wildcard || ok != c.ok {
			t.Errorf("indexKey(%s) = %q, %v, %v; want %q, %v, %v", c.filter, key, wildcard, ok, c.key, c.wildcard, c.ok)
		}
	}
}

func TestSubIndex(t *testing.T) {
	l := DefaultLayout()
	x := newSubIndex()
	x.add(l, "a", area+"x/+/#")
	x.add(l, "a", area+"y/+/#")
	x.add(l, "b", pfx+"d/n/h/1/+/p/x/+/#")
	x.add(l, "c", area+"+/+/#") // not indexed
	count := func() int {
		n := 0
		x.candidates(pfx+"d/n/h/1/d/p", func(string, string) { n++ })
		return n
	}
	if n := count(); n != 3 {
		t.Fatalf("got %d candidates, want 3", n)
	}
	x.remove(l, "a", area+"x/+/#")
	if n := count(); n != 2 {
		t.Fatalf("after remove: %d candidates, want 2", n)
	}
	x.removeClient("a")
	x.removeClient("b")
	if n := count(); n != 0 || len(x.byArea) != 0 || len(x.areas) != 0 || len(x.wildcard) != 0 {
		t.Fatalf("after removeClient: %d candidates, index %+v", n, x)
	}
}

func TestRetainedQueries(t *testing.T) {
	l := DefaultLayout()
	cases := []struct {
		filter string
		want   []string
	}{
		{pfx + "d/n/h/1/d/p/x/+/#", []string{pfx + "d/n/h/1/d/p/-/-/#"}},
		{pfx + "d/n/h/1/d/p/x/y/+/+/+/+/TIM/#", []string{
			pfx + "d/n/h/1/d/p/-/-/+/+/+/+/TIM/#",
			pfx + "d/n/h/1/d/p/x/-/+/+/+/+/TIM/#",
		}},
		{pfx + "d/n/h/1/d/p/x/#", []string{pfx + "d/n/h/1/d/p/-/-/#"}},
		{pfx + "d/n/h/1/d/+/x/y/#", []string{
			pfx + "d/n/h/1/d/+/-/-/#",
			pfx + "d/n/h/1/d/+/x/-/#",
		}},
		{pfx + "d/n/h/1/d/p/+/+/#", nil}, // '+' already matches the placeholders
		{pfx + "d/n/h/#", nil},           // so does '#'
		{pfx + "#", nil},
		{"v1/g32/d/n/h/1/d/p/x/+/#", nil},
		{pfx + "d/n/h/1/d/p/x", nil}, // too short to be a regional filter
	}
	for _, c := range cases {
		if got := l.RetainedQueries(c.filter); !slices.Equal(got, c.want) {
			t.Errorf("RetainedQueries(%s) = %q, want %q", c.filter, got, c.want)
		}
	}
}
