package tlsconf

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"io"
	"log/slog"
	"math/big"
	"os"
	"path/filepath"
	"testing"
	"time"
)

var discard = slog.New(slog.NewTextHandler(io.Discard, nil))

// pair returns a self-signed certificate and its key as PEM.
func pair(t *testing.T, name string) (certPEM, keyPEM []byte) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: name},
		NotAfter:     time.Now().Add(time.Hour),
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, key.Public(), key)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}),
		pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER})
}

func write(t *testing.T, path string, data []byte) {
	t.Helper()
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatal(err)
	}
}

func TestReloaderKeepsLastValidPair(t *testing.T) {
	dir := t.TempDir()
	certFile, keyFile := filepath.Join(dir, "cert.pem"), filepath.Join(dir, "key.pem")
	if _, err := NewReloader(certFile, keyFile, discard); err == nil {
		t.Fatal("missing files accepted at start")
	}

	oldCert, oldKey := pair(t, "old")
	write(t, certFile, oldCert)
	write(t, keyFile, oldKey)
	r, err := NewReloader(certFile, keyFile, discard)
	if err != nil {
		t.Fatal(err)
	}
	serving := func(want string) {
		t.Helper()
		c, err := r.GetCertificate(nil)
		if err != nil {
			t.Fatal(err)
		}
		if got := c.Leaf.Subject.CommonName; got != want {
			t.Errorf("serving certificate %q, want %q", got, want)
		}
	}
	serving("old")

	// The new certificate is in place, but its key is not yet.
	newCert, newKey := pair(t, "new")
	write(t, certFile, newCert)
	if err := r.load(); err == nil {
		t.Error("certificate that doesn't match the key accepted")
	}
	serving("old")

	write(t, keyFile, newKey)
	if err := r.load(); err != nil {
		t.Error(err)
	}
	serving("new")
}
