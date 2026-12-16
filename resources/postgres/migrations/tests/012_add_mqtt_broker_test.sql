\set ON_ERROR_STOP on

-- Run against a throwaway database: migration 012 creates real tables and
-- commits its own transaction.
--   createdb mqtt_broker_test
--   psql -X -v ON_ERROR_STOP=1 --dbname=mqtt_broker_test \
--     -f resources/postgres/migrations/tests/012_add_mqtt_broker_test.sql
--   dropdb mqtt_broker_test

\ir ../012_add_mqtt_broker.sql
\ir ../012_add_mqtt_broker.sql

-- Every table has exactly one statement-level notify trigger, even after a re-run.
DO $$
DECLARE
    t TEXT;
    n INTEGER;
BEGIN
    FOREACH t IN ARRAY ARRAY['mqtt_broker_roles', 'mqtt_broker_acl_rules', 'mqtt_broker_users',
            'mqtt_broker_user_roles', 'mqtt_broker_client_certificates', 'mqtt_broker_trusted_cas',
            'mqtt_broker_retained_policies'] LOOP
        SELECT COUNT(*) INTO n FROM pg_trigger
        WHERE tgrelid = t::regclass AND tgname = t || '_notify' AND NOT tgisinternal;
        IF n <> 1 THEN
            RAISE EXCEPTION 'Expected one notify trigger on %, found %', t, n;
        END IF;
    END LOOP;
END;
$$;

-- Valid rows are accepted; updated_at moves on update.
DO $$
DECLARE
    role_id BIGINT;
    user_id BIGINT;
    policy_id BIGINT;
BEGIN
    INSERT INTO mqtt_broker_roles (name) VALUES ('vehicle') RETURNING id INTO role_id;
    INSERT INTO mqtt_broker_acl_rules (role_id, topic_filter, action, permission)
    VALUES (role_id, 'vehicles/${username}/#', 'PUBLISH', 'ALLOW'),
           (role_id, 'vehicles/+/secret', 'ALL', 'DENY');
    INSERT INTO mqtt_broker_acl_rules (role_id, topic_filter, action)
    VALUES (role_id, 'TIM/#', 'SUBSCRIBE');
    IF (SELECT permission FROM mqtt_broker_acl_rules WHERE topic_filter = 'TIM/#') <> 'ALLOW' THEN
        RAISE EXCEPTION 'permission must default to ALLOW';
    END IF;

    INSERT INTO mqtt_broker_users (username, password_hash)
    VALUES ('obu-1@fleet', '$2a$10$abcdefghijklmnopqrstuuJ0DzcUkIGOCuJ0z6nV3J7qrMGs0rVbS')
    RETURNING id INTO user_id;
    INSERT INTO mqtt_broker_users (username) VALUES ('cert-only');
    INSERT INTO mqtt_broker_user_roles (user_id, role_id) VALUES (user_id, role_id);
    INSERT INTO mqtt_broker_client_certificates (user_id, fingerprint_sha256, certificate_pem, subject, issuer,
            serial_number, not_before, not_after)
    VALUES (user_id, repeat('a', 64), 'pem', 'CN=obu-1', 'CN=ca', '01', now(), now() + interval '1 year');
    INSERT INTO mqtt_broker_trusted_cas (name, fingerprint_sha256, certificate_pem, subject, not_after)
    VALUES ('fleet-ca', repeat('b', 64), 'pem', 'CN=ca', now() + interval '1 year');
    INSERT INTO mqtt_broker_retained_policies (topic_filter, ttl_seconds)
    VALUES ('TIM/#', 3600)
    RETURNING id INTO policy_id;

    -- the trigger overwrites any updated_at the statement sets
    UPDATE mqtt_broker_users SET enabled = FALSE, updated_at = '2000-01-01' WHERE id = user_id;
    IF (SELECT updated_at FROM mqtt_broker_users WHERE id = user_id) < '2001-01-01' THEN
        RAISE EXCEPTION 'updated_at trigger did not fire';
    END IF;
    UPDATE mqtt_broker_retained_policies SET ttl_seconds = 60, updated_at = '2000-01-01' WHERE id = policy_id;
    IF (SELECT updated_at FROM mqtt_broker_retained_policies WHERE id = policy_id) < '2001-01-01' THEN
        RAISE EXCEPTION 'retained policy updated_at trigger did not fire';
    END IF;
END;
$$;

-- Check constraints reject invalid rows.
DO $$
DECLARE
    role_id BIGINT := (SELECT id FROM mqtt_broker_roles WHERE name = 'vehicle');
    user_id BIGINT := (SELECT id FROM mqtt_broker_users WHERE username = 'obu-1@fleet');
    stmt TEXT;
BEGIN
    FOREACH stmt IN ARRAY ARRAY[
        $s$INSERT INTO mqtt_broker_roles (name) VALUES ('bad name')$s$,
        $s$INSERT INTO mqtt_broker_roles (name) VALUES ('vehicle')$s$,
        format($s$INSERT INTO mqtt_broker_acl_rules (role_id, topic_filter, action) VALUES (%s, '', 'PUBLISH')$s$, role_id),
        format($s$INSERT INTO mqtt_broker_acl_rules (role_id, topic_filter, action) VALUES (%s, 'a', 'READ')$s$, role_id),
        format($s$INSERT INTO mqtt_broker_acl_rules (role_id, topic_filter, action, permission) VALUES (%s, 'a', 'ALL', 'MAYBE')$s$, role_id),
        format($s$INSERT INTO mqtt_broker_acl_rules (role_id, topic_filter, action) VALUES (%s, 'TIM/#', 'SUBSCRIBE')$s$, role_id),
        $s$INSERT INTO mqtt_broker_acl_rules (role_id, topic_filter, action) VALUES (-1, 'a', 'ALL')$s$,
        $s$INSERT INTO mqtt_broker_users (username) VALUES ('a/b')$s$,
        $s$INSERT INTO mqtt_broker_users (username) VALUES ('a+b')$s$,
        $s$INSERT INTO mqtt_broker_users (username) VALUES ('')$s$,
        $s$INSERT INTO mqtt_broker_users (username, password_hash) VALUES ('plain', 'hunter2')$s$,
        format($s$INSERT INTO mqtt_broker_client_certificates (user_id, fingerprint_sha256, certificate_pem, subject,
            issuer, serial_number, not_before, not_after) VALUES (%s, 'ABC', 'p', 's', 'i', '1', now(), now())$s$, user_id),
        format($s$INSERT INTO mqtt_broker_client_certificates (user_id, fingerprint_sha256, certificate_pem, subject,
            issuer, serial_number, not_before, not_after) VALUES (%s, repeat('a', 64), 'p', 's', 'i', '1', now(), now())$s$, user_id),
        $s$INSERT INTO mqtt_broker_trusted_cas (name, fingerprint_sha256, certificate_pem, subject, not_after)
            VALUES ('bad name', repeat('c', 64), 'p', 's', now())$s$,
        $s$INSERT INTO mqtt_broker_retained_policies (topic_filter, ttl_seconds) VALUES ('x', 0)$s$,
        $s$INSERT INTO mqtt_broker_retained_policies (topic_filter, ttl_seconds) VALUES ('x', 315360001)$s$,
        $s$INSERT INTO mqtt_broker_retained_policies (topic_filter, ttl_seconds) VALUES ('', 10)$s$,
        $s$INSERT INTO mqtt_broker_retained_policies (topic_filter, ttl_seconds) VALUES ('TIM/#', 10)$s$
    ] LOOP
        BEGIN
            EXECUTE stmt;
            RAISE EXCEPTION 'Statement should have failed: %', stmt USING ERRCODE = 'P0001';
        EXCEPTION
            WHEN check_violation OR unique_violation OR foreign_key_violation OR not_null_violation THEN
                NULL;
        END;
    END LOOP;
END;
$$;

-- Deleting a role or user cascades to its rules, memberships and certificates.
DO $$
BEGIN
    DELETE FROM mqtt_broker_roles WHERE name = 'vehicle';
    IF EXISTS (SELECT 1 FROM mqtt_broker_acl_rules) OR EXISTS (SELECT 1 FROM mqtt_broker_user_roles) THEN
        RAISE EXCEPTION 'role delete did not cascade';
    END IF;
    DELETE FROM mqtt_broker_users WHERE username = 'obu-1@fleet';
    IF EXISTS (SELECT 1 FROM mqtt_broker_client_certificates) THEN
        RAISE EXCEPTION 'user delete did not cascade to certificates';
    END IF;
END;
$$;

-- A re-run keeps existing rows.
\ir ../012_add_mqtt_broker.sql
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM mqtt_broker_users WHERE username = 'cert-only')
            OR NOT EXISTS (SELECT 1 FROM mqtt_broker_retained_policies WHERE topic_filter = 'TIM/#') THEN
        RAISE EXCEPTION 're-run lost data';
    END IF;
END;
$$;

\echo '012_add_mqtt_broker_test: OK'
