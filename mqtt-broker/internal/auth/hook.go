// Package auth authenticates MQTT clients with Keycloak tokens and enforces ACL
// rules, using the configuration snapshot loaded from the database.
package auth

import (
	"errors"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"

	mqtt "github.com/usdot-fhwa-stol/server/v2"
	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/acl"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// Authentication methods, as reported in metrics and the admin API.
const (
	MethodJWT       = "jwt"
	MethodAnonymous = "anonymous"
)

const reasonDenied = "subject_denied"

// Limits for disconnecting revoked clients, see disconnectAll.
const (
	maxDisconnects  = 256
	disconnectGrace = time.Second
)

// TokenValidator checks a Keycloak token. Its error is a *kcauth.TokenError.
type TokenValidator interface {
	Validate(token string) (kcauth.Identity, error)
}

// Options configures authentication.
type Options struct {
	AllowAnonymous bool
	AnonymousRole  string
	// CheckWill validates a Will at each dispatch attempt.
	CheckWill func(*mqtt.Client, mqtt.Will) bool
	// WideArea returns the region of a wide-area topic name (see
	// regional.Layout.WideArea). Such topics are checked with
	// acl.RuleSet.CanPublishWide and CanReceiveWide. Nil means no topic is wide-area.
	WideArea func(topicName string) (area topic.Area, ok bool)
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
	tokens   TokenValidator
	opts     Options
	log      *slog.Logger
	metrics  Metrics
	now      func() time.Time

	server   *mqtt.Server
	sessions sync.Map // *mqtt.Client -> *Session
}

// Session is what the broker knows about an authenticated client.
type Session struct {
	Subject     string // the token's sub, which owns the session; empty for anonymous clients
	Username    string // empty for anonymous clients
	ClientID    string
	Method      string
	ConnectedAt time.Time
	ExpiresAt   time.Time // when the token expires; zero for anonymous clients
	roles       []string
	expiry      *time.Timer // disconnects the client at ExpiresAt; nil for anonymous clients
	rules       atomic.Pointer[compiledRules]
	pendingWill atomic.Pointer[mqtt.Will]

	// blocked refuses everything the connection still tries, from the moment its
	// token is revoked or expires. Once the connection has ended, a persistent
	// session is offline and follows its roles' current rules.
	blocked atomic.Bool
	ended   atomic.Bool
}

func (s *Session) stopExpiry() {
	if s.expiry != nil {
		s.expiry.Stop()
	}
}

func (s *Session) expired(now time.Time) bool {
	return !s.ExpiresAt.IsZero() && !now.Before(s.ExpiresAt)
}

type compiledRules struct {
	version uint64
	set     *acl.RuleSet
}

// NewHook returns the hook. snapshot returns the current configuration.
//
// server is used to disconnect clients whose token is revoked or expires.
func NewHook(server *mqtt.Server, snapshotFn func() *snapshot.Snapshot, tokens TokenValidator, opts Options, metrics Metrics, log *slog.Logger) *Hook {
	if metrics == nil {
		metrics = noMetrics{}
	}
	if opts.WideArea == nil {
		opts.WideArea = func(string) (topic.Area, bool) { return topic.Area{}, false }
	}
	return &Hook{
		server:   server,
		snapshot: snapshotFn,
		tokens:   tokens,
		opts:     opts,
		log:      log,
		metrics:  metrics,
		now:      time.Now,
	}
}

// ID implements mqtt.Hook.
func (h *Hook) ID() string { return "v2x-auth" }

// Provides implements mqtt.Hook.
func (h *Hook) Provides(b byte) bool {
	switch b {
	case mqtt.OnWill, mqtt.OnConnect, mqtt.OnConnectAuthenticate, mqtt.OnAuthPacket, mqtt.OnACLCheck, mqtt.OnDisconnect, mqtt.OnClientExpired:
		return true
	}
	return false
}

// OnConnect refuses MQTT 5 enhanced authentication, which the client would expect
// the broker to continue with AUTH packets [MQTT-4.12.0-1].
func (h *Hook) OnConnect(cl *mqtt.Client, pk packets.Packet) error {
	if pk.Properties.AuthenticationMethod == "" {
		return nil
	}
	clear(pk.Connect.Password)
	h.reject(cl, MethodJWT, "unsupported_auth_method")
	return packets.ErrBadAuthenticationMethod
}

// OnAuthPacket refuses AUTH packets from every client: MQTT 3 has none, and an
// MQTT 5 client may only send one after enhanced authentication. The error closes
// the connection.
func (h *Hook) OnAuthPacket(_ *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	return pk, packets.ErrProtocolViolation
}

// OnConnectAuthenticate authenticates a connecting client with the token in its
// password. A client that sends neither a username nor a password is anonymous, if
// that is allowed. Mochi holds a session lock shared with other clients here, so
// nothing may wait.
func (h *Hook) OnConnectAuthenticate(cl *mqtt.Client, pk packets.Packet) bool {
	token := string(pk.Connect.Password)
	clear(pk.Connect.Password) // Mochi keeps the packet as long as the connection
	snap := h.snapshot()
	if snap == nil {
		h.reject(cl, "none", "unavailable")
		return false
	}

	if !pk.Connect.UsernameFlag && !pk.Connect.PasswordFlag {
		if !h.opts.AllowAnonymous {
			h.reject(cl, MethodAnonymous, "anonymous_not_allowed")
			return false
		}
		return h.acceptSession(cl, pk, snap, &Session{
			ClientID:    cl.ID,
			Method:      MethodAnonymous,
			ConnectedAt: h.now(),
			roles:       []string{h.opts.AnonymousRole},
		})
	}

	id, err := h.tokens.Validate(token)
	if err != nil {
		reason := kcauth.ReasonInvalid
		var te *kcauth.TokenError
		if errors.As(err, &te) {
			reason = te.Reason
		}
		h.reject(cl, MethodJWT, reason, "detail", err)
		return false
	}
	s := &Session{
		Subject:     id.Subject,
		Username:    id.Username,
		ClientID:    cl.ID,
		Method:      MethodJWT,
		ConnectedAt: h.now(),
		ExpiresAt:   id.ExpiresAt,
		roles:       id.Roles,
	}
	if pk.Connect.UsernameFlag && string(pk.Connect.Username) != id.Username {
		h.reject(cl, MethodJWT, "username_mismatch", "subject", id.Subject)
		return false
	}
	if reason := h.revoked(snap, s); reason != "" {
		h.reject(cl, MethodJWT, reason, "subject", id.Subject, "roles", id.Roles)
		return false
	}
	cl.Properties.Username = []byte(id.Username) // MQTT 5 clients may leave it out
	return h.acceptSession(cl, pk, snap, s)
}

func (h *Hook) acceptSession(cl *mqtt.Client, pk packets.Packet, snap *snapshot.Snapshot, s *Session) bool {
	// Mochi serializes authentication and session attachment for this ID.
	if old, ok := h.server.Clients.Get(cl.ID); ok && !h.mayTakeOver(old, s, pk.Connect.Clean) {
		h.reject(cl, s.Method, "session_owner_mismatch", "subject", s.Subject)
		return false
	}
	// Mochi doesn't check that the Will topic has no wildcards, and an ALLOW rule
	// on "x/#" matches the topic "x/#".
	if pk.Connect.WillFlag && (!topic.ValidTopic(pk.Connect.WillTopic) || !h.canPublish(h.rules(s, snap), pk.Connect.WillTopic)) {
		h.reject(cl, s.Method, "will_not_authorized", "subject", s.Subject)
		return false
	}
	if !s.ExpiresAt.IsZero() {
		s.expiry = time.AfterFunc(s.ExpiresAt.Sub(h.now()), func() { h.expire(cl, s) })
	}
	// Register before checking the snapshot again, so a reload either sees this
	// session or is seen here.
	h.sessions.Store(cl, s)
	if current := h.snapshot(); current != snap && !h.stillAuthorized(current, s, pk) {
		s.stopExpiry()
		h.sessions.CompareAndDelete(cl, s)
		h.reject(cl, s.Method, "configuration_changed", "subject", s.Subject)
		return false
	}
	h.metrics.AuthResult(s.Method, "success")
	h.log.Debug("client authenticated", "client", cl.ID, "username", s.Username, "subject", s.Subject,
		"method", s.Method, "remote", cl.Net.Remote)
	return true
}

// mayTakeOver reports whether a login may use the client ID of an existing session:
// only if the same subject owns it. Anonymous clients can't prove that, so they must
// start clean, and may only replace another anonymous session.
func (h *Hook) mayTakeOver(old *mqtt.Client, s *Session, clean bool) bool {
	owner, ok := h.Session(old)
	return ok && owner.Subject == s.Subject && (s.Subject != "" || clean)
}

// reject logs and counts a refused login. Only pass values that can't hold a token:
// the username, for example, is whatever the client sent.
func (h *Hook) reject(cl *mqtt.Client, method, reason string, details ...any) {
	h.metrics.AuthResult(method, reason)
	h.log.With(details...).Info("client authentication failed", "client", cl.ID, "method", method, "reason", reason,
		"remote", cl.Net.Remote, "listener", cl.Net.Listener)
}

// OnACLCheck checks a publish (write) or a subscription or delivery (read).
func (h *Hook) OnACLCheck(cl *mqtt.Client, topicName string, write bool) bool {
	snap := h.snapshot()
	s, ok := h.Session(cl)
	if !ok || snap == nil {
		return false
	}
	now := h.now()
	expired := s.expired(now)
	if !s.ended.Load() {
		if expired && !s.blocked.Load() { // the clock was changed, so the timer is late
			go h.expire(cl, s)
		}
		if expired || s.blocked.Load() {
			return false
		}
	}
	// An offline session may still collect messages after its token expired, because
	// they are only delivered to a new valid login. Its delayed Will is refused.
	if snap.Denied(s.Subject, now) || (write && expired) {
		return false
	}
	rs := h.rules(s, snap)
	if write {
		if h.canPublish(rs, topicName) {
			return h.willAllowed(cl, s, topicName) // CheckWill counts its own rejections
		}
		h.metrics.ACLDenied("publish")
		return false
	}
	allowed := false
	if area, ok := h.opts.WideArea(topicName); ok {
		allowed = rs.CanReceiveWide(area)
	} else {
		allowed = rs.CanRead(topicName)
	}
	if allowed {
		return true
	}
	h.metrics.ACLDenied("read")
	return false
}

// canPublish checks a publish or Will topic, including the area of a wide-area topic.
func (h *Hook) canPublish(rs *acl.RuleSet, topicName string) bool {
	if area, ok := h.opts.WideArea(topicName); ok {
		return rs.CanPublishWide(area)
	}
	return rs.CanPublish(topicName)
}

// rules returns the session's compiled rules for the snapshot, compiling them
// once per configuration version. ACL changes therefore apply to connected
// clients at once, including their existing subscriptions. If any of the session's
// roles no longer exists, nothing is allowed: its DENY rules are lost, so the rules
// of the other roles could allow too much.
func (h *Hook) rules(s *Session, snap *snapshot.Snapshot) *acl.RuleSet {
	if c := s.rules.Load(); c != nil && c.version == snap.Version {
		return c.set
	}
	rules, _ := snap.Rules(s.roles)
	set := acl.Compile(rules, s.Username, s.ClientID)
	s.rules.Store(&compiledRules{version: snap.Version, set: set})
	return set
}

// OnDisconnect forgets the client unless its session persists.
func (h *Hook) OnDisconnect(cl *mqtt.Client, _ error, expire bool) {
	if s, ok := h.Session(cl); ok {
		s.stopExpiry()
		s.ended.Store(true)
	}
	if expire || cl.IsTakenOver() {
		h.sessions.Delete(cl)
	}
}

// OnClientExpired forgets an expired persistent session.
func (h *Hook) OnClientExpired(cl *mqtt.Client) {
	if v, ok := h.sessions.LoadAndDelete(cl); ok {
		v.(*Session).stopExpiry()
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

// ConfigChanged applies a new snapshot: it disconnects clients whose subject is
// denied or whose token names a role that no longer exists, and forgets sessions of
// clients that were taken over. The connections of the revoked clients are closed
// when it returns.
func (h *Hook) ConfigChanged(_, cur *snapshot.Snapshot) {
	var revoked []*mqtt.Client
	h.sessions.Range(func(k, v any) bool {
		cl, s := k.(*mqtt.Client), v.(*Session)
		if s.ended.Load() {
			if current, _ := h.server.Clients.Get(cl.ID); cl.IsTakenOver() || current != cl {
				h.sessions.Delete(cl)
			}
			return true
		}
		reason := h.revoked(cur, s)
		if reason == "" {
			return true
		}
		h.log.Info("disconnecting client: access revoked", "client", cl.ID, "username", s.Username,
			"subject", s.Subject, "reason", reason)
		s.stopExpiry()
		s.blocked.Store(true)
		revoked = append(revoked, cl)
		return true
	})
	h.disconnectAll(revoked, packets.ErrNotAuthorized)
}

// revoked returns why the configuration refuses the session's token, or "".
// Anonymous sessions have no token.
func (h *Hook) revoked(cur *snapshot.Snapshot, s *Session) string {
	if s.Subject == "" {
		return ""
	}
	if cur.Denied(s.Subject, h.now()) {
		return reasonDenied
	}
	if _, ok := cur.Rules(s.roles); !ok {
		return kcauth.ReasonUnknownRole
	}
	return ""
}

func (h *Hook) stillAuthorized(cur *snapshot.Snapshot, s *Session, pk packets.Packet) bool {
	if h.revoked(cur, s) != "" {
		return false
	}
	return !pk.Connect.WillFlag || h.canPublish(h.rules(s, cur), pk.Connect.WillTopic)
}

// expire disconnects a client whose token has expired. Its Will isn't published.
func (h *Hook) expire(cl *mqtt.Client, s *Session) {
	if s.ended.Load() || !s.blocked.CompareAndSwap(false, true) {
		return
	}
	h.log.Info("disconnecting client: token expired", "client", cl.ID, "username", s.Username, "subject", s.Subject)
	Disconnect(h.server, cl, packets.ErrMaxConnectTime)
}

// disconnectAll disconnects clients in parallel and returns when all their
// connections are closed. A client that has stopped reading holds its slot for a
// second. Clients whose turn comes after the grace period are closed without a
// DISCONNECT packet, so any number of stalled clients takes about two seconds.
func (h *Hook) disconnectAll(clients []*mqtt.Client, reason packets.Code) {
	deadline := time.Now().Add(disconnectGrace)
	slots := make(chan struct{}, maxDisconnects)
	var wg sync.WaitGroup
	for _, cl := range clients {
		slots <- struct{}{}
		wg.Go(func() {
			defer func() { <-slots }()
			if time.Now().After(deadline) {
				cl.Stop(reason)
				return
			}
			Disconnect(h.server, cl, reason)
		})
	}
	wg.Wait()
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

// OnWill precedes the write ACL check. Mochi repeats that check at delayed
// dispatch without calling OnPublish or OnWill again. Keep the Will with
// this connection so a later connection using the same ID cannot inherit it.
func (h *Hook) OnWill(cl *mqtt.Client, w mqtt.Will) (mqtt.Will, error) {
	if h.opts.CheckWill != nil {
		if s, ok := h.Session(cl); ok {
			s.pendingWill.Store(&w)
		}
	}
	return w, nil
}

func (h *Hook) willAllowed(cl *mqtt.Client, s *Session, topic string) bool {
	w := s.pendingWill.Load()
	return w == nil || w.TopicName != topic || h.opts.CheckWill(cl, *w)
}
