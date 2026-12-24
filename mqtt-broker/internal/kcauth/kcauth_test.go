package kcauth

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/kcauth/kctest"
)

var discard = slog.New(slog.DiscardHandler)

func file(t *testing.T) string { return filepath.Join(t.TempDir(), "data", "jwks.json") }

func refresh(t *testing.T, k *Keys) {
	t.Helper()
	if err := k.Refresh(t.Context()); err != nil {
		t.Fatal(err)
	}
}

// reason returns why the token is refused, or "" if it is accepted.
func reason(t *testing.T, v *Validator, token string) string {
	t.Helper()
	id, err := v.Validate(token)
	if err == nil {
		return ""
	}
	var te *TokenError
	if !errors.As(err, &te) || te.Detail == "" || id.Subject != "" {
		t.Fatalf("error %v with identity %+v, want only a TokenError with a detail", err, id)
	}
	if len(token) > 20 && strings.Contains(err.Error(), token[:20]) {
		t.Errorf("the error quotes the token: %v", err)
	}
	return te.Reason
}

func TestValidate(t *testing.T) {
	srv := kctest.New(t)
	keys := NewKeys(srv.URL, file(t), discard)
	refresh(t, keys)
	v := NewValidator(kctest.Issuer, keys)

	id, err := v.Validate(srv.Token("alice", "vehicle", "viewer"))
	if err != nil {
		t.Fatal(err)
	}
	if id.Subject != "sub-alice" || id.Username != "alice" || strings.Join(id.Roles, ",") != "vehicle,viewer" ||
		time.Until(id.ExpiresAt) < 59*time.Minute {
		t.Errorf("identity = %+v", id)
	}

	now := time.Now()
	for _, c := range []struct {
		name   string
		change func(jwt.MapClaims)
		want   string
	}{
		{"unchanged", func(jwt.MapClaims) {}, ""},
		{"several audiences", func(c jwt.MapClaims) { c["aud"] = []string{"account", "v2x-mb"} }, ""},
		{"nbf in the past", func(c jwt.MapClaims) { c["nbf"] = now.Add(-time.Minute).Unix() }, ""},
		{"nbf in the future", func(c jwt.MapClaims) { c["nbf"] = now.Add(time.Minute).Unix() }, ReasonInvalid},
		{"other issuer", func(c jwt.MapClaims) { c["iss"] = "https://other.example/realms/v2x-app" }, ReasonInvalid},
		{"no issuer", func(c jwt.MapClaims) { delete(c, "iss") }, ReasonInvalid},
		{"expired", func(c jwt.MapClaims) { c["exp"] = now.Add(-time.Second).Unix() }, ReasonExpired},
		{"expired from another issuer", func(c jwt.MapClaims) { c["exp"], c["iss"] = 1, "x" }, ReasonInvalid},
		{"no expiry", func(c jwt.MapClaims) { delete(c, "exp") }, ReasonInvalid},
		{"expiry of the wrong type", func(c jwt.MapClaims) { c["exp"] = "tomorrow" }, ReasonInvalid},
		{"ID token", func(c jwt.MapClaims) { c["typ"] = "ID" }, ReasonInvalid},
		{"refresh token", func(c jwt.MapClaims) { c["typ"] = "Refresh" }, ReasonInvalid},
		{"no type", func(c jwt.MapClaims) { delete(c, "typ") }, ReasonInvalid},
		{"API audience", func(c jwt.MapClaims) { c["aud"] = "v2x-app-api" }, ReasonBadAudience},
		{"no audience", func(c jwt.MapClaims) { delete(c, "aud") }, ReasonBadAudience},
		{"API client", func(c jwt.MapClaims) { c["azp"] = "v2x-app-api" }, ReasonBadClient},
		{"no client", func(c jwt.MapClaims) { delete(c, "azp") }, ReasonBadClient},
		{"no subject", func(c jwt.MapClaims) { delete(c, "sub") }, ReasonInvalid},
		{"no roles claim", func(c jwt.MapClaims) { delete(c, "resource_access") }, ReasonUnknownRole},
		{"no roles", func(c jwt.MapClaims) {
			c["resource_access"] = map[string]any{"v2x-mb": map[string]any{"roles": []string{}}}
		}, ReasonUnknownRole},
		{"roles of another client", func(c jwt.MapClaims) {
			c["resource_access"] = map[string]any{"account": map[string]any{"roles": []string{"vehicle"}}}
		}, ReasonUnknownRole},
		{"realm roles", func(c jwt.MapClaims) {
			delete(c, "resource_access")
			c["realm_access"] = map[string]any{"roles": []string{"vehicle"}}
		}, ReasonUnknownRole},
	} {
		claims := kctest.Claims("alice", "vehicle")
		c.change(claims)
		if got := reason(t, v, srv.Sign(claims)); got != c.want {
			t.Errorf("%s: reason %q, want %q", c.name, got, c.want)
		}
	}
}

func TestUsernameMustBeSafeInATopicLevel(t *testing.T) {
	srv := kctest.New(t)
	keys := NewKeys(srv.URL, file(t), discard)
	refresh(t, keys)
	v := NewValidator(kctest.Issuer, keys)
	for name, want := range map[string]string{
		"jpo-mec_deposit.1@example.com": "",
		strings.Repeat("a", 128):        "",
		strings.Repeat("a", 129):        ReasonInvalid,
		"":                              ReasonInvalid,
		"alice+cars@example.com":        ReasonInvalid,
		"a/b":                           ReasonInvalid,
		"#":                             ReasonInvalid,
		"$SYS":                          ReasonInvalid,
		"alice\n":                       ReasonInvalid,
		"a b":                           ReasonInvalid,
		"josé":                          ReasonInvalid,
	} {
		if got := reason(t, v, srv.Token(name, "vehicle")); got != want {
			t.Errorf("username %q: reason %q, want %q", name, got, want)
		}
	}
}

func TestSignatures(t *testing.T) {
	srv := kctest.New(t)
	keys := NewKeys(srv.URL, file(t), discard)
	refresh(t, keys)
	v := NewValidator(kctest.Issuer, keys)

	other, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	ec, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(srv.PublicKey())
	if err != nil {
		t.Fatal(err)
	}
	public := pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der})
	claims := kctest.Claims("alice", "vehicle")
	valid := srv.Sign(claims)
	parts := strings.Split(valid, ".")
	admin := strings.Split(srv.Token("admin", "vehicle"), ".")

	for name, token := range map[string]string{
		"another key":              kctest.SignWith(t, jwt.SigningMethodRS256, "key-1", other, claims),
		"another key type":         kctest.SignWith(t, jwt.SigningMethodES256, "key-1", ec, claims),
		"another RSA algorithm":    kctest.SignWith(t, jwt.SigningMethodPS256, "key-1", other, claims),
		"public key as HMAC key":   kctest.SignWith(t, jwt.SigningMethodHS256, "key-1", public, claims),
		"no signature algorithm":   kctest.SignWith(t, jwt.SigningMethodNone, "key-1", jwt.UnsafeAllowNoneSignatureType, claims),
		"claims of another token":  parts[0] + "." + admin[1] + "." + parts[2],
		"no signature":             parts[0] + "." + parts[1] + ".",
		"unknown key ID":           kctest.SignWith(t, jwt.SigningMethodRS256, "key-9", other, claims),
		"no key ID":                kctest.SignWith(t, jwt.SigningMethodRS256, "", other, claims),
		"encryption key ID":        kctest.SignWith(t, jwt.SigningMethodRS256, "encryption", other, claims),
		"empty":                    "",
		"a password":               "correct horse",
		"line break in the token":  valid[:10] + "\n" + valid[10:],
		"text after the signature": valid + ".x",
	} {
		if got := reason(t, v, token); got != ReasonInvalid {
			t.Errorf("%s: reason %q, want %q", name, got, ReasonInvalid)
		}
	}
}

func TestEllipticCurveKeys(t *testing.T) {
	srv := kctest.New(t)
	ec, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	point, err := ec.PublicKey.Bytes()
	if err != nil {
		t.Fatal(err)
	}
	b64 := base64.RawURLEncoding.EncodeToString
	srv.Respond(func(w http.ResponseWriter, _ *http.Request) {
		// The unsupported key must not lose the other one.
		_, _ = io.WriteString(w, `{"keys":[{"kid":"future","kty":"PQC"},{"kid":"ec","kty":"EC","crv":"P-256","use":"sig","alg":"ES256","x":"`+
			b64(point[1:33])+`","y":"`+b64(point[33:])+`"}]}`)
	})
	keys := NewKeys(srv.URL, file(t), discard)
	refresh(t, keys)
	if got := reason(t, NewValidator(kctest.Issuer, keys),
		kctest.SignWith(t, jwt.SigningMethodES256, "ec", ec, kctest.Claims("alice", "vehicle"))); got != "" {
		t.Errorf("refused: %s", got)
	}
}

func TestKeyRotation(t *testing.T) {
	srv := kctest.New(t)
	keys := NewKeys(srv.URL, file(t), discard)
	refresh(t, keys)
	v := NewValidator(kctest.Issuer, keys)

	old := srv.Token("alice", "vehicle")
	srv.AddKey("key-2")
	rotated := srv.Token("alice", "vehicle")
	if got := reason(t, v, rotated); got != ReasonInvalid {
		t.Errorf("a token with a key the broker doesn't have: %q", got)
	}
	select {
	case <-keys.unknownKey:
	default:
		t.Error("an unknown key ID must ask for a refresh")
	}
	refresh(t, keys)
	for _, token := range []string{old, rotated} {
		if got := reason(t, v, token); got != "" {
			t.Errorf("refused while Keycloak serves both keys: %s", got)
		}
	}

	srv.RemoveOldKeys()
	refresh(t, keys)
	if got := reason(t, v, old); got != ReasonInvalid {
		t.Errorf("a token with a removed key: %q", got)
	}
	if got := reason(t, v, rotated); got != "" {
		t.Errorf("a token with the current key: %q", got)
	}
}

func TestFailedRefreshKeepsTheKeys(t *testing.T) {
	srv := kctest.New(t)
	path := file(t)
	keys := NewKeys(srv.URL, path, discard)
	refresh(t, keys)
	v := NewValidator(kctest.Issuer, keys)
	saved, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	_, fetchedAt := keys.Status()

	var results []error
	keys.OnRefresh(func(err error) { results = append(results, err) })
	answers := map[string]http.HandlerFunc{
		"error status": func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write(srv.JWKS())
		},
		"empty body": func(http.ResponseWriter, *http.Request) {},
		"login page": func(w http.ResponseWriter, _ *http.Request) { _, _ = io.WriteString(w, "<html>") },
		"no keys":    func(w http.ResponseWriter, _ *http.Request) { _, _ = io.WriteString(w, `{"keys":[]}`) },
		"only enc": func(w http.ResponseWriter, _ *http.Request) {
			_, _ = w.Write(bytes.ReplaceAll(srv.JWKS(), []byte(`"sig"`), []byte(`"enc"`)))
		},
		"symmetric": func(w http.ResponseWriter, _ *http.Request) {
			_, _ = io.WriteString(w, `{"keys":[{"kid":"a","kty":"oct","k":"c2VjcmV0"}]}`)
		},
		"huge": func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(make([]byte, maxJWKSBytes+1)) },
		"cut off": func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Content-Length", "5000")
			_, _ = w.Write([]byte(`{"keys"`))
		},
		"not found": http.NotFound,
	}
	for name, answer := range answers {
		srv.Respond(answer)
		if err := keys.Refresh(t.Context()); err == nil {
			t.Errorf("%s: no error", name)
		}
		if got := reason(t, v, srv.Token("alice", "vehicle")); got != "" {
			t.Errorf("%s: the old keys are gone: %s", name, got)
		}
	}
	for i, err := range results {
		if err == nil {
			t.Errorf("result %d reported as a success", i)
		}
	}
	if len(results) != len(answers) {
		t.Errorf("%d results reported, want %d", len(results), len(answers))
	}
	if _, at := keys.Status(); at != fetchedAt {
		t.Error("a failed refresh must not change the age of the keys")
	}
	if now, err := os.ReadFile(path); err != nil || !bytes.Equal(now, saved) {
		t.Errorf("a failed refresh changed the saved copy (%v)", err)
	}
}

func TestStartWithoutKeycloak(t *testing.T) {
	srv := kctest.New(t)
	path := file(t)
	first := NewKeys(srv.URL, path, discard)
	refresh(t, first)
	_, fetchedAt := first.Status()
	entries, err := os.ReadDir(filepath.Dir(path))
	if err != nil || len(entries) != 1 {
		t.Errorf("data directory has %v (%v), want only the saved copy", entries, err)
	}
	token := srv.Token("alice", "vehicle")
	srv.Respond(http.NotFound) // Keycloak is down from here on

	restarted := NewKeys(srv.URL, path, discard)
	if got := reason(t, NewValidator(kctest.Issuer, restarted), token); got != "" {
		t.Errorf("refused with the saved keys: %s", got)
	}
	if n, at := restarted.Status(); n != 1 || !at.Equal(fetchedAt) {
		t.Errorf("status = %d keys from %v, want 1 from %v", n, at, fetchedAt)
	}

	for name, prepare := range map[string]func() *Keys{
		"no copy":     func() *Keys { return NewKeys(srv.URL, file(t), discard) },
		"another URL": func() *Keys { return NewKeys(srv.URL+"/other-realm", path, discard) },
		"damaged copy": func() *Keys {
			if err := os.WriteFile(path, []byte(`{"url":`), 0o600); err != nil {
				t.Fatal(err)
			}
			return NewKeys(srv.URL, path, discard)
		},
	} {
		keys := prepare()
		if got := reason(t, NewValidator(kctest.Issuer, keys), token); got != ReasonInvalid {
			t.Errorf("%s: reason %q, want %q", name, got, ReasonInvalid)
		}
		if n, at := keys.Status(); n != 0 || !at.IsZero() {
			t.Errorf("%s: status = %d keys from %v", name, n, at)
		}
	}
}

func TestUnwritableDataDirectory(t *testing.T) {
	srv := kctest.New(t)
	blocked := filepath.Join(t.TempDir(), "file")
	if err := os.WriteFile(blocked, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	keys := NewKeys(srv.URL, filepath.Join(blocked, "jwks.json"), discard)
	refresh(t, keys) // the keys are still good in memory
	if got := reason(t, NewValidator(kctest.Issuer, keys), srv.Token("alice", "vehicle")); got != "" {
		t.Errorf("refused: %s", got)
	}
}

type transport func(*http.Request) (*http.Response, error)

func (f transport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// TestRefreshSchedule uses a fake clock, and answers requests without a network.
func TestRefreshSchedule(t *testing.T) {
	srv := kctest.New(t)
	unknown := kctest.New(t)
	unknown.AddKey("key-unknown")
	unknownToken := unknown.Token("mallory", "vehicle")
	path := file(t)
	synctest.Test(t, func(t *testing.T) {
		var up atomic.Bool
		var requests atomic.Int64
		keys := NewKeys(srv.URL, path, discard)
		keys.client.Transport = transport(func(*http.Request) (*http.Response, error) {
			requests.Add(1)
			if !up.Load() {
				return nil, errors.New("connection refused")
			}
			return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(bytes.NewReader(srv.JWKS()))}, nil
		})
		v := NewValidator(kctest.Issuer, keys)
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go keys.Run(ctx)
		after := func(d time.Duration, want int64, what string) {
			t.Helper()
			requests.Store(0)
			time.Sleep(d)
			synctest.Wait()
			if got := requests.Load(); got != want {
				t.Errorf("%s: %d requests in %v, want %d", what, got, d, want)
			}
		}

		after(time.Second, 1, "start without Keycloak")
		after(5*time.Minute, 10, "while Keycloak is down")
		if got := reason(t, v, unknownToken); got != ReasonInvalid {
			t.Errorf("without keys: %q", got)
		}
		up.Store(true)
		after(minRefreshGap, 1, "a login without keys")
		if n, _ := keys.Status(); n != 1 {
			t.Fatalf("%d keys after Keycloak came up", n)
		}
		after(time.Hour, 12, "regular refresh")

		// A flood of tokens with unknown key IDs doesn't wait and is limited.
		requests.Store(0)
		for range 60 {
			for range 100 {
				start := time.Now()
				if got := reason(t, v, unknownToken); got != ReasonInvalid {
					t.Fatalf("unknown key ID: %q", got)
				}
				if waited := time.Since(start); waited != 0 {
					t.Fatalf("validation waited %v", waited)
				}
			}
			time.Sleep(time.Second)
			synctest.Wait()
		}
		if got := requests.Load(); got < 5 || got > 7 {
			t.Errorf("%d requests during a minute of unknown key IDs, want about 6", got)
		}
	})
}

func BenchmarkValidate(b *testing.B) {
	srv := kctest.New(b)
	keys := NewKeys(srv.URL, filepath.Join(b.TempDir(), "jwks.json"), discard)
	if err := keys.Refresh(b.Context()); err != nil {
		b.Fatal(err)
	}
	v, token := NewValidator(kctest.Issuer, keys), srv.Token("alice", "vehicle")
	for b.Loop() {
		if _, err := v.Validate(token); err != nil {
			b.Fatal(err)
		}
	}
}
