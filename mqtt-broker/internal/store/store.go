// Package store reads the broker configuration from PostgreSQL and listens
// for change notifications.
package store

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/snapshot"
)

// Channel is the LISTEN/NOTIFY channel the configuration tables notify on.
const Channel = "mqtt_broker_config"

// Store reads configuration rows. It only ever reads.
type Store struct {
	pool *pgxpool.Pool
	log  *slog.Logger
}

// Open connects to the database. An empty url uses the standard PG*
// environment variables (PGHOST, PGPORT, PGUSER, PGPASSWORD, PGDATABASE, ...).
func Open(ctx context.Context, url string, log *slog.Logger) (*Store, error) {
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		return nil, fmt.Errorf("parse database settings: %w", err)
	}
	cfg.MaxConns = 4
	cfg.ConnConfig.RuntimeParams["application_name"] = "mqtt-broker"
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, fmt.Errorf("create database pool: %w", err)
	}
	return &Store{pool: pool, log: log}, nil
}

// Close closes the pool.
func (s *Store) Close() { s.pool.Close() }

// Ping checks the database connection.
func (s *Store) Ping(ctx context.Context) error { return s.pool.Ping(ctx) }

// Load reads every configuration table in one read-only, repeatable-read
// transaction, so the rows are mutually consistent.
func (s *Store) Load(ctx context.Context) (snapshot.Rows, error) {
	var rows snapshot.Rows
	tx, err := s.pool.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return rows, fmt.Errorf("begin: %w", err)
	}
	defer tx.Rollback(ctx) //nolint:errcheck // read-only

	if rows.Users, err = query(ctx, tx,
		`SELECT id, username, COALESCE(password_hash, ''), enabled FROM mqtt_broker_users`,
		func(r pgx.Rows) (u snapshot.UserRow, err error) {
			err = r.Scan(&u.ID, &u.Username, &u.PasswordHash, &u.Enabled)
			return
		}); err != nil {
		return rows, fmt.Errorf("users: %w", err)
	}
	if rows.Roles, err = query(ctx, tx,
		`SELECT id, name FROM mqtt_broker_roles`,
		func(r pgx.Rows) (v snapshot.RoleRow, err error) {
			err = r.Scan(&v.ID, &v.Name)
			return
		}); err != nil {
		return rows, fmt.Errorf("roles: %w", err)
	}
	if rows.Rules, err = query(ctx, tx,
		`SELECT role_id, topic_filter, action, permission FROM mqtt_broker_acl_rules ORDER BY role_id, rule_order, id`,
		func(r pgx.Rows) (v snapshot.RuleRow, err error) {
			err = r.Scan(&v.RoleID, &v.TopicFilter, &v.Action, &v.Permission)
			return
		}); err != nil {
		return rows, fmt.Errorf("ACL rules: %w", err)
	}
	if rows.UserRoles, err = query(ctx, tx,
		`SELECT user_id, role_id FROM mqtt_broker_user_roles`,
		func(r pgx.Rows) (v snapshot.UserRoleRow, err error) {
			err = r.Scan(&v.UserID, &v.RoleID)
			return
		}); err != nil {
		return rows, fmt.Errorf("user roles: %w", err)
	}
	if rows.Certs, err = query(ctx, tx,
		`SELECT user_id, fingerprint_sha256 FROM mqtt_broker_client_certificates WHERE not_after > CURRENT_TIMESTAMP`,
		func(r pgx.Rows) (v snapshot.CertRow, err error) {
			err = r.Scan(&v.UserID, &v.Fingerprint)
			return
		}); err != nil {
		return rows, fmt.Errorf("client certificates: %w", err)
	}
	if rows.CAs, err = query(ctx, tx,
		`SELECT name, certificate_pem FROM mqtt_broker_trusted_cas WHERE enabled`,
		func(r pgx.Rows) (v snapshot.CARow, err error) {
			err = r.Scan(&v.Name, &v.PEM)
			return
		}); err != nil {
		return rows, fmt.Errorf("trusted CAs: %w", err)
	}
	if rows.Policies, err = query(ctx, tx,
		`SELECT topic_filter, ttl_seconds FROM mqtt_broker_retained_policies`,
		func(r pgx.Rows) (v snapshot.PolicyRow, err error) {
			err = r.Scan(&v.TopicFilter, &v.TTLSeconds)
			return
		}); err != nil {
		return rows, fmt.Errorf("retained policies: %w", err)
	}
	return rows, nil
}

func query[T any](ctx context.Context, tx pgx.Tx, sql string, scan func(pgx.Rows) (T, error)) ([]T, error) {
	r, err := tx.Query(ctx, sql)
	if err != nil {
		return nil, err
	}
	defer r.Close()
	var out []T
	for r.Next() {
		v, err := scan(r)
		if err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, r.Err()
}

// Listen calls changed for every configuration change notification, and
// once after each (re)connection, since changes made while disconnected were
// missed. It reconnects with backoff and returns when ctx is cancelled.
func (s *Store) Listen(ctx context.Context, changed func()) {
	backoff := time.Second
	for ctx.Err() == nil {
		err := s.listenOnce(ctx, changed, func() { backoff = time.Second })
		if ctx.Err() != nil {
			return
		}
		s.log.Warn("configuration change listener disconnected; retrying", "error", err, "retry_in", backoff)
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
		backoff = min(backoff*2, 30*time.Second)
	}
}

func (s *Store) listenOnce(ctx context.Context, changed func(), connected func()) error {
	conn, err := pgx.ConnectConfig(ctx, s.pool.Config().ConnConfig.Copy())
	if err != nil {
		return fmt.Errorf("connect: %w", err)
	}
	defer conn.Close(context.Background())

	if _, err := conn.Exec(ctx, "LISTEN "+Channel); err != nil {
		return fmt.Errorf("listen: %w", err)
	}
	connected()
	s.log.Info("listening for configuration changes", "channel", Channel)
	changed()

	for {
		n, err := conn.WaitForNotification(ctx)
		if err != nil {
			if errors.Is(err, context.Canceled) {
				return err
			}
			return fmt.Errorf("wait: %w", err)
		}
		s.log.Debug("configuration changed", "table", n.Payload)
		changed()
	}
}
