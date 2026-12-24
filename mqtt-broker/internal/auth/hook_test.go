package auth

import (
	"bytes"
	"errors"
	"io"
	"log/slog"
	"net"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth/kctest"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

var discard = slog.New(slog.DiscardHandler)

// recorder keeps the last login result.
type recorder struct {
	noMetrics
	mu   sync.Mutex
	last string
}

func (r *recorder) AuthResult(method, result string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.last = method + " " + result
}

func (r *recorder) result() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.last
}

type fixture struct {
	t       *testing.T
	kc      *kctest.Server
	server  *mqtt.Server
	hook    *Hook
	results *recorder
	snap    atomic.Pointer[snapshot.Snapshot]
	ver     uint64
}

func newFixture(t *testing.T, opts Options, rows snapshot.Rows) *fixture {
	kc := kctest.New(t)
	keys := kcauth.NewKeys(kc.URL, filepath.Join(t.TempDir(), "jwks.json"), discard)
	if err := keys.Refresh(t.Context()); err != nil {
		t.Fatal(err)
	}
	f := &fixture{t: t, kc: kc, server: mqtt.New(&mqtt.Options{Logger: discard}), results: &recorder{}}
	f.hook = NewHook(f.server, f.snap.Load, kcauth.NewValidator(kctest.Issuer, keys), opts, f.results, discard)
	f.load(rows)
	return f
}

// load swaps in a new configuration, as the reload manager does.
func (f *fixture) load(rows snapshot.Rows) {
	if old, cur := f.swap(rows); old != nil {
		f.hook.ConfigChanged(old, cur)
	}
}

func (f *fixture) swap(rows snapshot.Rows) (old, cur *snapshot.Snapshot) {
	f.ver++
	cur, err := snapshot.Build(rows, f.ver, discard)
	if err != nil {
		f.t.Fatal(err)
	}
	return f.snap.Swap(cur), cur
}

// client returns a client on a plain connection whose far end is drained.
func (f *fixture) client(id string) *mqtt.Client {
	a, b := net.Pipe()
	go io.Copy(io.Discard, b) //nolint:errcheck
	f.t.Cleanup(func() { a.Close(); b.Close() })
	return f.server.NewClient(a, "tcp", id, false)
}

// login runs both steps of a login, as Mochi does.
func (f *fixture) login(cl *mqtt.Client, pk packets.Packet) bool {
	return f.hook.OnConnect(cl, pk) == nil && f.hook.OnConnectAuthenticate(cl, pk)
}

// online logs a client in and registers it with the server.
func (f *fixture) online(id string, pk packets.Packet) *mqtt.Client {
	f.t.Helper()
	cl := f.client(id)
	if !f.login(cl, pk) {
		f.t.Fatalf("%s: login refused: %s", id, f.results.result())
	}
	f.server.Clients.Add(cl)
	return cl
}

func connect(username, token string) packets.Packet {
	return packets.Packet{Connect: packets.ConnectParams{
		UsernameFlag: true, Username: []byte(username), PasswordFlag: token != "", Password: []byte(token),
	}}
}

// as is a valid login with the roles, or with the role "vehicle".
func (f *fixture) as(username string, roles ...string) packets.Packet {
	if len(roles) == 0 {
		roles = []string{"vehicle"}
	}
	return connect(username, f.kc.Token(username, roles...))
}

func baseRows() snapshot.Rows {
	return snapshot.Rows{
		Roles: []snapshot.RoleRow{{ID: 10, Name: "vehicle"}, {ID: 11, Name: "anonymous"}, {ID: 12, Name: "restricted"}, {ID: 13, Name: "empty"}},
		Rules: []snapshot.RuleRow{
			{RoleID: 10, TopicFilter: "BSM/${username}/#", Action: "PUBLISH", Permission: "ALLOW"},
			{RoleID: 10, TopicFilter: "MAP/#", Action: "SUBSCRIBE", Permission: "ALLOW"},
			{RoleID: 10, TopicFilter: "MAP/private/#", Action: "ALL", Permission: "DENY"},
			{RoleID: 11, TopicFilter: "public/#", Action: "SUBSCRIBE", Permission: "ALLOW"},
			{RoleID: 12, TopicFilter: "MAP/secret/#", Action: "ALL", Permission: "DENY"},
		},
	}
}

func deny(rows snapshot.Rows, username string, until time.Time) snapshot.Rows {
	rows.Denied = []snapshot.DeniedRow{{Subject: "sub-" + username, ExpiresAt: until}}
	return rows
}

// without returns the rows without a role and its rules.
func without(rows snapshot.Rows, id int64) snapshot.Rows {
	out := snapshot.Rows{Denied: rows.Denied}
	for _, r := range rows.Roles {
		if r.ID != id {
			out.Roles = append(out.Roles, r)
		}
	}
	for _, r := range rows.Rules {
		if r.RoleID != id {
			out.Rules = append(out.Rules, r)
		}
	}
	return out
}

func (f *fixture) check(cl *mqtt.Client, topicName string, write, want bool) {
	f.t.Helper()
	if got := f.hook.OnACLCheck(cl, topicName, write); got != want {
		f.t.Errorf("OnACLCheck(%q, write=%v) = %v, want %v", topicName, write, got, want)
	}
}

func TestLoginResults(t *testing.T) {
	// Allowing anonymous clients must not rescue a bad token.
	f := newFixture(t, Options{AllowAnonymous: true, AnonymousRole: "anonymous"},
		deny(baseRows(), "mallory", time.Now().Add(time.Hour)))
	change := func(claim string, value any) packets.Packet {
		claims := kctest.Claims("alice", "vehicle")
		claims[claim] = value
		return connect("alice", f.kc.Sign(claims))
	}
	noUsername := f.as("alice")
	noUsername.Connect.UsernameFlag, noUsername.Connect.Username = false, nil

	for _, c := range []struct {
		name string
		pk   packets.Packet
		want string
	}{
		{"token", f.as("alice"), "jwt success"},
		{"token without a username", noUsername, "jwt success"},
		{"several roles", f.as("alice", "vehicle", "restricted", "empty"), "jwt success"},
		{"nothing", packets.Packet{}, "anonymous success"},
		{"password", connect("alice", "correct horse"), "jwt jwt_invalid"},
		{"username only", connect("alice", ""), "jwt jwt_invalid"},
		{"empty username only", connect("", ""), "jwt jwt_invalid"},
		{"expired token", change("exp", time.Now().Add(-time.Minute).Unix()), "jwt jwt_expired"},
		{"API token", change("aud", "v2x-app-api"), "jwt jwt_bad_audience"},
		{"other client", change("azp", "v2x-app-api"), "jwt jwt_bad_client"},
		{"other issuer", change("iss", "https://other.example"), "jwt jwt_invalid"},
		{"no roles", change("resource_access", nil), "jwt jwt_unknown_role"},
		{"unknown role", f.as("alice", "pilot"), "jwt jwt_unknown_role"},
		{"known and unknown role", f.as("alice", "vehicle", "pilot"), "jwt jwt_unknown_role"},
		{"other username", connect("bob", f.kc.Token("alice", "vehicle")), "jwt username_mismatch"},
		{"other case", connect("Alice", f.kc.Token("alice", "vehicle")), "jwt username_mismatch"},
		{"empty username", connect("", f.kc.Token("alice", "vehicle")), "jwt username_mismatch"},
		{"denied subject", f.as("mallory"), "jwt subject_denied"},
	} {
		cl := f.client("c")
		ok := f.login(cl, c.pk)
		if got := f.results.result(); got != c.want || ok != strings.HasSuffix(c.want, " success") {
			t.Errorf("%s: %v, %q, want %q", c.name, ok, got, c.want)
		}
		if s, stored := f.hook.Session(cl); stored != ok {
			t.Errorf("%s: session stored = %v", c.name, stored)
		} else if ok && s.Method == MethodJWT && (s.Subject != "sub-alice" || s.Username != "alice" ||
			string(cl.Properties.Username) != "alice" || time.Until(s.ExpiresAt) < 59*time.Minute) {
			t.Errorf("%s: session = %+v, client username %q", c.name, s, cl.Properties.Username)
		}
		if len(bytes.Trim(c.pk.Connect.Password, "\x00")) != 0 {
			t.Errorf("%s: the token is still in the packet", c.name)
		}
	}
}

func TestLoginIsRefusedWithoutConfiguration(t *testing.T) {
	f := newFixture(t, Options{}, baseRows())
	f.snap.Store(nil)
	if f.login(f.client("c"), f.as("alice")) {
		t.Error("accepted")
	}
}

func TestAnonymous(t *testing.T) {
	f := newFixture(t, Options{AllowAnonymous: true, AnonymousRole: "anonymous"}, baseRows())
	cl := f.online("anon", packets.Packet{})
	f.check(cl, "public/a", false, true)
	f.check(cl, "public/a", true, false)
	f.check(cl, "MAP/a", false, false)

	f.load(without(baseRows(), 11))
	f.check(cl, "public/a", false, false)

	off := newFixture(t, Options{AnonymousRole: "anonymous"}, baseRows())
	if off.login(off.client("anon"), packets.Packet{}) || off.results.result() != "anonymous anonymous_not_allowed" {
		t.Errorf("result = %q", off.results.result())
	}
}

func TestNoTokenInLogs(t *testing.T) {
	var logs bytes.Buffer
	f := newFixture(t, Options{}, baseRows())
	f.hook.log = slog.New(slog.NewTextHandler(&logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	good := f.kc.Token("alice", "vehicle")
	for _, pk := range []packets.Packet{
		connect("alice", good),
		connect("alice", good+"x"),
		connect("bob", good),
		connect(good, good), // a client that also puts the token in the wrong field
		f.as("alice", "pilot"),
	} {
		token := string(pk.Connect.Password)
		f.login(f.client("c"), pk)
		for _, part := range strings.Split(token, ".") {
			if strings.Contains(logs.String(), part) {
				t.Fatalf("the log has a part of the token: %s", logs.String())
			}
		}
	}
	for _, want := range []string{"client authenticated", "jwt_invalid", "username_mismatch", "jwt_unknown_role"} {
		if !strings.Contains(logs.String(), want) {
			t.Errorf("the log doesn't have %q", want)
		}
	}
}

func TestACLFollowsRolesAndChanges(t *testing.T) {
	rows := baseRows()
	f := newFixture(t, Options{}, rows)
	cl := f.online("car-1", f.as("alice"))
	f.check(cl, "BSM/alice/1", true, true)
	f.check(cl, "BSM/bob/1", true, false)
	f.check(cl, "MAP/#", false, true)
	f.check(cl, "MAP/a/1", false, true)
	f.check(cl, "MAP/private/1", false, false)
	f.check(cl, "MAP/secret/1", false, true)
	f.check(cl, "MAP/a/1", true, false)

	// The rules of several roles are merged, and any DENY wins.
	both := f.online("car-2", f.as("bob", "vehicle", "restricted"))
	f.check(both, "MAP/a/1", false, true)
	f.check(both, "MAP/secret/1", false, false)

	// Rule changes apply to the connected client without reconnecting.
	rows.Rules = append(rows.Rules,
		snapshot.RuleRow{RoleID: 10, TopicFilter: "TIM/#", Action: "ALL", Permission: "ALLOW"},
		snapshot.RuleRow{RoleID: 10, TopicFilter: "MAP/a/#", Action: "ALL", Permission: "DENY"})
	f.load(rows)
	f.check(cl, "TIM/x", true, true)
	f.check(cl, "MAP/a/1", false, false)
	if cl.Closed() {
		t.Error("an ACL change must not disconnect the client")
	}
}

func TestDeletedRoleFailsClosed(t *testing.T) {
	rows := baseRows()
	f := newFixture(t, Options{}, rows)
	online := f.online("online", f.as("alice", "vehicle", "restricted"))
	offline := f.online("offline", f.as("alice", "vehicle", "restricted"))
	other := f.online("other", f.as("bob"))
	offline.Stop(io.EOF)
	f.hook.OnDisconnect(offline, io.EOF, false)

	// The DENY on MAP/secret/# is gone with its role. The remaining role alone would
	// allow that topic, even before the clients are disconnected.
	old, cur := f.swap(without(rows, 12))
	for _, cl := range []*mqtt.Client{online, offline} {
		f.check(cl, "MAP/secret/1", false, false)
		f.check(cl, "MAP/a", false, false)
		f.check(cl, "BSM/alice/1", true, false)
	}
	f.hook.ConfigChanged(old, cur)
	if !online.Closed() || !errors.Is(online.StopCause(), packets.ErrNotAuthorized) {
		t.Errorf("closed = %v, cause = %v", online.Closed(), online.StopCause())
	}
	if other.Closed() {
		t.Error("a client without that role was disconnected")
	}
	f.check(other, "MAP/a", false, true)

	// The offline session collects messages again when the role is back.
	f.load(rows)
	f.check(offline, "MAP/a", false, true)
	f.check(offline, "MAP/secret/1", false, false)
}

func TestDenylistDisconnectsLiveSessions(t *testing.T) {
	f := newFixture(t, Options{}, baseRows())
	first, second := f.online("first", f.as("alice")), f.online("second", f.as("alice"))
	offline, other := f.online("offline", f.as("alice")), f.online("other", f.as("bob"))
	offline.Stop(io.EOF)
	f.hook.OnDisconnect(offline, io.EOF, false)
	f.check(offline, "BSM/alice/will", true, true) // a delayed Will

	denied := deny(baseRows(), "alice", time.Now().Add(time.Hour))
	old, cur := f.swap(denied)
	f.check(first, "MAP/a", false, false) // at once, before it is disconnected
	f.hook.ConfigChanged(old, cur)
	for _, cl := range []*mqtt.Client{first, second} {
		if !errors.Is(cl.StopCause(), packets.ErrNotAuthorized) {
			t.Errorf("%s: closed = %v, cause = %v", cl.ID, cl.Closed(), cl.StopCause())
		}
		f.check(cl, "BSM/alice/will", true, false)
	}
	f.check(offline, "BSM/alice/will", true, false)
	f.check(offline, "MAP/a", false, false)
	if other.Closed() {
		t.Error("another subject was disconnected")
	}
	if f.login(f.client("new"), f.as("alice")) || f.results.result() != "jwt subject_denied" {
		t.Errorf("login while denied: %s", f.results.result())
	}

	// The entry ends without a reload.
	pk := f.as("alice")
	f.hook.now = func() time.Time { return time.Now().Add(61 * time.Minute) }
	claims := kctest.Claims("alice", "vehicle")
	claims["exp"] = time.Now().Add(2 * time.Hour).Unix()
	pk = connect("alice", f.kc.Sign(claims))
	if !f.login(f.client("new"), pk) {
		t.Errorf("login after the entry expired: %s", f.results.result())
	}
}

func TestExpiredEntryDoesNotDisconnect(t *testing.T) {
	f := newFixture(t, Options{}, baseRows())
	cl := f.online("car", f.as("alice"))
	f.load(deny(baseRows(), "alice", time.Now().Add(-time.Second)))
	if cl.Closed() {
		t.Error("disconnected by an expired entry")
	}
	f.check(cl, "MAP/a", false, true)
}

func TestReloadDuringLogin(t *testing.T) {
	for name, rows := range map[string]snapshot.Rows{
		"denial":       deny(baseRows(), "alice", time.Now().Add(time.Hour)),
		"deleted role": without(baseRows(), 10),
	} {
		f := newFixture(t, Options{}, baseRows())
		old := f.snap.Load()
		f.load(rows) // after the login read the old configuration
		cl := f.client("c")
		s := &Session{Subject: "sub-alice", Username: "alice", Method: MethodJWT, roles: []string{"vehicle"}, ExpiresAt: time.Now().Add(time.Hour)}
		if f.hook.acceptSession(cl, f.as("alice"), old, s) || f.results.result() != "jwt configuration_changed" {
			t.Errorf("%s: result %q", name, f.results.result())
		}
		if _, ok := f.hook.Session(cl); ok {
			t.Errorf("%s: the refused login left a session", name)
		}
		if s.expiry.Stop() {
			t.Errorf("%s: the refused login left a timer", name)
		}
	}
}

func TestReloadDuringLoginChecksTheWill(t *testing.T) {
	noPublish := baseRows()
	noPublish.Rules = noPublish.Rules[1:]
	for name, c := range map[string]struct {
		rows snapshot.Rows
		want string
	}{
		"publish rule removed":    {noPublish, "jwt configuration_changed"},
		"reload without a change": {baseRows(), "jwt success"},
	} {
		f := newFixture(t, Options{}, baseRows())
		// The configuration changes after the login read it.
		cl, calls := f.client("c"), 0
		old := f.snap.Load()
		f.load(c.rows)
		f.hook.snapshot = func() *snapshot.Snapshot {
			if calls++; calls == 1 {
				return old
			}
			if _, stored := f.hook.Session(cl); !stored {
				t.Errorf("%s: a reload now would miss the session", name)
			}
			return f.snap.Load()
		}
		pk := f.as("alice")
		pk.Connect.WillFlag, pk.Connect.WillTopic = true, "BSM/alice/will"
		ok := f.login(cl, pk)
		if got := f.results.result(); got != c.want || ok != strings.HasSuffix(c.want, " success") {
			t.Errorf("%s: %v, %q, want %q", name, ok, got, c.want)
		}
		if _, stored := f.hook.Session(cl); stored != ok {
			t.Errorf("%s: session stored = %v", name, stored)
		}
	}
}

func TestUnsupportedAuthMethodClearsThePassword(t *testing.T) {
	f := newFixture(t, Options{}, baseRows())
	pk := f.as("alice")
	pk.Properties.AuthenticationMethod = "SCRAM-SHA-256"
	if f.login(f.client("c"), pk) || f.results.result() != "jwt unsupported_auth_method" {
		t.Errorf("result = %q", f.results.result())
	}
	if len(bytes.Trim(pk.Connect.Password, "\x00")) != 0 {
		t.Error("the token is still in the packet")
	}
}

// TestConcurrentDenial checks the same with real concurrency: whichever comes first,
// no client of the denied subject stays connected.
func TestConcurrentDenial(t *testing.T) {
	f := newFixture(t, Options{}, baseRows())
	for range 200 {
		f.load(baseRows())
		cl, pk := f.client("c"), f.as("alice")
		var accepted bool
		var wg sync.WaitGroup
		wg.Go(func() { accepted = f.login(cl, pk) })
		wg.Go(func() { f.load(deny(baseRows(), "alice", time.Now().Add(time.Hour))) })
		wg.Wait()
		if accepted && !cl.Closed() {
			t.Fatal("a denied client is still connected")
		}
		f.hook.OnDisconnect(cl, nil, true)
	}
}

func TestTokenExpiry(t *testing.T) {
	f := newFixture(t, Options{}, baseRows())
	online, offline := f.online("online", f.as("alice")), f.online("offline", f.as("alice"))
	offline.Stop(io.EOF)
	f.hook.OnDisconnect(offline, io.EOF, false)

	// The clock jumps, so the timers haven't fired.
	f.hook.now = func() time.Time { return time.Now().Add(2 * time.Hour) }
	f.check(online, "MAP/a", false, false)
	f.eventually("the client is disconnected", online.Closed)
	if !errors.Is(online.StopCause(), packets.ErrMaxConnectTime) {
		t.Errorf("cause = %v", online.StopCause())
	}
	f.check(online, "BSM/alice/will", true, false)
	f.check(offline, "BSM/alice/will", true, false)
	f.check(offline, "MAP/a", false, true)
}

func TestExpiryTimerIsStopped(t *testing.T) {
	f := newFixture(t, Options{}, baseRows())
	for name, end := range map[string]func(*mqtt.Client){
		"disconnect":         func(cl *mqtt.Client) { f.hook.OnDisconnect(cl, nil, true) },
		"persistent session": func(cl *mqtt.Client) { f.hook.OnDisconnect(cl, nil, false) },
		"expired session":    func(cl *mqtt.Client) { f.hook.OnClientExpired(cl) },
		"revoked": func(*mqtt.Client) {
			f.load(deny(baseRows(), "alice", time.Now().Add(time.Hour)))
			f.load(baseRows())
		},
	} {
		cl := f.online("car-"+name, f.as("alice"))
		s, _ := f.hook.Session(cl)
		end(cl)
		if s.expiry.Stop() {
			t.Errorf("%s: the timer still runs", name)
		}
	}
}

func TestWillRequiresPublishPermission(t *testing.T) {
	f := newFixture(t, Options{AllowAnonymous: true, AnonymousRole: "anonymous"}, baseRows())
	for _, tc := range []struct {
		pk    packets.Packet
		topic string
		want  bool
	}{
		{f.as("alice"), "BSM/alice/1", true},
		{f.as("alice"), "BSM/bob/1", false},
		{f.as("alice"), "BSM/alice/#", false},
		{packets.Packet{}, "public/1", false},
	} {
		cl := f.client("car")
		tc.pk.Connect.WillFlag, tc.pk.Connect.WillTopic = true, tc.topic
		if got := f.login(cl, tc.pk); got != tc.want {
			t.Errorf("Will %s: accepted = %v", tc.topic, got)
		}
		if _, ok := f.hook.Session(cl); ok != tc.want {
			t.Errorf("Will %s: session stored = %v", tc.topic, ok)
		}
	}
}

// TestWideArea checks that every place that authorizes a topic uses the area rules for
// a wide-area topic. The plain check would accept the topic for the cell publisher.
func TestWideArea(t *testing.T) {
	const wideTopic = "R/d/n/h/1/d/p/TIM"
	rows := baseRows()
	rows.Roles = append(rows.Roles, snapshot.RoleRow{ID: 20, Name: "reads-cells"},
		snapshot.RoleRow{ID: 21, Name: "publishes-area"}, snapshot.RoleRow{ID: 22, Name: "denied-cell"})
	rows.Rules = append(rows.Rules,
		snapshot.RuleRow{RoleID: 20, TopicFilter: "R/d/n/h/1/d/p/x/+/#", Action: "SUBSCRIBE", Permission: "ALLOW"},
		snapshot.RuleRow{RoleID: 21, TopicFilter: "R/d/n/h/1/d/p/#", Action: "PUBLISH", Permission: "ALLOW"})
	denied := rows
	denied.Rules = append(slices.Clone(rows.Rules),
		snapshot.RuleRow{RoleID: 22, TopicFilter: "R/d/n/h/1/d/p/x/y/#", Action: "PUBLISH", Permission: "DENY"})
	f := newFixture(t, Options{WideArea: func(topicName string) (topic.Area, bool) {
		return topic.Area{Base: "R/d/n/h/1/d/p", Rest: "/TIM", Depth: 2}, topicName == wideTopic
	}}, rows)

	reader := f.online("reader", f.as("alice", "reads-cells"))
	f.check(reader, wideTopic, false, true)
	f.check(reader, wideTopic, true, false)
	f.check(reader, "R/d/n/h/1/d/p/y/z/TIM", false, false) // an ordinary topic

	will := f.as("bob", "publishes-area", "denied-cell")
	will.Connect.WillFlag, will.Connect.WillTopic = true, wideTopic
	publisher := f.online("publisher", will)
	f.check(publisher, wideTopic, true, true)

	// A DENY for one cell refuses the whole area: for the connected client, for a Will
	// at login, and for a login that read the configuration before the change.
	old := f.snap.Load()
	f.load(denied)
	f.check(publisher, wideTopic, true, false)
	will = f.as("bob", "publishes-area", "denied-cell")
	will.Connect.WillFlag, will.Connect.WillTopic = true, wideTopic
	if f.login(f.client("new"), will) || f.results.result() != "jwt will_not_authorized" {
		t.Errorf("Will at login: %s", f.results.result())
	}
	s := &Session{Subject: "sub-bob", Username: "bob", Method: MethodJWT, roles: []string{"publishes-area", "denied-cell"}}
	if f.hook.acceptSession(f.client("late"), will, old, s) || f.results.result() != "jwt configuration_changed" {
		t.Errorf("Will after a reload during login: %s", f.results.result())
	}
}

func TestDelayedWillIsCheckedAgain(t *testing.T) {
	fresh := true
	f := newFixture(t, Options{CheckWill: func(_ *mqtt.Client, w mqtt.Will) bool { return fresh && string(w.Payload) == "sample" }}, baseRows())
	denied := &deniedCounter{}
	f.hook.metrics = denied
	cl := f.client("car")
	if !f.login(cl, f.as("alice")) {
		t.Fatal("login failed")
	}
	w := mqtt.Will{TopicName: "BSM/alice/x", Payload: []byte("sample"), WillDelayInterval: 5}
	if _, err := f.hook.OnWill(cl, w); err != nil {
		t.Fatal(err)
	}
	if !f.hook.OnACLCheck(cl, w.TopicName, true) {
		t.Fatal("fresh Will denied")
	}
	f.hook.OnDisconnect(cl, nil, false)
	fresh = false
	if f.hook.OnACLCheck(cl, w.TopicName, true) {
		t.Fatal("stale delayed Will allowed")
	}
	if denied.n != 0 {
		t.Errorf("stale Will counted as %d ACL denials", denied.n)
	}
}

type deniedCounter struct {
	noMetrics
	n int
}

func (c *deniedCounter) ACLDenied(string) { c.n++ }

func TestSessionOwnerIsTheSubject(t *testing.T) {
	f := newFixture(t, Options{AllowAnonymous: true}, baseRows())
	withSubject := func(username, subject string) packets.Packet {
		claims := kctest.Claims(username, "vehicle")
		claims["sub"] = subject
		return connect(username, f.kc.Sign(claims))
	}
	try := func(id, name string, pk packets.Packet, clean, want bool) {
		t.Helper()
		pk.Connect.Clean = clean
		if got := f.login(f.client(id), pk); got != want {
			t.Errorf("%s, clean = %v: accepted = %v (%s)", name, clean, got, f.results.result())
		}
	}
	f.online("car", withSubject("alice", "1"))
	f.online("anon", packets.Packet{})
	for _, clean := range []bool{false, true} {
		try("car", "same subject", withSubject("alice", "1"), clean, true)
		try("car", "same subject with a new username", withSubject("alice2", "1"), clean, true)
		try("car", "same username for another subject", withSubject("alice", "2"), clean, false)
		try("car", "anonymous client", packets.Packet{}, clean, false)
		try("anon", "subject on an anonymous session", withSubject("alice", "1"), clean, false)
		try("anon", "anonymous client on an anonymous session", packets.Packet{}, clean, clean)
	}
}
