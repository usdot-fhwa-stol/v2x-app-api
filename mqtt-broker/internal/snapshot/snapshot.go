// Package snapshot holds an immutable copy of the broker configuration loaded
// from PostgreSQL. A new snapshot replaces the old one atomically on reload, so
// the connection and message paths never lock.
package snapshot

import (
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"encoding/pem"
	"log/slog"
	"sort"
	"strings"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/acl"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/retention"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/topic"
)

// Database rows, as loaded by the store.
type (
	UserRow struct {
		ID           int64
		Username     string
		PasswordHash string // empty when the user has no password
		Enabled      bool
	}
	RoleRow struct {
		ID   int64
		Name string
	}
	RuleRow struct {
		RoleID      int64
		TopicFilter string
		Action      string
		Permission  string
	}
	UserRoleRow struct {
		UserID int64
		RoleID int64
	}
	CertRow struct {
		UserID      int64
		Fingerprint string // lower-case hex SHA-256 of the DER certificate
	}
	CARow struct {
		Name string
		PEM  string
	}
	PolicyRow struct {
		TopicFilter string
		TTLSeconds  int64
	}
)

// Rows is everything the broker reads from the database, from one consistent
// transaction.
type Rows struct {
	Users     []UserRow
	Roles     []RoleRow
	Rules     []RuleRow
	UserRoles []UserRoleRow
	Certs     []CertRow
	CAs       []CARow
	Policies  []PolicyRow
}

// User is a broker user with its merged role rules.
type User struct {
	ID           int64
	Username     string
	PasswordHash string
	Enabled      bool
	Roles        []string
	Rules        []acl.Rule
	// CredentialTag changes whenever the user's password, certificates or
	// enabled flag change. Connected clients whose tag no longer matches are
	// disconnected.
	CredentialTag string
}

// Snapshot is one immutable configuration version.
type Snapshot struct {
	Version   uint64
	LoadedAt  time.Time
	Users     map[string]*User
	CertUsers map[[32]byte]*User
	// RoleRules maps a role name to its rules, for anonymous clients.
	RoleRules map[string][]acl.Rule
	// ClientCAs verifies client certificates for common-name login; nil when
	// no CA is configured.
	ClientCAs *x509.CertPool
	// TrustedCAFingerprints tracks the SHA-256 fingerprints of all enabled
	// trusted CAs (from file and database) so CA removal disconnects active
	// CA-authenticated sessions on reload.
	TrustedCAFingerprints map[[32]byte]struct{}
	CACount               int
	Retention             *retention.Policies
}

// Build turns database rows into a snapshot. fileCAs are CA certificates from
// the broker's own CA file. Rows that fail validation are skipped and logged.
func Build(rows Rows, fileCAs []*x509.Certificate, version uint64, log *slog.Logger) *Snapshot {
	s := &Snapshot{
		Version:   version,
		LoadedAt:  time.Now(),
		Users:     make(map[string]*User, len(rows.Users)),
		CertUsers: make(map[[32]byte]*User, len(rows.Certs)),
		RoleRules: make(map[string][]acl.Rule, len(rows.Roles)),
	}

	roleNames := s.buildRoles(rows, log)
	byID := s.buildUsers(rows, roleNames)
	s.attachCertificates(rows, byID, log)
	s.buildTrust(rows, fileCAs, log)

	policies := make([]retention.Policy, 0, len(rows.Policies))
	for _, p := range rows.Policies {
		if !topic.ValidFilter(p.TopicFilter) || p.TTLSeconds <= 0 {
			log.Warn("skipping invalid retained message policy", "filter", p.TopicFilter)
			continue
		}
		policies = append(policies, retention.Policy{Filter: p.TopicFilter, TTL: time.Duration(p.TTLSeconds) * time.Second})
	}
	s.Retention = retention.NewPolicies(policies)
	return s
}
func (s *Snapshot) buildRoles(rows Rows, log *slog.Logger) map[int64]string {
	roleNames := make(map[int64]string, len(rows.Roles))
	for _, r := range rows.Roles {
		roleNames[r.ID] = r.Name
		s.RoleRules[r.Name] = nil
	}
	for _, r := range rows.Rules {
		name, ok := roleNames[r.RoleID]
		if !ok {
			continue
		}
		action, ok := acl.ParseAction(r.Action)
		if !ok {
			log.Warn("skipping ACL rule with unknown action", "role", name, "action", r.Action)
			continue
		}
		if !topic.ValidFilter(strings.NewReplacer("${username}", "u", "${clientid}", "c").Replace(r.TopicFilter)) {
			log.Warn("skipping ACL rule with invalid topic filter", "role", name, "filter", r.TopicFilter)
			continue
		}
		s.RoleRules[name] = append(s.RoleRules[name], acl.Rule{
			Filter: r.TopicFilter,
			Action: action,
			Allow:  !strings.EqualFold(r.Permission, "DENY"),
		})
	}

	return roleNames
}
func (s *Snapshot) buildUsers(rows Rows, roleNames map[int64]string) map[int64]*User {
	byID := make(map[int64]*User, len(rows.Users))
	for _, u := range rows.Users {
		user := &User{ID: u.ID, Username: u.Username, PasswordHash: u.PasswordHash, Enabled: u.Enabled}
		s.Users[u.Username] = user
		byID[u.ID] = user
	}
	for _, ur := range rows.UserRoles {
		user, name := byID[ur.UserID], roleNames[ur.RoleID]
		if user == nil || name == "" {
			continue
		}
		user.Roles = append(user.Roles, name)
	}

	return byID
}
func (s *Snapshot) attachCertificates(rows Rows, byID map[int64]*User, log *slog.Logger) {
	certsByUser := make(map[int64][]string)
	for _, c := range rows.Certs {
		user := byID[c.UserID]
		raw, err := hex.DecodeString(c.Fingerprint)
		if user == nil || err != nil || len(raw) != sha256.Size {
			log.Warn("skipping client certificate with invalid fingerprint", "fingerprint", c.Fingerprint)
			continue
		}
		var fp [32]byte
		copy(fp[:], raw)
		s.CertUsers[fp] = user
		certsByUser[user.ID] = append(certsByUser[user.ID], strings.ToLower(c.Fingerprint))
	}

	for _, user := range s.Users {
		sort.Strings(user.Roles)
		for _, role := range user.Roles {
			user.Rules = append(user.Rules, s.RoleRules[role]...)
		}
		certs := certsByUser[user.ID]
		sort.Strings(certs)
		h := sha256.New()
		h.Write([]byte(user.PasswordHash))
		if user.Enabled {
			h.Write([]byte{1})
		} else {
			h.Write([]byte{0})
		}
		h.Write([]byte(strings.Join(certs, ",")))
		user.CredentialTag = hex.EncodeToString(h.Sum(nil))
	}

}
func (s *Snapshot) buildTrust(rows Rows, fileCAs []*x509.Certificate, log *slog.Logger) {
	pool := x509.NewCertPool()
	caFingerprints := make(map[[32]byte]struct{})
	for _, ca := range fileCAs {
		pool.AddCert(ca)
		caFingerprints[sha256.Sum256(ca.Raw)] = struct{}{}
		s.CACount++
	}
	for _, ca := range rows.CAs {
		certs := ParseCertificates([]byte(ca.PEM))
		if len(certs) == 0 {
			log.Warn("skipping trusted CA without a valid certificate", "name", ca.Name)
			continue
		}
		for _, c := range certs {
			pool.AddCert(c)
			caFingerprints[sha256.Sum256(c.Raw)] = struct{}{}
			s.CACount++
		}
	}
	if s.CACount > 0 {
		s.ClientCAs = pool
		s.TrustedCAFingerprints = caFingerprints
	}

}

// ParseCertificates returns every certificate in PEM data.
func ParseCertificates(data []byte) []*x509.Certificate {
	var out []*x509.Certificate
	for {
		var block *pem.Block
		block, data = pem.Decode(data)
		if block == nil {
			return out
		}
		if block.Type != "CERTIFICATE" {
			continue
		}
		if c, err := x509.ParseCertificate(block.Bytes); err == nil {
			out = append(out, c)
		}
	}
}
