package acl

import "testing"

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

func TestCanReceiveWide(t *testing.T) {
	const area = "R/d/n/h/1/d/p/+/+/TIM"
	cases := []struct {
		name  string
		rules []Rule
		want  bool
	}{
		{"whole namespace", []Rule{{Filter: "R/#", Action: Subscribe, Allow: true}}, true},
		{"one cell inside the area", []Rule{{Filter: "R/d/n/h/1/d/p/x/y/#", Action: Subscribe, Allow: true}}, true},
		{"level-7 area inside", []Rule{{Filter: "R/d/n/h/1/d/p/x/+/#", Action: Subscribe, Allow: true}}, true},
		{"cell outside the area", []Rule{{Filter: "R/d/n/h/1/d/q/x/y/#", Action: Subscribe, Allow: true}}, false},
		{"other message type", []Rule{{Filter: "R/d/n/h/1/d/p/x/y/MAP", Action: Subscribe, Allow: true}}, false},
		{"publish rule only", []Rule{{Filter: "R/#", Action: Publish, Allow: true}}, false},
		{"deny over the whole area", []Rule{
			{Filter: "R/#", Action: Subscribe, Allow: true},
			{Filter: "R/d/n/h/1/d/p/#", Action: Subscribe, Allow: false},
		}, false},
		{"deny over one cell only", []Rule{
			{Filter: "R/#", Action: Subscribe, Allow: true},
			{Filter: "R/d/n/h/1/d/p/x/y/#", Action: Subscribe, Allow: false},
		}, true},
		{"allow and deny same single cell", []Rule{
			{Filter: "R/d/n/h/1/d/p/x/y/TIM", Action: Subscribe, Allow: true},
			{Filter: "R/d/n/h/1/d/p/x/y/TIM", Action: Subscribe, Allow: false},
		}, false},
		{"allow single cell denied by parent wildcard", []Rule{
			{Filter: "R/d/n/h/1/d/p/x/y/TIM", Action: Subscribe, Allow: true},
			{Filter: "R/d/n/h/1/d/p/x/#", Action: Subscribe, Allow: false},
		}, false},
		{"two allowed cells with only one denied", []Rule{
			{Filter: "R/d/n/h/1/d/p/x/y/TIM", Action: Subscribe, Allow: true},
			{Filter: "R/d/n/h/1/d/p/z/y/TIM", Action: Subscribe, Allow: true},
			{Filter: "R/d/n/h/1/d/p/x/#", Action: Subscribe, Allow: false},
		}, true},
	}
	for _, c := range cases {
		if got := Compile(c.rules, "u", "c").CanReceiveWide(area); got != c.want {
			t.Errorf("%s: got %v, want %v", c.name, got, c.want)
		}
	}
}

func TestWideDenyUnion(t *testing.T) {
	const prefix = "R/d/n/h/1/d/p/"
	for _, suffix := range []string{"/TIM", "/+/TIM"} {
		area := prefix + "+" + suffix
		rules := []Rule{{Filter: area, Action: Subscribe, Allow: true}}
		for _, ch := range geohashAlphabet {
			rules = append(rules, Rule{Filter: prefix + string(ch) + suffix, Action: Subscribe})
		}
		if Compile(rules, "u", "c").CanReceiveWide(area) {
			t.Errorf("all cells denied in %s", area)
		}
		if !Compile(rules[:len(rules)-1], "u", "c").CanReceiveWide(area) {
			t.Errorf("one subtree remains in %s", area)
		}
	}
}
