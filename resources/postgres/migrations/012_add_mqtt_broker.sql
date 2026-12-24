-- Migration 012: MQTT broker configuration
--
-- Configuration for the v2x-app-api MQTT broker (mqtt-broker/): role-based ACL
-- rules, a denylist of token subjects and retained message expiry policies.
-- Users and their roles are in Keycloak. The admin API
-- (/prd/v3/admin/broker/**) writes these tables; the broker reads them and
-- reloads within a second of every change, through the 'mqtt_broker_config'
-- LISTEN/NOTIFY channel.
--
-- Idempotent: safe to re-run. Nothing is seeded. Stops without changing
-- anything if a table exists without the constraints defined here.
BEGIN;

-- CREATE TABLE IF NOT EXISTS skips a table that already exists, whatever its
-- definition. Tables that Hibernate created (ddl-auto=update) lack the
-- constraints, defaults and cascades below, so stop instead of keeping them.
DO $$
DECLARE
    missing TEXT;
BEGIN
    SELECT string_agg(t || ': ' || c, E'\n' ORDER BY t, c) INTO missing
    FROM (VALUES
        ('mqtt_broker_roles', 'chk_mqtt_broker_roles_name'),
        ('mqtt_broker_acl_rules', 'fk_mqtt_broker_acl_rules_role_id'),
        ('mqtt_broker_acl_rules', 'uk_mqtt_broker_acl_rules_role_filter_action'),
        ('mqtt_broker_acl_rules', 'chk_mqtt_broker_acl_rules_topic_filter'),
        ('mqtt_broker_acl_rules', 'chk_mqtt_broker_acl_rules_action'),
        ('mqtt_broker_acl_rules', 'chk_mqtt_broker_acl_rules_permission'),
        ('mqtt_broker_denied_subjects', 'chk_mqtt_broker_denied_subjects_subject'),
        ('mqtt_broker_retained_policies', 'chk_mqtt_broker_retained_policies_topic_filter'),
        ('mqtt_broker_retained_policies', 'chk_mqtt_broker_retained_policies_ttl')
    ) AS expected(t, c)
    WHERE to_regclass(t) IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = to_regclass(t) AND conname = c);

    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'mqtt_broker_* tables already exist without the constraints migration 012 defines'
            USING DETAIL = E'Missing constraints:\n' || missing,
                HINT = 'Hibernate creates such tables when the API starts before this migration. Stop the API, '
                    || 'drop the mqtt_broker_* tables if they are empty, and run this migration again. If they '
                    || 'contain rows, see "Tables created by Hibernate" in resources/postgres/migrations/README.md.';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$ language 'plpgsql';

-- 1) Roles and their ACL rules -------------------------------------------------
-- A role's name is the name of a client role of the Keycloak client 'v2x-mb'.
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

-- 2) Denied subjects -------------------------------------------------------------
-- subject is the 'sub' claim of a Keycloak token. Until expires_at, the broker
-- rejects the subject's logins and disconnects its sessions. An entry must last
-- at least as long as the tokens already issued to the subject.
CREATE TABLE IF NOT EXISTS mqtt_broker_denied_subjects (
    id BIGSERIAL PRIMARY KEY,
    subject VARCHAR(255) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    description VARCHAR(1024),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT chk_mqtt_broker_denied_subjects_subject CHECK (LENGTH(TRIM(subject)) > 0)
);

CREATE OR REPLACE TRIGGER update_mqtt_broker_denied_subjects_updated_at
    BEFORE UPDATE ON mqtt_broker_denied_subjects
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- 3) Retained message expiry ---------------------------------------------------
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

-- 4) Change notifications ------------------------------------------------------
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
    FOREACH t IN ARRAY ARRAY['mqtt_broker_roles', 'mqtt_broker_acl_rules', 'mqtt_broker_denied_subjects',
            'mqtt_broker_retained_policies'] LOOP
        EXECUTE format('CREATE OR REPLACE TRIGGER %I AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON %I '
                || 'FOR EACH STATEMENT EXECUTE FUNCTION notify_mqtt_broker_config()', t || '_notify', t);
    END LOOP;
END;
$$;

COMMIT;
