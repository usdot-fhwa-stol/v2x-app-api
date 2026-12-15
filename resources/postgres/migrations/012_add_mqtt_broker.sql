-- Migration 012: MQTT broker configuration
--
-- Configuration for the v2x-app-api MQTT broker (mqtt-broker/): users,
-- role-based ACL rules, client certificates, trusted client CAs and retained
-- message expiry policies. The admin API (/prd/v3/admin/broker/**) writes these
-- tables; the broker reads them and reloads within a second of every change,
-- through the 'mqtt_broker_config' LISTEN/NOTIFY channel.
--
-- Idempotent: safe to re-run. Nothing is seeded.
BEGIN;

CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$ language 'plpgsql';

-- 1) Roles and their ACL rules -------------------------------------------------
CREATE TABLE IF NOT EXISTS mqtt_broker_roles (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(64) NOT NULL UNIQUE,
    description VARCHAR(1024),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT chk_mqtt_broker_roles_name CHECK (name ~ '^[A-Za-z0-9_.-]{1,64}$')
);

CREATE OR REPLACE TRIGGER update_mqtt_broker_roles_updated_at
    BEFORE UPDATE ON mqtt_broker_roles
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- topic_filter is an MQTT topic filter. ${username} and ${clientid} are
-- replaced with the connecting client's values. action PUBLISH covers
-- publishing; SUBSCRIBE covers subscribing and receiving; ALL covers both. A
-- matching DENY always wins over a matching ALLOW; with no match, access is
-- denied.
CREATE TABLE IF NOT EXISTS mqtt_broker_acl_rules (
    id BIGSERIAL PRIMARY KEY,
    role_id BIGINT NOT NULL,
    topic_filter VARCHAR(1024) NOT NULL,
    action VARCHAR(16) NOT NULL,
    permission VARCHAR(8) NOT NULL DEFAULT 'ALLOW',
    rule_order INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT fk_mqtt_broker_acl_rules_role_id FOREIGN KEY (role_id)
        REFERENCES mqtt_broker_roles(id) ON DELETE CASCADE,
    CONSTRAINT uk_mqtt_broker_acl_rules_role_filter_action UNIQUE (role_id, topic_filter, action),
    CONSTRAINT chk_mqtt_broker_acl_rules_topic_filter CHECK (LENGTH(topic_filter) > 0),
    CONSTRAINT chk_mqtt_broker_acl_rules_action CHECK (action IN ('PUBLISH', 'SUBSCRIBE', 'ALL')),
    CONSTRAINT chk_mqtt_broker_acl_rules_permission CHECK (permission IN ('ALLOW', 'DENY'))
);

CREATE INDEX IF NOT EXISTS idx_mqtt_broker_acl_rules_role_id ON mqtt_broker_acl_rules(role_id);

-- 2) Users ----------------------------------------------------------------------
-- password_hash is a bcrypt hash; NULL means the user can't log in with a
-- password (certificate only). Usernames are limited to characters that are
-- safe inside a topic level, because ACL rules can contain ${username}.
CREATE TABLE IF NOT EXISTS mqtt_broker_users (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(128) NOT NULL UNIQUE,
    password_hash VARCHAR(255),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    description VARCHAR(1024),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT chk_mqtt_broker_users_username CHECK (username ~ '^[A-Za-z0-9_.@:-]{1,128}$'),
    CONSTRAINT chk_mqtt_broker_users_password_hash CHECK (password_hash IS NULL OR password_hash ~ '^\$2[aby]\$')
);

CREATE OR REPLACE TRIGGER update_mqtt_broker_users_updated_at
    BEFORE UPDATE ON mqtt_broker_users
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

CREATE TABLE IF NOT EXISTS mqtt_broker_user_roles (
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    PRIMARY KEY (user_id, role_id),
    CONSTRAINT fk_mqtt_broker_user_roles_user_id FOREIGN KEY (user_id)
        REFERENCES mqtt_broker_users(id) ON DELETE CASCADE,
    CONSTRAINT fk_mqtt_broker_user_roles_role_id FOREIGN KEY (role_id)
        REFERENCES mqtt_broker_roles(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_mqtt_broker_user_roles_role_id ON mqtt_broker_user_roles(role_id);

-- 3) Certificates -----------------------------------------------------------------
-- Client certificates pinned to a user by the SHA-256 fingerprint of the DER
-- certificate (lower-case hex). A client presenting one logs in as that user,
-- whether or not the certificate chains to a trusted CA.
CREATE TABLE IF NOT EXISTS mqtt_broker_client_certificates (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    fingerprint_sha256 VARCHAR(64) NOT NULL UNIQUE,
    certificate_pem TEXT NOT NULL,
    subject VARCHAR(1024) NOT NULL,
    issuer VARCHAR(1024) NOT NULL,
    serial_number VARCHAR(128) NOT NULL,
    not_before TIMESTAMP NOT NULL,
    not_after TIMESTAMP NOT NULL,
    description VARCHAR(1024),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    CONSTRAINT fk_mqtt_broker_client_certificates_user_id FOREIGN KEY (user_id)
        REFERENCES mqtt_broker_users(id) ON DELETE CASCADE,
    CONSTRAINT chk_mqtt_broker_client_certificates_fingerprint CHECK (fingerprint_sha256 ~ '^[0-9a-f]{64}$')
);

CREATE INDEX IF NOT EXISTS idx_mqtt_broker_client_certificates_user_id ON mqtt_broker_client_certificates(user_id);

-- CA certificates trusted to issue client certificates. When the broker runs
-- with MQTT_BROKER_TLS_CN_AUTH=true, a client certificate that chains to an
-- enabled CA logs in as the user named by its subject common name.
CREATE TABLE IF NOT EXISTS mqtt_broker_trusted_cas (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(64) NOT NULL UNIQUE,
    fingerprint_sha256 VARCHAR(64) NOT NULL UNIQUE,
    certificate_pem TEXT NOT NULL,
    subject VARCHAR(1024) NOT NULL,
    not_after TIMESTAMP NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    description VARCHAR(1024),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT chk_mqtt_broker_trusted_cas_name CHECK (name ~ '^[A-Za-z0-9_.-]{1,64}$'),
    CONSTRAINT chk_mqtt_broker_trusted_cas_fingerprint CHECK (fingerprint_sha256 ~ '^[0-9a-f]{64}$')
);

CREATE OR REPLACE TRIGGER update_mqtt_broker_trusted_cas_updated_at
    BEFORE UPDATE ON mqtt_broker_trusted_cas
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- 4) Retained message expiry ---------------------------------------------------
-- A retained message on a topic matching topic_filter is deleted ttl_seconds
-- after it was published. When several filters match a topic, the most
-- specific one applies. An MQTT 5 message expiry interval shorter than the TTL
-- still applies. Topics no policy matches keep their retained message.
CREATE TABLE IF NOT EXISTS mqtt_broker_retained_policies (
    id BIGSERIAL PRIMARY KEY,
    topic_filter VARCHAR(1024) NOT NULL UNIQUE,
    ttl_seconds BIGINT NOT NULL,
    description VARCHAR(1024),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT chk_mqtt_broker_retained_policies_topic_filter CHECK (LENGTH(topic_filter) > 0),
    -- at most 10 years
    CONSTRAINT chk_mqtt_broker_retained_policies_ttl CHECK (ttl_seconds BETWEEN 1 AND 315360000)
);

CREATE OR REPLACE TRIGGER update_mqtt_broker_retained_policies_updated_at
    BEFORE UPDATE ON mqtt_broker_retained_policies
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- 5) Change notifications ------------------------------------------------------
-- One notification per statement; PostgreSQL also folds identical
-- notifications within a transaction, so a bulk change costs one reload.
CREATE OR REPLACE FUNCTION notify_mqtt_broker_config()
RETURNS TRIGGER AS $$
BEGIN
    PERFORM pg_notify('mqtt_broker_config', TG_TABLE_NAME);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['mqtt_broker_roles', 'mqtt_broker_acl_rules', 'mqtt_broker_users',
            'mqtt_broker_user_roles', 'mqtt_broker_client_certificates', 'mqtt_broker_trusted_cas',
            'mqtt_broker_retained_policies'] LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS %I ON %I', t || '_notify', t);
        EXECUTE format('CREATE TRIGGER %I AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON %I '
                || 'FOR EACH STATEMENT EXECUTE FUNCTION notify_mqtt_broker_config()', t || '_notify', t);
    END LOOP;
END;
$$;

COMMIT;
