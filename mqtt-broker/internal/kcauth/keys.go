package kcauth

import (
	"context"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/rsa"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"github.com/MicahParks/jwkset"
	"github.com/MicahParks/keyfunc/v3"
	"github.com/golang-jwt/jwt/v5"
)

const (
	refreshInterval = 5 * time.Minute
	retryInterval   = 30 * time.Second // after a failed refresh
	// minRefreshGap limits refreshes caused by tokens with an unknown key ID,
	// which anyone can send.
	minRefreshGap = 10 * time.Second
	fetchTimeout  = 10 * time.Second
	maxJWKSBytes  = 1 << 20
)

// Keys is the current set of Keycloak's signing keys. Lookups only read memory.
// Run replaces the whole set in the background, so a key that Keycloak removed is
// refused after the next successful refresh. A failed refresh keeps the old set.
type Keys struct {
	url    string
	file   string // where the last good set is saved
	log    *slog.Logger
	client *http.Client

	current    atomic.Pointer[keySet]
	unknownKey chan struct{}
	mu         sync.Mutex // serialises refreshes
	onRefresh  func(err error)
}

type keySet struct {
	storage   jwkset.Storage
	keyfunc   jwt.Keyfunc
	count     int
	fetchedAt time.Time
}

// savedKeys is the file format. The URL is kept so that keys of another realm
// aren't trusted after the setting changes.
type savedKeys struct {
	URL       string          `json:"url"`
	FetchedAt time.Time       `json:"fetchedAt"`
	JWKS      json.RawMessage `json:"jwks"`
}

// NewKeys returns the keys saved in file by an earlier run, or no keys if there is
// no usable copy. Run fetches the current ones from url.
func NewKeys(url, file string, log *slog.Logger) *Keys {
	k := &Keys{
		url:        url,
		file:       file,
		log:        log,
		client:     &http.Client{Timeout: fetchTimeout},
		unknownKey: make(chan struct{}, 1),
	}
	set, err := k.loadSaved()
	if err != nil {
		log.Warn("no saved Keycloak signing keys; token logins are refused until they are fetched", "file", file, "error", err)
		return k
	}
	k.current.Store(set)
	log.Info("using saved Keycloak signing keys until they are fetched again", "keys", set.count, "fetched_at", set.fetchedAt)
	return k
}

// OnRefresh sets a function called after every refresh attempt, with its error.
// Set it before Run.
func (k *Keys) OnRefresh(fn func(err error)) { k.onRefresh = fn }

// Status returns the number of signing keys and when Keycloak last served them.
// The time is zero without keys.
func (k *Keys) Status() (count int, fetchedAt time.Time) {
	if set := k.current.Load(); set != nil {
		return set.count, set.fetchedAt
	}
	return 0, time.Time{}
}

// Run refreshes the keys at once, then regularly and soon after a token with an
// unknown key ID, until ctx ends.
func (k *Keys) Run(ctx context.Context) {
	for {
		wait := refreshInterval
		if err := k.Refresh(ctx); err != nil {
			if ctx.Err() != nil {
				return
			}
			wait = retryInterval
			count, _ := k.Status()
			k.log.Warn("cannot refresh the Keycloak signing keys", "error", err, "keys_kept", count, "retry_in", wait)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(minRefreshGap):
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait - minRefreshGap):
		case <-k.unknownKey:
		}
	}
}

// Refresh fetches the keys now and saves them. On an error the old keys stay.
func (k *Keys) Refresh(ctx context.Context) error {
	k.mu.Lock()
	defer k.mu.Unlock()
	set, raw, err := k.fetch(ctx)
	if k.onRefresh != nil {
		k.onRefresh(err)
	}
	if err != nil {
		return err
	}
	if old := k.current.Swap(set); old == nil {
		k.log.Info("Keycloak signing keys loaded", "keys", set.count)
	}
	if err := k.save(savedKeys{URL: k.url, FetchedAt: set.fetchedAt, JWKS: raw}); err != nil {
		k.log.Error("cannot save the Keycloak signing keys; a restart during a Keycloak outage would refuse token logins", "error", err)
	}
	return nil
}

func (k *Keys) fetch(ctx context.Context) (*keySet, []byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, k.url, nil)
	if err != nil {
		return nil, nil, err
	}
	resp, err := k.client.Do(req)
	if err != nil {
		return nil, nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, nil, fmt.Errorf("GET %s: %s", req.URL.Redacted(), resp.Status)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxJWKSBytes+1))
	if err != nil {
		return nil, nil, err
	}
	if len(raw) > maxJWKSBytes {
		return nil, nil, errors.New("the JWKS is too large")
	}
	set, err := k.parse(raw, time.Now())
	return set, raw, err
}

// parse keeps the asymmetric signing keys that have an ID. One key the library
// doesn't support must not lose the others.
func (k *Keys) parse(raw []byte, fetchedAt time.Time) (*keySet, error) {
	var jwks struct {
		Keys []json.RawMessage `json:"keys"`
	}
	if err := json.Unmarshal(raw, &jwks); err != nil {
		return nil, fmt.Errorf("parse the JWKS: %w", err)
	}
	set := &keySet{storage: jwkset.NewMemoryStorage(), fetchedAt: fetchedAt}
	for _, rawKey := range jwks.Keys {
		key, err := jwkset.NewJWKFromRawJSON(rawKey, jwkset.JWKMarshalOptions{}, jwkset.JWKValidateOptions{})
		if err != nil {
			k.log.Debug("skipping an unsupported key in the JWKS", "error", err)
			continue
		}
		m := key.Marshal()
		if m.KID == "" || (m.USE != "" && m.USE != jwkset.UseSig) || !publicKey(key.Key()) {
			continue
		}
		if err := set.storage.KeyWrite(context.Background(), key); err != nil {
			return nil, err
		}
		set.count++
	}
	if set.count == 0 {
		return nil, errors.New("the JWKS has no usable signing key")
	}
	kf, err := keyfunc.New(keyfunc.Options{Storage: set.storage})
	if err != nil {
		return nil, err
	}
	set.keyfunc = kf.Keyfunc
	return set, nil
}

func publicKey(key any) bool {
	switch key.(type) {
	case *rsa.PublicKey, *ecdsa.PublicKey, ed25519.PublicKey:
		return true
	}
	return false
}

var errUnknownKey = errors.New("unknown signing key")

// key is the jwt.Keyfunc. It never waits: a token with an unknown key ID is refused
// and asks Run for a refresh.
func (k *Keys) key(token *jwt.Token) (any, error) {
	kid, _ := token.Header[jwkset.HeaderKID].(string)
	if kid == "" {
		return nil, errors.New("no key ID")
	}
	set := k.current.Load()
	if set != nil {
		if _, err := set.storage.KeyRead(context.Background(), kid); err == nil {
			return set.keyfunc(token)
		}
	}
	select {
	case k.unknownKey <- struct{}{}:
	default:
	}
	return nil, errUnknownKey
}

func (k *Keys) loadSaved() (*keySet, error) {
	data, err := os.ReadFile(k.file)
	if err != nil {
		return nil, err
	}
	var saved savedKeys
	if err := json.Unmarshal(data, &saved); err != nil {
		return nil, err
	}
	if saved.URL != k.url {
		return nil, fmt.Errorf("the saved keys are from %s", saved.URL)
	}
	return k.parse(saved.JWKS, saved.FetchedAt)
}

// save replaces the file atomically, so that a crash leaves the old or the new copy.
func (k *Keys) save(saved savedKeys) error {
	data, err := json.Marshal(saved)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(k.file), 0o750); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(k.file), filepath.Base(k.file)+".*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name()) // fails after the rename, when there is nothing to remove
	_, err = tmp.Write(data)
	if err == nil {
		err = tmp.Sync()
	}
	if err := errors.Join(err, tmp.Close()); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), k.file)
}
