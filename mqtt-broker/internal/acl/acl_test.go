package acl

import (
	"math/rand/v2"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

func TestPublishAndRead(t *testing.T) {
	rs := Compile([]Rule{
		{Filter: "MAP/#", Action: All, Allow: true},
		{Filter: "MAP/secret/#", Action: All, Allow: false},
		{Filter: "BSM/+", Action: Publish, Allow: true},
		{Filter: "SPAT/#", Action: Subscribe, Allow: true},
	}, "alice", "car-1")

	cases := []struct {
		name string
		got  bool
		want bool
	}{
		{"publish allowed", rs.CanPublish("MAP/a"), true},
		{"publish denied by deny rule", rs.CanPublish("MAP/secret/x"), false},
		{"publish-only rule", rs.CanPublish("BSM/1"), true},
		{"publish-only rule does not allow read", rs.CanRead("BSM/1"), false},
		{"subscribe-only rule does not allow publish", rs.CanPublish("SPAT/1"), false},
		{"subscribe-only rule allows read", rs.CanRead("SPAT/1"), true},
		{"no rule", rs.CanPublish("TIM/1"), false},
		{"subscribe to broad filter that overlaps a deny", rs.CanRead("MAP/#"), true},
		{"denied topic filtered on delivery", rs.CanRead("MAP/secret/a"), false},
		{"subscribe inside deny", rs.CanRead("MAP/secret/#"), false},
		{"subscribe wider than allow", rs.CanRead("#"), false},
		{"shared subscription", rs.CanRead("$share/g/SPAT/+"), true},
		{"$SYS not covered by wildcard rules", rs.CanRead("$SYS/broker/uptime"), false},
	}
	for _, c := range cases {
		if c.got != c.want {
			t.Errorf("%s: got %v, want %v", c.name, c.got, c.want)
		}
	}
}

func TestVariables(t *testing.T) {
	rules := []Rule{
		{Filter: "devices/${clientid}/#", Action: All, Allow: true},
		{Filter: "users/${username}/inbox", Action: Subscribe, Allow: true},
	}
	rs := Compile(rules, "alice", "car-1")
	if !rs.CanPublish("devices/car-1/status") {
		t.Error("clientid substitution failed")
	}
	if rs.CanPublish("devices/car-2/status") {
		t.Error("other client's topic allowed")
	}
	if !rs.CanRead("users/alice/inbox") || rs.CanRead("users/bob/inbox") {
		t.Error("username substitution wrong")
	}

	// Unsafe values drop allow rules instead of widening them.
	rs = Compile(rules, "alice", "car/+")
	if rs.CanPublish("devices/car/+/status") || rs.CanRead("devices/#") {
		t.Error("unsafe client id must not grant access")
	}
}

func TestDenyWithUnsafeVariableIsWidened(t *testing.T) {
	rs := Compile([]Rule{
		{Filter: "#", Action: All, Allow: true},
		{Filter: "private/${username}/#", Action: All, Allow: false},
	}, "", "c")
	if rs.CanPublish("private/anyone/x") {
		t.Error("deny rule with empty username must deny the whole subtree")
	}
	if !rs.CanPublish("public/x") {
		t.Error("unrelated topic must stay allowed")
	}
}

func TestLeadingDollarValueDoesNotReachSys(t *testing.T) {
	own := Rule{Filter: "${clientid}/#", Action: All, Allow: true}
	rs := Compile([]Rule{own, {Filter: "devices/${clientid}/#", Action: All, Allow: true}}, "alice", "$SYS")
	if rs.CanRead("$SYS/#") || rs.CanRead("$SYS/broker/uptime") {
		t.Error("client id $SYS must not grant $SYS topics")
	}
	if !rs.CanRead("devices/$SYS/x") {
		t.Error("a '$' below the first level is safe")
	}

	own.Allow = false
	rs = Compile([]Rule{{Filter: "#", Action: All, Allow: true}, {Filter: "$SYS/#", Action: All, Allow: true}, own}, "alice", "$SYS")
	if rs.CanRead("$SYS/broker/uptime") || rs.CanRead("other/x") {
		t.Error("deny rule must cover both the value and the widened filter")
	}
}

func TestNilAndEmpty(t *testing.T) {
	var rs *RuleSet
	if rs.CanPublish("a") || rs.CanRead("a") {
		t.Error("nil rule set must deny everything")
	}
	if empty := Compile(nil, "u", "c"); empty.CanPublish("a") || empty.CanRead("a") {
		t.Error("no rules must deny everything")
	}
}

func TestParseAction(t *testing.T) {
	for in, want := range map[string]Action{"PUBLISH": Publish, "subscribe": Subscribe, "ALL": All} {
		if got, ok := ParseAction(in); !ok || got != want {
			t.Errorf("ParseAction(%q) = %v %v", in, got, ok)
		}
	}
	if _, ok := ParseAction("READ"); ok {
		t.Error("unknown action accepted")
	}
}

func BenchmarkCanRead(b *testing.B) {
	rs := Compile([]Rule{
		{Filter: "PSM/unsigned/J2735/+/#", Action: Subscribe, Allow: true},
		{Filter: "BSM/unsigned/J2735/+/#", Action: Subscribe, Allow: true},
		{Filter: "MAP/unsigned/J2735/+/+", Action: Subscribe, Allow: true},
		{Filter: "TIM/unsigned/J2735/#", Action: Subscribe, Allow: true},
	}, "u", "c")
	for i := 0; i < b.N; i++ {
		rs.CanRead("TIM/unsigned/J2735/d/p/3/w/j/z/b")
	}
}

// wide is the level-6 topic R/d/n/h/1/d/p/App/TIM, with level-8 cells.
var wide = topic.Area{Base: "R/d/n/h/1/d/p", Rest: "/App/TIM", Depth: 2}

const area = "R/d/n/h/1/d/p/"

func allow(action Action, filters ...string) (rules []Rule) {
	for _, f := range filters {
		rules = append(rules, Rule{Filter: f, Action: action, Allow: true})
	}
	return rules
}

func deny(action Action, filters ...string) (rules []Rule) {
	for _, f := range filters {
		rules = append(rules, Rule{Filter: f, Action: action})
	}
	return rules
}

// children returns area + one geohash level + suffix for the first n characters.
func children(area, suffix string, n int) (filters []string) {
	for _, ch := range topic.GeohashAlphabet[:n] {
		filters = append(filters, area+string(ch)+suffix)
	}
	return filters
}

func TestCanReceiveWide(t *testing.T) {
	const s = Subscribe
	var cells []string
	for _, sub := range children(area, "/", 32) {
		cells = append(cells, children(sub, "/App/TIM", 32)...)
	}
	allButOneCell := cells[:len(cells)-1]
	cases := []struct {
		name  string
		allow []Rule
		deny  []Rule
		want  bool
	}{
		{"no rules", nil, nil, false},
		{"everything", allow(s, "#"), nil, true},
		{"whole namespace", allow(s, "R/#"), nil, true},
		{"the topic itself", allow(s, area+"App/TIM"), nil, true},
		{"one cell", allow(s, area+"x/y/#"), nil, true},
		{"one level-7 area", allow(s, area+"x/App/#"), nil, true},
		{"'+' for cells", allow(s, "R/+/+/+/+/+/+/+/+/App/TIM"), nil, true},
		{"a cell outside the area", allow(s, "R/d/n/h/1/d/q/x/y/#"), nil, false},
		{"deeper than a cell", allow(s, area+"x/y/z/#"), nil, false},
		{"not a geohash character", allow(s, area+"A/y/#"), nil, false},
		{"other message type", allow(s, area+"x/y/App/MAP"), nil, false},
		{"publish rule only", allow(Publish, "R/#"), nil, false},

		{"DENY over the area", allow(s, "R/#"), deny(s, area+"#"), false},
		{"DENY on the topic itself", allow(s, "R/#"), deny(s, area+"App/TIM"), false},
		{"DENY on every cell with '+'", allow(s, "R/#"), deny(s, area+"+/+/App/TIM"), false},
		{"DENY on every level-7 topic", allow(s, "R/#"), deny(s, area+"+/App/TIM"), false},
		{"DENY on another area", allow(s, "R/#"), deny(s, "R/d/n/h/1/d/q/#"), true},
		{"DENY on another type", allow(s, "R/#"), deny(s, area+"App/MAP", area+"+/+/App/MAP"), true},
		{"DENY on one cell", allow(s, "R/#"), deny(s, area+"x/y/#"), true},
		{"ALLOW and DENY on the same cell", allow(s, area+"x/y/App/TIM"), deny(s, area+"x/y/App/TIM"), false},
		{"DENY on the cell's parent", allow(s, area+"x/y/App/TIM"), deny(s, area+"x/#"), false},
		{"one of two cells denied", allow(s, area+"x/y/#", area+"z/y/#"), deny(s, area+"x/#"), true},
		{"both cells denied", allow(s, area+"x/y/#", area+"z/y/#"), deny(s, area+"x/#", area+"+/y/#"), false},

		{"union of DENY over level 7", allow(s, "R/#"), deny(s, children(area, "/#", 32)...), false},
		{"all but one level-7 area denied", allow(s, "R/#"), deny(s, children(area, "/#", 31)...), true},
		{"and the last one's cells", allow(s, "R/#"),
			append(deny(s, children(area, "/#", 31)...), deny(s, children(area+"z/", "/#", 32)...)...), false},
		{"union of DENY by the last level", allow(s, "R/#"), deny(s, children(area+"+/", "/#", 32)...), false},
		{"all but one last level denied", allow(s, "R/#"), deny(s, children(area+"+/", "/#", 31)...), true},
		{"ALLOW on the topic itself, every cell denied", allow(s, area+"App/TIM"), deny(s, children(area, "/#", 32)...), false},
		{"every cell denied one by one", allow(s, "R/#"), deny(s, cells...), false},
		{"all but one cell denied one by one", allow(s, "R/#"), deny(s, allButOneCell...), true},
	}
	for _, c := range cases {
		if got := Compile(append(c.allow, c.deny...), "u", "c").CanReceiveWide(wide); got != c.want {
			t.Errorf("%s: got %v, want %v", c.name, got, c.want)
		}
	}
	if (*RuleSet)(nil).CanReceiveWide(wide) {
		t.Error("nil rule set must deny")
	}
}

func TestCanReceiveWideAtOtherDepths(t *testing.T) {
	deep := topic.Area{Base: "R/d", Rest: "/App/TIM", Depth: 11}
	cell := "R/d/n/h/1/d/p/x/y/0/1/2/3/"
	rules := allow(Subscribe, cell+"#")
	if !Compile(rules, "u", "c").CanReceiveWide(deep) {
		t.Error("a cell 11 levels down is not found")
	}
	if Compile(append(rules, deny(Subscribe, "R/+/+/+/1/#")...), "u", "c").CanReceiveWide(deep) {
		t.Error("the only allowed cell is denied")
	}
	one := topic.Area{Base: "R/d", Rest: "", Depth: 1}
	if !Compile(append(allow(Subscribe, "R/#"), deny(Subscribe, children("R/d/", "", 31)...)...), "u", "c").CanReceiveWide(one) {
		t.Error("one cell of a topic without a rest remains")
	}
	if Compile(append(allow(Subscribe, "R/#"), deny(Subscribe, children("R/d/", "", 32)...)...), "u", "c").CanReceiveWide(one) {
		t.Error("all cells of a topic without a rest are denied")
	}
}

// DENY rules for each character at each level, with '+' at the others, keep
// every branch alive down to the cells. The check must give up and refuse.
func TestCanReceiveWideIsBounded(t *testing.T) {
	rules := allow(Subscribe, "R/#")
	for level := range 12 {
		rules = append(rules, deny(Subscribe,
			children("R/"+strings.Repeat("+/", level), strings.Repeat("/+", 11-level)+"/TIM", 32)...)...)
	}
	rs := Compile(rules, "u", "c")
	start := time.Now()
	if rs.CanReceiveWide(topic.Area{Base: "R", Rest: "/TIM", Depth: 12}) {
		t.Error("every cell is denied")
	}
	if d := time.Since(start); d > 10*time.Second {
		t.Errorf("took %v", d)
	}
}

func TestCanPublishWide(t *testing.T) {
	const p = Publish
	whole := allow(p, "R/#")
	cases := []struct {
		name  string
		rules []Rule
		want  bool
	}{
		{"whole namespace", whole, true},
		{"the area", allow(p, area+"#"), true},
		{"the topic itself", allow(p, area+"App/TIM"), true},
		{"any area of this size", allow(p, "R/+/+/+/+/+/+/App/#"), true},
		{"a level-7 area", allow(p, area+"x/#"), false},
		{"one cell", allow(p, area+"x/y/#"), false},
		{"every cell, one by one", allow(p, children(area, "/#", 32)...), false},
		{"every cell with '+'", allow(p, area+"+/+/#"), false},
		{"'+' that matches the rest", allow(p, area+"+/TIM"), false},
		{"any smaller area", allow(p, "R/+/+/+/+/+/+/+/#"), false},
		{"subscribe rule", allow(Subscribe, "R/#"), false},
		{"DENY on the topic itself", append(deny(p, area+"App/#"), whole...), false},
		{"DENY on one cell", append(deny(p, area+"x/y/App/TIM"), whole...), false},
		{"DENY on a level-7 area", append(deny(p, area+"x/#"), whole...), false},
		{"DENY on a level-7 topic", append(deny(p, area+"x/App/TIM"), whole...), false},
		{"DENY on a cell with '+'", append(deny(p, "R/+/+/+/+/+/+/x/+/App/+"), whole...), false},
		{"DENY outside the area", append(deny(p, "R/d/n/h/1/d/q/x/#"), whole...), true},
		{"DENY on another message type", append(deny(p, area+"x/y/App/MAP"), whole...), true},
		{"DENY on subscribing", append(deny(Subscribe, area+"x/#"), whole...), true},
	}
	for _, c := range cases {
		if got := Compile(c.rules, "u", "c").CanPublishWide(wide); got != c.want {
			t.Errorf("%s: got %v, want %v", c.name, got, c.want)
		}
	}
	if (*RuleSet)(nil).CanPublishWide(wide) {
		t.Error("nil rule set must deny")
	}
}

func BenchmarkCanReceiveWide(b *testing.B) {
	for name, rules := range map[string][]Rule{
		"allow":      allow(Subscribe, "R/#", "v1/g32/#"),
		"cell":       append(allow(Subscribe, "R/#"), deny(Subscribe, area+"x/y/#")...),
		"level7deny": append(allow(Subscribe, "R/#"), deny(Subscribe, children(area, "/#", 32)...)...),
	} {
		rs := Compile(rules, "u", "c")
		b.Run(name, func(b *testing.B) {
			b.ReportAllocs()
			for range b.N {
				rs.CanReceiveWide(wide)
			}
		})
	}
}

// TestWideChecksMatchDefinition compares both checks, for random rules, with
// a walk over every topic in the region.
func TestWideChecksMatchDefinition(t *testing.T) {
	rng := rand.New(rand.NewPCG(1, 2))
	levels := []string{"x", "y", "+", "+", "A", "App", "TIM"}
	filter := func() string {
		f := "R/d"
		for range rng.IntN(5) {
			f += "/" + levels[rng.IntN(len(levels))]
		}
		if rng.IntN(3) == 0 {
			f += "/#"
		}
		return f
	}
	area := topic.Area{Base: "R/d", Rest: "/App/TIM", Depth: 2}
	matches := func(filters []string, name string) bool {
		return slices.ContainsFunc(filters, func(f string) bool { return topic.Match(f, name) })
	}
	results := map[bool]int{}
	for range 20_000 {
		rs := &RuleSet{}
		for range 1 + rng.IntN(3) {
			rs.subAllow = append(rs.subAllow, filter())
		}
		for range rng.IntN(5) {
			rs.subDeny = append(rs.subDeny, filter())
		}
		rs.pubAllow, rs.pubDeny = []string{"#"}, rs.subDeny

		readable, denied := false, false
		// "z" stands for the characters that no rule names.
		for _, a := range []string{"/x", "/y", "/z"} {
			for _, b := range []string{"/x", "/y", "/z"} {
				names := []string{"R/d/App/TIM", "R/d" + a + "/App/TIM", "R/d" + a + b + "/App/TIM"}
				deny := slices.ContainsFunc(names, func(n string) bool { return matches(rs.subDeny, n) })
				allow := slices.ContainsFunc(names, func(n string) bool { return matches(rs.subAllow, n) })
				readable = readable || (allow && !deny)
				denied = denied || deny
			}
		}
		results[readable]++
		if got := rs.CanReceiveWide(area); got != readable {
			t.Fatalf("CanReceiveWide = %v, want %v: %+v", got, readable, rs)
		}
		if got := rs.CanPublishWide(area); got != !denied {
			t.Fatalf("CanPublishWide = %v, want %v: %+v", got, !denied, rs)
		}
	}
	if results[true] < 1000 || results[false] < 1000 {
		t.Errorf("one-sided cases: %v", results)
	}
}
