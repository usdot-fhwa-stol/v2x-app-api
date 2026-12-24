// Package kctest is a mock Keycloak for tests: it serves a JWKS and signs tokens.
package kctest

import (
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

// Issuer is the issuer of the tokens. As in a deployment, it isn't the JWKS address.
const Issuer = "https://keycloak.example/realms/v2x-app"

// Server is a mock Keycloak.
type Server struct {
	t        testing.TB
	URL      string // of the JWKS
	Requests atomic.Int64

	mu       sync.Mutex
	kids     []string // the last one signs
	keys     map[string]*rsa.PrivateKey
	response http.HandlerFunc // replaces the JWKS if set
}

// New starts a server with the signing key "key-1".
func New(t testing.TB) *Server {
	s := &Server{t: t, keys: map[string]*rsa.PrivateKey{}}
	s.AddKey("key-1")
	srv := httptest.NewServer(http.HandlerFunc(s.serve))
	t.Cleanup(srv.Close)
	s.URL = srv.URL
	return s
}

// AddKey adds a key, which signs tokens from now on.
func (s *Server) AddKey(kid string) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		s.t.Fatal(err)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.keys[kid] = key
	s.kids = append(s.kids, kid)
}

// RemoveOldKeys leaves only the key that signs.
func (s *Server) RemoveOldKeys() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.kids = s.kids[len(s.kids)-1:]
}

// Respond makes the JWKS address answer with fn, or with the keys again if fn is nil.
func (s *Server) Respond(fn http.HandlerFunc) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.response = fn
}

func (s *Server) serve(w http.ResponseWriter, r *http.Request) {
	s.Requests.Add(1)
	s.mu.Lock()
	respond := s.response
	s.mu.Unlock()
	if respond != nil {
		respond(w, r)
		return
	}
	_, _ = w.Write(s.JWKS())
}

// JWKS returns the key set in Keycloak's form, which includes an encryption key.
func (s *Server) JWKS() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	var keys []map[string]string
	add := func(kid, use, alg string, key *rsa.PrivateKey) {
		keys = append(keys, map[string]string{
			"kid": kid, "kty": "RSA", "use": use, "alg": alg,
			"n": base64.RawURLEncoding.EncodeToString(key.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.E)).Bytes()),
		})
	}
	for _, kid := range s.kids {
		add(kid, "sig", "RS256", s.keys[kid])
	}
	add("encryption", "enc", "RSA-OAEP", s.keys[s.kids[0]])
	data, err := json.Marshal(map[string]any{"keys": keys})
	if err != nil {
		s.t.Fatal(err)
	}
	return data
}

// Claims returns the claims of a valid token. The subject is "sub-" and the username.
func Claims(username string, roles ...string) jwt.MapClaims {
	now := time.Now()
	return jwt.MapClaims{
		"typ": "Bearer", "iss": Issuer, "sub": "sub-" + username, "aud": "v2x-mb", "azp": "v2x-mb",
		"iat": now.Unix(), "exp": now.Add(time.Hour).Unix(),
		"preferred_username": username,
		"resource_access":    map[string]any{"v2x-mb": map[string]any{"roles": roles}},
	}
}

// Token returns a valid token for the user.
func (s *Server) Token(username string, roles ...string) string {
	return s.Sign(Claims(username, roles...))
}

// Sign signs the claims with the newest key.
func (s *Server) Sign(claims jwt.MapClaims) string {
	s.mu.Lock()
	kid := s.kids[len(s.kids)-1]
	key := s.keys[kid]
	s.mu.Unlock()
	return SignWith(s.t, jwt.SigningMethodRS256, kid, key, claims)
}

// PublicKey returns the public part of the newest key.
func (s *Server) PublicKey() crypto.PublicKey {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.keys[s.kids[len(s.kids)-1]].Public()
}

// SignWith signs the claims with any method and key. An empty kid is left out.
func SignWith(t testing.TB, method jwt.SigningMethod, kid string, key any, claims jwt.MapClaims) string {
	token := jwt.NewWithClaims(method, claims)
	if kid != "" {
		token.Header["kid"] = kid
	}
	signed, err := token.SignedString(key)
	if err != nil {
		t.Fatal(err)
	}
	return signed
}
