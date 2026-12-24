package topic

import "testing"

func TestTail(t *testing.T) {
	cases := []struct {
		filter, base, tail string
		ok                 bool
	}{
		{"R/d/n/x/#", "R/d/n", "/x/#", true},
		{"R/d/n", "R/d/n", "", true},
		{"R/d/n/#", "R/d/n", "/#", true},
		{"R/#", "R/d/n", "/#", true},
		{"#", "R/d/n", "/#", true},
		{"+/+/n/TIM", "R/d/n", "/TIM", true},
		{"R/d", "R/d/n", "", false},
		{"R/d/q/#", "R/d/n", "", false},
		{"#", "$R/d", "", false},
		{"+/d/#", "$R/d", "", false},
	}
	for _, c := range cases {
		if tail, ok := Tail(c.filter, c.base); tail != c.tail || ok != c.ok {
			t.Errorf("Tail(%q, %q) = %q, %v; want %q, %v", c.filter, c.base, tail, ok, c.tail, c.ok)
		}
	}
}

func TestAreaReached(t *testing.T) {
	tim := Area{Base: "R/d/p", Rest: "/App/TIM", Depth: 2}
	bare := Area{Base: "R/d/p", Depth: 2}
	cases := []struct {
		area   Area
		filter string
		want   bool
	}{
		{tim, "R/d/p/App/TIM", true}, // the topic itself
		{tim, "R/d/p/x/App/TIM", true},
		{tim, "R/d/p/x/y/App/TIM", true},
		{tim, "R/d/p/x/y/App/TIM/#", true},
		{tim, "R/d/p/x/y/z/App/TIM", false}, // deeper than a cell
		{tim, "R/d/p/x/y/z/#", false},
		{tim, "R/d/p/x/#", true},
		{tim, "R/#", true},
		{tim, "#", true},
		{tim, "R/+/p/x/App/#", true},
		{tim, "R/d/p/+/+/App/+", true},
		{tim, "R/d/p/x/+/TIM", true}, // '+' as a level of the rest
		{tim, "R/d/p/+/TIM", true},
		{tim, "R/d/p/+/+", true},
		{tim, "R/d/p/x/y/App/MAP", false},
		{tim, "R/d/q/x/#", false},
		{tim, "R/d/p/A/#", false}, // not geohash characters
		{tim, "R/d/p/a/#", false},
		{tim, "R/d/p/xy/#", false},
		{tim, "R/d/p/Other/App/TIM", false},
		{tim, "R/d", false},
		{bare, "R/d/p/x/y", true},
		{bare, "R/d/p/x/y/#", true},
		{bare, "R/d/p/+", true},
		{bare, "R/d/p/x/y/TIM", false},
		{Area{Base: "R/d/p", Rest: "/$x/TIM", Depth: 1}, "R/d/p/x/+/TIM", true},
	}
	for _, c := range cases {
		if got := c.area.Reached(c.filter); got != c.want {
			t.Errorf("%+v.Reached(%q) = %v, want %v", c.area, c.filter, got, c.want)
		}
	}
}
