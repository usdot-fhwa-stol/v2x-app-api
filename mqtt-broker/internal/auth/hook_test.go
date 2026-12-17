package auth

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/pem"
	"io"
	"log/slog"
	"math/big"
	"net"
	"sync/atomic"
	"testing"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"
	"golang.org/x/crypto/bcrypt"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
)

var discard = slog.New(slog.NewTextHandler(io.Discard, nil))

type fixture struct {
	t      *testing.T
	server *mqtt.Server
	hook   *Hook
	snap   atomic.Pointer[snapshot.Snapshot]
	rows   snapshot.Rows
	ver    uint64
}

func hash(t *testing.T, pw string) string {
	h, err := bcrypt.GenerateFromPassword([]byte(pw), bcrypt.MinCost)
	if err != nil {
		t.Fatal(err)
	}
	return string(h)
}

func newFixture(t *testing.T, opts Options, rows snapshot.Rows, cas ...*x509.Certificate) *fixture {
	f := &fixture{t: t, server: mqtt.New(&mqtt.Options{Logger: discard}), rows: rows}
	f.hook = NewHook(f.server, f.snap.Load, opts, nil, discard)
	f.load(rows, cas...)
	return f
}

func (f *fixture) load(rows snapshot.Rows, cas ...*x509.Certificate) {
	f.ver++
	old := f.snap.Load()
	cur := snapshot.Build(rows, cas, f.ver, discard)
	f.snap.Store(cur)
	if old != nil {
		f.hook.ConfigChanged(old, cur)
	}
}

// client returns a client on a plain connection whose far end is drained.
func (f *fixture) client(id, listener string, version byte) *mqtt.Client {
	a, b := net.Pipe()
	go io.Copy(io.Discard, b) //nolint:errcheck
	f.t.Cleanup(func() { a.Close(); b.Close() })
	cl := f.server.NewClient(a, listener, id, false)
	cl.Properties.ProtocolVersion = version
	return cl
}

func connect(username, password string) packets.Packet {
	return packets.Packet{Connect: packets.ConnectParams{Username: []byte(username), Password: []byte(password)}}
}

func baseRows(t *testing.T) snapshot.Rows {
	return snapshot.Rows{
		Users: []snapshot.UserRow{
			{ID: 1, Username: "alice", PasswordHash: hash(t, "correct horse"), Enabled: true},
			{ID: 2, Username: "bob", PasswordHash: hash(t, "battery staple"), Enabled: false},
			{ID: 3, Username: "car-7", Enabled: true}, // certificate only
		},
		Roles: []snapshot.RoleRow{{ID: 10, Name: "vehicle"}, {ID: 11, Name: "anonymous"}},
		Rules: []snapshot.RuleRow{
			{RoleID: 10, TopicFilter: "BSM/${username}/#", Action: "PUBLISH", Permission: "ALLOW"},
			{RoleID: 10, TopicFilter: "MAP/#", Action: "SUBSCRIBE", Permission: "ALLOW"},
			{RoleID: 10, TopicFilter: "MAP/private/#", Action: "ALL", Permission: "DENY"},
			{RoleID: 11, TopicFilter: "public/#", Action: "SUBSCRIBE", Permission: "ALLOW"},
		},
		UserRoles: []snapshot.UserRoleRow{{UserID: 1, RoleID: 10}, {UserID: 2, RoleID: 10}, {UserID: 3, RoleID: 10}},
	}
}

func TestPasswordAuthentication(t *testing.T) {
	f := newFixture(t, Options{}, baseRows(t))
	cases := []struct {
		user, pw string
		want     bool
	}{
		{"alice", "correct horse", true},
		{"alice", "wrong", false},
		{"nobody", "x", false},
		{"bob", "battery staple", false}, // disabled
		{"car-7", "", false},             // no password set
		{"", "", false},                  // anonymous not allowed
	}
	for _, c := range cases {
		cl := f.client("c", "tcp", 4)
		if got := f.hook.OnConnectAuthenticate(cl, connect(c.user, c.pw)); got != c.want {
			t.Errorf("auth(%q, %q) = %v, want %v", c.user, c.pw, got, c.want)
		}
	}

	// A cached success must not let a different password through.
	cl := f.client("c", "tcp", 4)
	if !f.hook.OnConnectAuthenticate(cl, connect("alice", "correct horse")) {
		t.Fatal("cached login failed")
	}
	if f.hook.OnConnectAuthenticate(f.client("c", "tcp", 4), connect("alice", "correct horsf")) {
		t.Fatal("wrong password accepted after a cached success")
	}
}

func TestACLFollowsRolesAndChanges(t *testing.T) {
	rows := baseRows(t)
	f := newFixture(t, Options{}, rows)
	cl := f.client("car-1", "tcp", 4)
	if !f.hook.OnConnectAuthenticate(cl, connect("alice", "correct horse")) {
		t.Fatal("login failed")
	}
	check := func(topicName string, write, want bool) {
		t.Helper()
		if got := f.hook.OnACLCheck(cl, topicName, write); got != want {
			t.Errorf("OnACLCheck(%q, write=%v) = %v, want %v", topicName, write, got, want)
		}
	}
	check("BSM/alice/1", true, true)
	check("BSM/bob/1", true, false)
	check("MAP/#", false, true)
	check("MAP/a/1", false, true)
	check("MAP/private/1", false, false)
	check("MAP/a/1", true, false)

	// Granting a new rule applies to the connected client without reconnecting.
	rows.Rules = append(rows.Rules, snapshot.RuleRow{RoleID: 10, TopicFilter: "TIM/#", Action: "ALL", Permission: "ALLOW"})
	f.load(rows)
	check("TIM/x", true, true)
	if cl.Closed() {
		t.Error("an ACL change must not disconnect the client")
	}
}

func TestAnonymous(t *testing.T) {
	f := newFixture(t, Options{AllowAnonymous: true, AnonymousRole: "anonymous"}, baseRows(t))
	cl := f.client("anon", "tcp", 4)
	if !f.hook.OnConnectAuthenticate(cl, connect("", "")) {
		t.Fatal("anonymous login refused")
	}
	if !f.hook.OnACLCheck(cl, "public/a", false) || f.hook.OnACLCheck(cl, "public/a", true) || f.hook.OnACLCheck(cl, "MAP/a", false) {
		t.Error("anonymous role rules not applied")
	}
	if f.hook.OnConnectAuthenticate(f.client("x", "tcp", 4), connect("", "secret")) {
		t.Error("a password without a username must not log in anonymously")
	}
}

func TestRevokedUsersAreDisconnected(t *testing.T) {
	rows := baseRows(t)
	f := newFixture(t, Options{}, rows)
	cl := f.client("car-1", "tcp", 4)
	if !f.hook.OnConnectAuthenticate(cl, connect("alice", "correct horse")) {
		t.Fatal("login failed")
	}
	f.server.Clients.Add(cl)

	// A role change keeps the client connected.
	rows.Rules = rows.Rules[:1]
	f.load(rows)
	if cl.Closed() {
		t.Fatal("rule change disconnected the client")
	}

	// A password change disconnects it, and its old password stops working.
	rows.Users[0].PasswordHash = hash(t, "new password")
	f.load(rows)
	if !cl.Closed() {
		t.Fatal("client still connected after its password changed")
	}
	if f.hook.OnConnectAuthenticate(f.client("c", "tcp", 4), connect("alice", "correct horse")) {
		t.Fatal("old password accepted")
	}
	if !f.hook.OnConnectAuthenticate(f.client("c", "tcp", 4), connect("alice", "new password")) {
		t.Fatal("new password refused")
	}
}

func TestRestoredSessionUsesStoredUsername(t *testing.T) {
	f := newFixture(t, Options{}, baseRows(t))
	cl := f.client("car-1", "tcp", 4)
	cl.Properties.Username = []byte("alice") // as loaded from storage, with no login in this process
	if !f.hook.OnACLCheck(cl, "MAP/a", false) {
		t.Error("restored session of an enabled user must receive its messages")
	}
	other := f.client("car-2", "tcp", 4)
	other.Properties.Username = []byte("bob") // disabled
	if f.hook.OnACLCheck(other, "MAP/a", false) {
		t.Error("restored session of a disabled user must be denied")
	}
}

// ------------------------------------------------------------- certificates

type pki struct {
	ca     *x509.Certificate
	caKey  *ecdsa.PrivateKey
	server tls.Certificate
}

func newPKI(t *testing.T) *pki {
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test CA"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageCertSign,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	ca, _ := x509.ParseCertificate(der)
	p := &pki{ca: ca, caKey: key}
	p.server = p.issue(t, "broker", x509.ExtKeyUsageServerAuth, false)
	return p
}

func (p *pki) issue(t *testing.T, cn string, usage x509.ExtKeyUsage, selfSigned bool) tls.Certificate {
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	serial, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{CommonName: cn},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		ExtKeyUsage:  []x509.ExtKeyUsage{usage},
		KeyUsage:     x509.KeyUsageDigitalSignature,
	}
	parent, signer := p.ca, any(p.caKey)
	if selfSigned {
		parent, signer = tmpl, key
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, parent, &key.PublicKey, signer)
	if err != nil {
		t.Fatal(err)
	}
	leaf, _ := x509.ParseCertificate(der)
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: leaf}
}

// tlsClient performs a real TLS handshake and returns the broker-side client.
func (f *fixture) tlsClient(p *pki, id, listener string, clientCert *tls.Certificate) *mqtt.Client {
	a, b := net.Pipe()
	srv := tls.Server(a, &tls.Config{Certificates: []tls.Certificate{p.server}, ClientAuth: tls.RequestClientCert})
	ccfg := &tls.Config{InsecureSkipVerify: true} //nolint:gosec // test
	if clientCert != nil {
		ccfg.Certificates = []tls.Certificate{*clientCert}
	}
	cli := tls.Client(b, ccfg)
	done := make(chan error, 1)
	go func() { done <- cli.Handshake() }()
	if err := srv.Handshake(); err != nil {
		f.t.Fatal(err)
	}
	if err := <-done; err != nil {
		f.t.Fatal(err)
	}
	go io.Copy(io.Discard, cli) //nolint:errcheck
	f.t.Cleanup(func() { srv.Close(); cli.Close() })
	cl := f.server.NewClient(srv, listener, id, false)
	cl.Properties.ProtocolVersion = 5
	return cl
}

func fingerprint(c tls.Certificate) string {
	sum := sha256.Sum256(c.Certificate[0])
	return hex.EncodeToString(sum[:])
}

func TestCertificateAuthentication(t *testing.T) {
	p := newPKI(t)
	pinned := p.issue(t, "anything", x509.ExtKeyUsageClientAuth, true) // self-signed, pinned to car-7
	byCN := p.issue(t, "alice", x509.ExtKeyUsageClientAuth, false)     // CA-signed, CN = alice
	unknownCN := p.issue(t, "mallory", x509.ExtKeyUsageClientAuth, false)

	rows := baseRows(t)
	rows.Certs = []snapshot.CertRow{{UserID: 3, Fingerprint: fingerprint(pinned)}}
	caPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: p.ca.Raw}))
	rows.CAs = []snapshot.CARow{{Name: "test", PEM: caPEM}}

	f := newFixture(t, Options{CertCNAuth: true, CertRequiredListeners: map[string]bool{"tls-required": true}}, rows)

	cl := f.tlsClient(p, "c1", "tls", &pinned)
	if !f.hook.OnConnectAuthenticate(cl, connect("", "")) {
		t.Fatal("pinned certificate refused")
	}
	if string(cl.Properties.Username) != "car-7" {
		t.Errorf("username = %q, want car-7", cl.Properties.Username)
	}
	if !f.hook.OnACLCheck(cl, "BSM/car-7/x", true) {
		t.Error("certificate user's rules not applied")
	}

	if f.hook.OnConnectAuthenticate(f.tlsClient(p, "c2", "tls", &pinned), connect("alice", "correct horse")) {
		t.Error("a certificate for car-7 must not log in as alice")
	}

	caClient := f.tlsClient(p, "c3", "tls", &byCN)
	if !f.hook.OnConnectAuthenticate(caClient, connect("", "")) {
		t.Error("CA-signed certificate with a known common name refused")
	}

	// Presenting an unrecognised certificate fails closed (no silent password fallback).
	if f.hook.OnConnectAuthenticate(f.tlsClient(p, "c4", "tls", &unknownCN), connect("alice", "correct horse")) {
		t.Error("unknown certificate silently fell back to password login")
	}
	// Password login still works on an optional-TLS listener when no client certificate is presented.
	if !f.hook.OnConnectAuthenticate(f.tlsClient(p, "c4b", "tls", nil), connect("alice", "correct horse")) {
		t.Error("password login refused on optional TLS listener without client certificate")
	}
	if f.hook.OnConnectAuthenticate(f.tlsClient(p, "c5", "tls-required", &unknownCN), connect("alice", "correct horse")) {
		t.Error("unknown certificate accepted on a certificate-only listener")
	}
	if f.hook.OnConnectAuthenticate(f.tlsClient(p, "c6", "tls-required", nil), connect("alice", "correct horse")) {
		t.Error("password login accepted on a certificate-only listener")
	}

	// Without CN login, a CA-signed certificate isn't enough.
	f2 := newFixture(t, Options{}, rows)
	if f2.hook.OnConnectAuthenticate(f2.tlsClient(p, "c7", "tls", &byCN), connect("", "")) {
		t.Error("common-name login used while disabled")
	}

	// Removing the pinned certificate disconnects its client.
	f.server.Clients.Add(cl)
	rows.Certs = nil
	f.load(rows)
	if !cl.Closed() {
		t.Error("client still connected after its certificate was removed")
	}

	// Removing the trusted CA disconnects active CA-authenticated clients.
	f.server.Clients.Add(caClient)
	rows.CAs = nil
	f.load(rows)
	if !caClient.Closed() {
		t.Error("CA-authenticated client still connected after trusted CA was removed")
	}

	// Expiring a certificate during an active session rejects ACL checks and disconnects the client.
	rows.Certs = []snapshot.CertRow{{UserID: 3, Fingerprint: fingerprint(pinned)}}
	f.load(rows)
	expClient := f.tlsClient(p, "c8", "tls", &pinned)
	if !f.hook.OnConnectAuthenticate(expClient, connect("", "")) {
		t.Fatal("pinned certificate refused before expiry test")
	}
	f.server.Clients.Add(expClient)
	f.hook.now = func() time.Time { return time.Now().Add(48 * time.Hour) }
	if f.hook.OnACLCheck(expClient, "BSM/car-7/x", true) {
		t.Error("ACL allowed after leaf certificate expired")
	}
	if !expClient.Closed() {
		t.Error("client still connected after leaf certificate expired")
	}
}

func TestWideAreaDeliveryUsesCellRules(t *testing.T) {
	rows := baseRows(t)
	rows.Rules = append(rows.Rules,
		snapshot.RuleRow{RoleID: 10, TopicFilter: "R/d/n/h/1/d/p/x/+/#", Action: "SUBSCRIBE", Permission: "ALLOW"})
	wide := func(topicName string) (string, bool) {
		if topicName == "R/d/n/h/1/d/p/-/-/TIM" {
			return "R/d/n/h/1/d/p/+/+/TIM", true
		}
		return "", false
	}
	f := newFixture(t, Options{WideArea: wide}, rows)
	cl := f.client("car-1", "tcp", 4)
	if !f.hook.OnConnectAuthenticate(cl, connect("alice", "correct horse")) {
		t.Fatal("login failed")
	}
	if !f.hook.OnACLCheck(cl, "R/d/n/h/1/d/p/-/-/TIM", false) {
		t.Error("a wide-area message covering the client's cells was refused")
	}
	if f.hook.OnACLCheck(cl, "R/d/n/h/1/d/p/-/-/TIM", true) {
		t.Error("publishing to the area needs a publish rule")
	}
	if f.hook.OnACLCheck(cl, "R/d/n/h/1/d/p/y/z/TIM", false) {
		t.Error("ordinary topics still use the normal read check")
	}
}

func TestWillRequiresPublishPermission(t *testing.T) {
	f := newFixture(t, Options{AllowAnonymous: true, AnonymousRole: "anonymous"}, baseRows(t))
	for _, tc := range []struct {
		user, password, topic string
		want                  bool
	}{
		{"alice", "correct horse", "BSM/alice/1", true},
		{"alice", "correct horse", "BSM/bob/1", false},
		{"", "", "public/1", false},
	} {
		cl := f.client("car", "tcp", 5)
		pk := connect(tc.user, tc.password)
		pk.Connect.WillFlag, pk.Connect.WillTopic = true, tc.topic
		if got := f.hook.OnConnectAuthenticate(cl, pk); got != tc.want {
			t.Errorf("Will %s: accepted = %v", tc.topic, got)
		}
		if _, ok := f.hook.Session(cl); ok != tc.want {
			t.Errorf("Will %s: session stored = %v", tc.topic, ok)
		}
	}
}

func TestSessionOwner(t *testing.T) {
	rows := baseRows(t)
	rows.Users[1].Enabled = true
	f := newFixture(t, Options{AllowAnonymous: true}, rows)
	old := f.client("car", "tcp", 5)
	old.Properties.Username = []byte("alice")
	f.server.Clients.Add(old)
	for _, clean := range []bool{false, true} {
		pk := connect("bob", "battery staple")
		pk.Connect.Clean = clean
		if f.hook.OnConnectAuthenticate(f.client("car", "tcp", 5), pk) {
			t.Fatalf("different owner accepted, clean = %v", clean)
		}
	}
	if !f.hook.OnConnectAuthenticate(f.client("car", "tcp", 5), connect("alice", "correct horse")) {
		t.Fatal("same owner cannot resume")
	}
	old.Properties.Username = nil
	if f.hook.OnConnectAuthenticate(f.client("car", "tcp", 5), connect("", "")) {
		t.Fatal("anonymous client resumed another session")
	}
}

func TestRotationDuringLogin(t *testing.T) {
	rows := baseRows(t)
	f := newFixture(t, Options{}, rows)
	cl := f.client("c", "tcp", 4)
	old := f.snap.Load()
	rows.Users[0].PasswordHash = hash(t, "new password")
	f.load(rows)
	if f.hook.accept(cl, connect("alice", "correct horse"), old, "alice", MethodPassword, old.Users["alice"].CredentialTag) {
		t.Fatal("accepted credentials from superseded snapshot")
	}
	if _, ok := f.hook.Session(cl); ok {
		t.Fatal("rejected login retained a session")
	}
}

func TestDelayedWillIsCheckedAgain(t *testing.T) {
	fresh := true
	f := newFixture(t, Options{CheckWill: func(_ *mqtt.Client, w mqtt.Will) bool { return fresh && string(w.Payload) == "sample" }}, baseRows(t))
	cl := f.client("car", "tcp", 5)
	if !f.hook.OnConnectAuthenticate(cl, connect("alice", "correct horse")) {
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
}
