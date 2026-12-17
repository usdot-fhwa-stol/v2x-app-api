// Package auth authenticates MQTT clients and enforces ACL rules, using the
// configuration snapshot loaded from the database.
package auth

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"log/slog"
	"runtime"
	"sync"
	"sync/atomic"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"
	"golang.org/x/crypto/bcrypt"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/acl"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
)

// Authentication methods, as reported in metrics and the admin API.
const (
	MethodPassword    = "password"
	MethodCertificate = "certificate"
	MethodAnonymous   = "anonymous"
	MethodRestored    = "restored" // a persistent session restored from storage after a restart
)

// Options configures authentication.
type Options struct {
	AllowAnonymous bool
	AnonymousRole  string
	// CertCNAuth lets a client certificate that chains to a trusted CA log in
	// as the user named by its subject common name.
	CertCNAuth bool
	// CertRequiredListeners are listener IDs on which clients must log in with
	// a certificate.
	CertRequiredListeners map[string]bool
	// CheckWill validates a Will at each dispatch attempt.
	CheckWill func(*mqtt.Client, mqtt.Will) bool
	// WideArea turns a wide-area topic name into the filter of the cells it
	// covers (see regional.Layout.Widen). Deliveries on such topics are
	// checked with acl.RuleSet.CanReceiveWide. Nil means no topic is wide-area.
	WideArea func(topic string) (cells string, ok bool)
}

// Metrics receives authentication and authorization events.
type Metrics interface {
	AuthResult(method, result string)
	ACLDenied(action string)
}

type noMetrics struct{}

func (noMetrics) AuthResult(string, string) { /* Metrics are optional. */ }
func (noMetrics) ACLDenied(string)          { /* Metrics are optional. */ }

// Hook is the Mochi hook that authenticates clients and checks every
// publish, subscribe and delivery against the client's ACL rules.
type Hook struct {
	mqtt.HookBase

	snapshot func() *snapshot.Snapshot
	opts     Options
	log      *slog.Logger
	metrics  Metrics
	now      func() time.Time

	server   *mqtt.Server
	sessions sync.Map // *mqtt.Client -> *Session

	// Successful password checks are cached, keyed by username, as an HMAC of
	// the password under a per-process random key, so reconnect storms don't
	// pay for bcrypt again. An entry is valid only while the stored hash is
	// unchanged.
	pwCache   sync.Map // username -> pwEntry
	cacheKey  []byte
	bcryptSem chan struct{}
	dummyHash []byte
}

type pwEntry struct {
	hash string
	mac  []byte
}

// Session is what the broker knows about an authenticated client.
type Session struct {
	Username        string // empty for anonymous clients
	ClientID        string
	Method          string
	ConnectedAt     time.Time
	credentialTag   string // the user's CredentialTag at login; empty if unknown
	certRootCA      [32]byte
	hasCertRootCA   bool
	certNotAfter    time.Time
	pendingWill     atomic.Pointer[mqtt.Will]
	timerMu         sync.Mutex
	certExpiryTimer *time.Timer
	rules           atomic.Pointer[compiledRules]
}

func (s *Session) stopExpiryTimer() {
	s.timerMu.Lock()
	defer s.timerMu.Unlock()
	if s.certExpiryTimer != nil {
		s.certExpiryTimer.Stop()
	}
}

type compiledRules struct {
	version uint64
	set     *acl.RuleSet
}

// NewHook returns the hook. snapshot returns the current configuration.
//
// server is used to disconnect clients whose credentials are revoked.
func NewHook(server *mqtt.Server, snapshotFn func() *snapshot.Snapshot, opts Options, metrics Metrics, log *slog.Logger) *Hook {
	if metrics == nil {
		metrics = noMetrics{}
	}
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		panic(err)
	}
	dummy, err := bcrypt.GenerateFromPassword(key[:16], bcrypt.DefaultCost)
	if err != nil {
		panic(err)
	}
	if opts.WideArea == nil {
		opts.WideArea = func(string) (string, bool) { return "", false }
	}
	return &Hook{
		server:    server,
		snapshot:  snapshotFn,
		opts:      opts,
		log:       log,
		metrics:   metrics,
		now:       time.Now,
		cacheKey:  key,
		bcryptSem: make(chan struct{}, runtime.GOMAXPROCS(0)),
		dummyHash: dummy,
	}
}

// ID implements mqtt.Hook.
func (h *Hook) ID() string { return "v2x-auth" }

// Provides implements mqtt.Hook.
func (h *Hook) Provides(b byte) bool {
	switch b {
	case mqtt.OnWill, mqtt.OnConnectAuthenticate, mqtt.OnACLCheck, mqtt.OnDisconnect, mqtt.OnClientExpired:
		return true
	}
	return false
}

// OnConnectAuthenticate authenticates a connecting client: first by client
// certificate (pinned fingerprint, or a CA-signed certificate's common name),
// then by username and password, then anonymously if allowed.
func (h *Hook) OnConnectAuthenticate(cl *mqtt.Client, pk packets.Packet) bool {
	snap := h.snapshot()
	if snap == nil {
		h.metrics.AuthResult("none", "unavailable")
		return false
	}
	username := string(pk.Connect.Username)
	certRequired := h.opts.CertRequiredListeners[cl.Net.Listener]

	if chain := peerCertificates(cl); len(chain) > 0 {
		return h.authenticateCertificate(cl, pk, snap, chain)
	}
	if certRequired {
		h.reject(cl, MethodCertificate, "no_certificate")
		return false
	}

	if username != "" {
		user := snap.Users[username]
		if user == nil || user.PasswordHash == "" {
			h.burnTime(pk.Connect.Password)
			h.reject(cl, MethodPassword, "unknown_user")
			return false
		}
		if !h.checkPassword(user, pk.Connect.Password) {
			h.reject(cl, MethodPassword, "bad_password")
			return false
		}
		if !user.Enabled {
			h.reject(cl, MethodPassword, "disabled")
			return false
		}
		return h.accept(cl, pk, snap, user.Username, MethodPassword, user.CredentialTag)
	}

	if h.opts.AllowAnonymous && len(pk.Connect.Password) == 0 {
		return h.accept(cl, pk, snap, "", MethodAnonymous, "")
	}
	h.reject(cl, MethodAnonymous, "anonymous_not_allowed")
	return false
}

func (h *Hook) accept(cl *mqtt.Client, pk packets.Packet, snap *snapshot.Snapshot, username, method, tag string) bool {
	return h.acceptSession(cl, pk, snap, &Session{
		Username:      username,
		ClientID:      cl.ID,
		Method:        method,
		ConnectedAt:   h.now(),
		credentialTag: tag,
	})
}

func (h *Hook) acceptCert(cl *mqtt.Client, pk packets.Packet, snap *snapshot.Snapshot, user *snapshot.User, rootCA [32]byte, hasRootCA bool, notAfter time.Time) bool {
	s := &Session{
		Username:      user.Username,
		ClientID:      cl.ID,
		Method:        MethodCertificate,
		ConnectedAt:   h.now(),
		credentialTag: user.CredentialTag,
		certRootCA:    rootCA,
		hasCertRootCA: hasRootCA,
		certNotAfter:  notAfter,
	}
	s.timerMu.Lock()
	defer s.timerMu.Unlock()
	if !h.acceptSession(cl, pk, snap, s) {
		return false
	}
	if !notAfter.IsZero() {
		delay := notAfter.Sub(h.now())
		if delay <= 0 {
			h.sessions.Delete(cl)
			Disconnect(h.server, cl, packets.ErrNotAuthorized)
			return false
		}
		s.certExpiryTimer = time.AfterFunc(delay, func() {
			if v, ok := h.sessions.Load(cl); !ok || v.(*Session) != s {
				return
			}
			if cl.Closed() {
				h.sessions.Delete(cl)
				return
			}
			h.log.Info("disconnecting client: certificate expired", "client", cl.ID, "username", s.Username)
			h.sessions.Delete(cl)
			Disconnect(h.server, cl, packets.ErrNotAuthorized)
		})
	}
	return true
}

func (h *Hook) acceptSession(cl *mqtt.Client, pk packets.Packet, snap *snapshot.Snapshot, s *Session) bool {
	// Mochi serializes authentication and session attachment for this ID.
	if old, ok := h.server.Clients.Get(cl.ID); ok && (string(old.Properties.Username) != s.Username || (s.Username == "" && !pk.Connect.Clean)) {
		h.reject(cl, s.Method, "session_owner_mismatch")
		return false
	}
	if pk.Connect.WillFlag && !h.rules(s, snap).CanPublish(pk.Connect.WillTopic) {
		h.reject(cl, s.Method, "will_not_authorized")
		return false
	}
	// Register before checking the snapshot again. A later reload will
	// see this session, even if password verification took several seconds.
	h.sessions.Store(cl, s)
	if current := h.snapshot(); current != snap && !h.stillAuthorized(current, s, pk) {
		h.sessions.CompareAndDelete(cl, s)
		h.reject(cl, s.Method, "configuration_changed")
		return false
	}
	h.metrics.AuthResult(s.Method, "success")
	h.log.Debug("client authenticated", "client", cl.ID, "username", s.Username, "method", s.Method, "remote", cl.Net.Remote)
	return true
}

func (h *Hook) reject(cl *mqtt.Client, method, reason string) {
	h.metrics.AuthResult(method, reason)
	h.log.Info("client authentication failed", "client", cl.ID, "method", method, "reason", reason,
		"remote", cl.Net.Remote, "listener", cl.Net.Listener)
}

// peerCertificates returns the client's certificate chain on a TLS listener.
// The handshake has completed by the time the CONNECT packet is read.
func peerCertificates(cl *mqtt.Client) []*x509.Certificate {
	if c, ok := cl.Net.Conn.(*tls.Conn); ok {
		return c.ConnectionState().PeerCertificates
	}
	return nil
}

// userForCertificate maps a client certificate to a user: a pinned
// fingerprint first, then (if enabled) the common name of a certificate that
// chains to a trusted CA. The certificate must be within its validity period.
// When authenticated via a trusted CA, it also returns the root CA fingerprint.
func (h *Hook) userForCertificate(snap *snapshot.Snapshot, chain []*x509.Certificate) (*snapshot.User, [32]byte, bool) {
	var zero [32]byte
	leaf := chain[0]
	now := h.now()
	if now.Before(leaf.NotBefore) || now.After(leaf.NotAfter) {
		return nil, zero, false
	}
	if user := snap.CertUsers[sha256.Sum256(leaf.Raw)]; user != nil {
		return user, zero, false
	}
	if !h.opts.CertCNAuth || snap.ClientCAs == nil || leaf.Subject.CommonName == "" {
		return nil, zero, false
	}
	intermediates := x509.NewCertPool()
	for _, c := range chain[1:] {
		intermediates.AddCert(c)
	}
	chains, err := leaf.Verify(x509.VerifyOptions{
		Roots:         snap.ClientCAs,
		Intermediates: intermediates,
		CurrentTime:   now,
		KeyUsages:     []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth},
	})
	if err != nil || len(chains) == 0 || len(chains[0]) == 0 {
		return nil, zero, false
	}
	root := chains[0][len(chains[0])-1]
	return snap.Users[leaf.Subject.CommonName], sha256.Sum256(root.Raw), true
}

func (h *Hook) mac(password []byte) []byte {
	m := hmac.New(sha256.New, h.cacheKey)
	m.Write(password)
	return m.Sum(nil)
}

func (h *Hook) checkPassword(user *snapshot.User, password []byte) bool {
	mac := h.mac(password)
	if v, ok := h.pwCache.Load(user.Username); ok {
		e := v.(pwEntry)
		if e.hash == user.PasswordHash && hmac.Equal(e.mac, mac) {
			return true
		}
	}
	h.bcryptSem <- struct{}{}
	err := bcrypt.CompareHashAndPassword([]byte(user.PasswordHash), password)
	<-h.bcryptSem
	if err != nil {
		return false
	}
	h.pwCache.Store(user.Username, pwEntry{hash: user.PasswordHash, mac: mac})
	return true
}

// burnTime spends as long as a real password check, so failures don't reveal
// whether a username exists.
func (h *Hook) burnTime(password []byte) {
	h.bcryptSem <- struct{}{}
	_ = bcrypt.CompareHashAndPassword(h.dummyHash, password)
	<-h.bcryptSem
}

// OnACLCheck checks a publish (write) or a subscription or delivery (read).
func (h *Hook) OnACLCheck(cl *mqtt.Client, topicName string, write bool) bool {
	snap := h.snapshot()
	s := h.session(cl, snap)
	if s == nil || snap == nil {
		return false
	}
	if !s.certNotAfter.IsZero() && h.now().After(s.certNotAfter) {
		s.stopExpiryTimer()
		h.sessions.Delete(cl)
		Disconnect(h.server, cl, packets.ErrNotAuthorized)
		return false
	}
	rs := h.rules(s, snap)
	if write {
		if rs.CanPublish(topicName) && h.willAllowed(cl, s, topicName) {
			return true
		}
		h.metrics.ACLDenied("publish")
		return false
	}
	allowed := false
	if cells, ok := h.opts.WideArea(topicName); ok {
		allowed = rs.CanReceiveWide(cells)
	} else {
		allowed = rs.CanRead(topicName)
	}
	if allowed {
		return true
	}
	h.metrics.ACLDenied("read")
	return false
}

// session returns the client's session. A client restored from persistent
// storage after a restart has none until it reconnects; its stored username
// stands in, so messages for its offline session are still authorised.
func (h *Hook) session(cl *mqtt.Client, snap *snapshot.Snapshot) *Session {
	if v, ok := h.sessions.Load(cl); ok {
		return v.(*Session)
	}
	if snap == nil || cl.Net.Inline {
		return nil
	}
	username := string(cl.Properties.Username)
	if username == "" && !h.opts.AllowAnonymous {
		return nil
	}
	if username != "" {
		if u := snap.Users[username]; u == nil || !u.Enabled {
			return nil
		}
	}
	s := &Session{Username: username, ClientID: cl.ID, Method: MethodRestored, ConnectedAt: h.now()}
	v, _ := h.sessions.LoadOrStore(cl, s)
	return v.(*Session)
}

// rules returns the session's compiled rules for the snapshot, compiling them
// once per configuration version. ACL changes therefore apply to connected
// clients at once, including their existing subscriptions.
func (h *Hook) rules(s *Session, snap *snapshot.Snapshot) *acl.RuleSet {
	if c := s.rules.Load(); c != nil && c.version == snap.Version {
		return c.set
	}
	var rules []acl.Rule
	if s.Username == "" {
		if h.opts.AllowAnonymous {
			rules = snap.RoleRules[h.opts.AnonymousRole]
		}
	} else if u := snap.Users[s.Username]; u != nil && u.Enabled {
		rules = u.Rules
	}
	set := acl.Compile(rules, s.Username, s.ClientID)
	s.rules.Store(&compiledRules{version: snap.Version, set: set})
	return set
}

// OnDisconnect forgets the client unless its session persists.
func (h *Hook) OnDisconnect(cl *mqtt.Client, _ error, expire bool) {
	if v, ok := h.sessions.Load(cl); ok {
		v.(*Session).stopExpiryTimer()
	}
	if expire || cl.IsTakenOver() {
		h.sessions.Delete(cl)
	}
}

// OnClientExpired forgets an expired persistent session.
func (h *Hook) OnClientExpired(cl *mqtt.Client) {
	if v, ok := h.sessions.LoadAndDelete(cl); ok {
		v.(*Session).stopExpiryTimer()
	}
}

// Session returns the session of a client, if it has one.
func (h *Hook) Session(cl *mqtt.Client) (*Session, bool) {
	v, ok := h.sessions.Load(cl)
	if !ok {
		return nil, false
	}
	return v.(*Session), true
}

// ConfigChanged applies a new snapshot: it disconnects clients whose user was
// removed or disabled or whose credentials changed, drops stale password cache
// entries, and forgets sessions of clients that were taken over.
func (h *Hook) ConfigChanged(_, cur *snapshot.Snapshot) {
	h.pwCache.Range(func(k, v any) bool {
		if u := cur.Users[k.(string)]; u == nil || u.PasswordHash != v.(pwEntry).hash {
			h.pwCache.Delete(k)
		}
		return true
	})

	h.sessions.Range(func(k, v any) bool {
		cl, s := k.(*mqtt.Client), v.(*Session)
		if current, ok := h.server.Clients.Get(cl.ID); cl.IsTakenOver() || (cl.Closed() && (!ok || current != cl)) {
			h.sessions.Delete(cl)
			return true
		}
		if s.Username == "" || cl.Closed() {
			return true
		}
		if !h.revoked(cur, s) {
			return true
		}
		h.log.Info("disconnecting client: user removed, disabled or credentials changed",
			"client", cl.ID, "username", s.Username)
		s.stopExpiryTimer()
		h.sessions.Delete(cl)
		Disconnect(h.server, cl, packets.ErrNotAuthorized)
		return true
	})
}

// Disconnect closes a client's connection with a reason: MQTT 5 clients are
// sent a DISCONNECT with the reason code first, since MQTT 3 has no reason
// codes there.
func Disconnect(server *mqtt.Server, cl *mqtt.Client, reason packets.Code) {
	if cl.Properties.ProtocolVersion >= 5 {
		_ = server.DisconnectClient(cl, reason)
	} else {
		cl.Stop(reason)
	}
}

func (h *Hook) authenticateCertificate(cl *mqtt.Client, pk packets.Packet, snap *snapshot.Snapshot, chain []*x509.Certificate) bool {
	username := string(pk.Connect.Username)
	user, rootCA, hasRootCA := h.userForCertificate(snap, chain)
	switch {
	case user == nil:
		// Fail closed when a client presents a certificate that cannot be authenticated;
		// password login on optional TLS is only allowed when no certificate is presented.
		h.reject(cl, MethodCertificate, "unknown_certificate")
		return false
	case username != "" && username != user.Username:
		h.reject(cl, MethodCertificate, "username_mismatch")
		return false
	case !user.Enabled:
		h.reject(cl, MethodCertificate, "disabled")
		return false
	default:
		cl.Properties.Username = []byte(user.Username)
		return h.acceptCert(cl, pk, snap, user, rootCA, hasRootCA, chain[0].NotAfter)
	}
}
func (h *Hook) stillAuthorized(cur *snapshot.Snapshot, s *Session, pk packets.Packet) bool {
	if cur == nil || (s.Username != "" && h.revoked(cur, s)) {
		return false
	}
	return !pk.Connect.WillFlag || h.rules(s, cur).CanPublish(pk.Connect.WillTopic)
}
func (h *Hook) revoked(cur *snapshot.Snapshot, s *Session) bool {
	u := cur.Users[s.Username]
	revoked := u == nil || !u.Enabled || (s.credentialTag != "" && s.credentialTag != u.CredentialTag)
	if !revoked && s.hasCertRootCA {
		_, caStillTrusted := cur.TrustedCAFingerprints[s.certRootCA]
		revoked = !caStillTrusted
	}
	if !revoked && !s.certNotAfter.IsZero() && h.now().After(s.certNotAfter) {
		revoked = true
	}
	return revoked
}

// OnWill precedes the write ACL check. Mochi repeats that check at delayed
// dispatch without calling OnPublish or OnWill again. Keep the Will with
// this connection so a later connection using the same ID cannot inherit it.
func (h *Hook) OnWill(cl *mqtt.Client, w mqtt.Will) (mqtt.Will, error) {
	if h.opts.CheckWill != nil {
		if s := h.session(cl, h.snapshot()); s != nil {
			s.pendingWill.Store(&w)
		}
	}
	return w, nil
}

func (h *Hook) willAllowed(cl *mqtt.Client, s *Session, topic string) bool {
	w := s.pendingWill.Load()
	return w == nil || w.TopicName != topic || h.opts.CheckWill(cl, *w)
}
