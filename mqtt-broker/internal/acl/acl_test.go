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
