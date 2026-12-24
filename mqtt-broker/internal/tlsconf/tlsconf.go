// Package tlsconf builds the TLS listener configuration and reloads the
// server certificate when its files change, so certificates can be rotated
// without restarting the broker.
package tlsconf

import (
	"context"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"log/slog"
	"os"
	"sync/atomic"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/settings"
)

// Reloader serves the current server certificate.
type Reloader struct {
	certFile, keyFile string
	log               *slog.Logger
	cert              atomic.Pointer[tls.Certificate]
	certHash, keyHash [sha256.Size]byte
}

// NewReloader loads the certificate and key, failing if they are unusable.
func NewReloader(certFile, keyFile string, log *slog.Logger) (*Reloader, error) {
	r := &Reloader{certFile: certFile, keyFile: keyFile, log: log}
	if err := r.load(); err != nil {
		return nil, err
	}
	return r, nil
}

func (r *Reloader) load() error {
	certPEM, err := os.ReadFile(r.certFile)
	if err != nil {
		return err
	}
	keyPEM, err := os.ReadFile(r.keyFile)
	if err != nil {
		return err
	}
	certHash, keyHash := sha256.Sum256(certPEM), sha256.Sum256(keyPEM)
	if r.cert.Load() != nil && r.certHash == certHash && r.keyHash == keyHash {
		return nil
	}
	cert, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		return fmt.Errorf("load TLS certificate: %w", err)
	}
	if cert.Leaf == nil && len(cert.Certificate) > 0 {
		cert.Leaf, _ = x509.ParseCertificate(cert.Certificate[0])
	}
	r.cert.Store(&cert)
	r.certHash, r.keyHash = certHash, keyHash
	if cert.Leaf != nil {
		r.log.Info("TLS certificate loaded", "subject", cert.Leaf.Subject.String(), "not_after", cert.Leaf.NotAfter)
	}
	return nil
}

// GetCertificate implements tls.Config.GetCertificate.
func (r *Reloader) GetCertificate(*tls.ClientHelloInfo) (*tls.Certificate, error) {
	return r.cert.Load(), nil
}

// Run checks the files every interval and reloads them when they change. A
// broken new pair is logged and the old certificate kept.
func (r *Reloader) Run(ctx context.Context, interval time.Duration) {
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:

			if err := r.load(); err != nil {
				r.log.Error("TLS certificate changed but can't be loaded; keeping the old one", "error", err)
			}
		}
	}
}

// ServerConfig returns the TLS configuration for the MQTT listener. Clients
// authenticate with a token, so no client certificate is requested.
func ServerConfig(s *settings.Settings, r *Reloader) *tls.Config {
	return &tls.Config{
		MinVersion:     s.TLSMinVersion,
		GetCertificate: r.GetCertificate,
	}
}
