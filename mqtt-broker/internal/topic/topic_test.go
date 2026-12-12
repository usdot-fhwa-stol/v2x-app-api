package topic

import (
	"sort"
	"testing"
)

func TestMatch(t *testing.T) {
	cases := []struct {
		filter, topic string
		want          bool
	}{
		{"a/b/c", "a/b/c", true},
		{"a/b/c", "a/b", false},
		{"a/b", "a/b/c", false},
		{"a/+/c", "a/b/c", true},
		{"a/+/c", "a/b/d", false},
		{"a/+", "a/", true},
		{"+/+", "/finance", true},
		{"+", "/finance", false},
		{"a/#", "a", true},
		{"a/#", "a/b/c", true},
		{"a/#", "ab", false},
		{"#", "a/b", true},
		{"#", "$SYS/broker", false},
		{"+/broker", "$SYS/broker", false},
		{"$SYS/#", "$SYS/broker/uptime", true},
		{"MAP/unsigned/J2735/+/+", "MAP/unsigned/J2735/DDOT/2062", true},
		{"TIM/unsigned/J2735/#", "TIM/unsigned/J2735/d/p/3/w/j/z/b", true},
	}
	for _, c := range cases {
		if got := Match(c.filter, c.topic); got != c.want {
			t.Errorf("Match(%q, %q) = %v, want %v", c.filter, c.topic, got, c.want)
		}
	}
}

func TestCovers(t *testing.T) {
	cases := []struct {
		rule, sub string
		want      bool
	}{
		{"#", "a/b", true},
		{"#", "#", true},
		{"#", "$SYS/#", false},
		{"a/#", "a/+/c", true},
		{"a/#", "a", true},
		{"a/#", "a/#", true},
		{"a/+", "a/#", false},
		{"a/+", "a/+", true},
		{"a/+", "a/b", true},
		{"a/b", "a/+", false},
		{"a/+/c", "a/+/c", true},
		{"a/+/c", "a/+/+", false},
		{"+/b", "a/b", true},
		{"+", "$SYS", false},
		{"a/b/c", "a/b", false},
		{"a/b", "a/b/c", false},
		{"$SYS/#", "$SYS/broker/#", true},
	}
	for _, c := range cases {
		if got := Covers(c.rule, c.sub); got != c.want {
			t.Errorf("Covers(%q, %q) = %v, want %v", c.rule, c.sub, got, c.want)
		}
	}
}

func TestCoversEqualsMatchForTopicNames(t *testing.T) {
	filters := []string{"#", "a/#", "a/+", "+/b", "a/b", "+/+/#", "$SYS/#"}
	topics := []string{"a", "a/b", "a/b/c", "x/b", "$SYS/x", "/b"}
	for _, f := range filters {
		for _, tp := range topics {
			if Covers(f, tp) != Match(f, tp) {
				t.Errorf("Covers(%q, %q) != Match", f, tp)
			}
		}
	}
}

func TestIntersects(t *testing.T) {
	cases := []struct {
		a, b string
		want bool
	}{
		{"a/#", "a/secret/#", true},
		{"a/+", "a/b", true},
		{"a/+", "a", false},
		{"a/#", "a", true},
		{"a/b", "a/c", false},
		{"+/b", "a/+", true},
		{"#", "$SYS/#", false},
		{"$SYS/#", "$SYS/broker", true},
		{"a/+/c", "a/b/+", true},
		{"a/+/c", "a/b/d", false},
	}
	for _, c := range cases {
		if got := Intersects(c.a, c.b); got != c.want {
			t.Errorf("Intersects(%q, %q) = %v, want %v", c.a, c.b, got, c.want)
		}
		if got := Intersects(c.b, c.a); got != c.want {
			t.Errorf("Intersects(%q, %q) = %v, want %v (reversed)", c.b, c.a, got, c.want)
		}
	}
}

func TestStripShare(t *testing.T) {
	if f, ok := StripShare("$share/group/a/b"); !ok || f != "a/b" {
		t.Errorf("got %q %v", f, ok)
	}
	if f, ok := StripShare("$SHARE/g/#"); !ok || f != "#" {
		t.Errorf("got %q %v", f, ok)
	}
	if f, ok := StripShare("a/b"); ok || f != "a/b" {
		t.Errorf("got %q %v", f, ok)
	}
}

func TestValidFilter(t *testing.T) {
	valid := []string{"a", "a/b", "#", "+", "a/+/c", "a/#", "/", "+/+", "$SYS/#"}
	invalid := []string{"", "a/#/b", "a+", "a/b#", "#a", "a\x00b", string([]byte{0xff})}
	for _, f := range valid {
		if !ValidFilter(f) {
			t.Errorf("ValidFilter(%q) = false", f)
		}
	}
	for _, f := range invalid {
		if ValidFilter(f) {
			t.Errorf("ValidFilter(%q) = true", f)
		}
	}
	if ValidTopic("a/+") || !ValidTopic("a/b") {
		t.Error("ValidTopic wrong")
	}
}

func TestCompareSpecificity(t *testing.T) {
	filters := []string{"#", "MAP/#", "MAP/+/x", "MAP/a/#", "MAP/a/x", "+/a/x", "MAP/a"}
	sort.Slice(filters, func(i, j int) bool { return CompareSpecificity(filters[i], filters[j]) > 0 })
	want := []string{"MAP/a", "MAP/a/x", "MAP/a/#", "MAP/+/x", "MAP/#", "+/a/x", "#"}
	for i := range want {
		if filters[i] != want[i] {
			t.Fatalf("order = %v, want %v", filters, want)
		}
	}
	if CompareSpecificity("a/b", "a/b") != 0 {
		t.Error("equal filters must compare equal")
	}
}

func BenchmarkMatch(b *testing.B) {
	for i := 0; i < b.N; i++ {
		Match("MAP/unsigned/J2735/+/#", "MAP/unsigned/J2735/DDOT/d/p/3/w/j/z/b")
	}
}
