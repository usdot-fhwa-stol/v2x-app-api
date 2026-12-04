\set ON_ERROR_STOP on

-- Run against a throwaway database: migration 010 creates real tables and
-- commits its own transaction.
--   createdb mqtt_providers_test
--   psql -X -v ON_ERROR_STOP=1 --dbname=mqtt_providers_test \
--     -f resources/postgres/migrations/tests/010_add_mqtt_providers_test.sql
--   dropdb mqtt_providers_test

\ir ../010_add_mqtt_providers.sql
\ir ../010_add_mqtt_providers.sql

-- Seeds are created once and match the documented ACL rules.
DO $$
DECLARE
    actual TEXT;
BEGIN
    IF (SELECT COUNT(*) FROM mqtt_providers) <> 3 THEN
        RAISE EXCEPTION 'Expected 3 seeded providers';
    END IF;

    IF (SELECT enabled FROM mqtt_providers WHERE provider_key = 'av') THEN
        RAISE EXCEPTION 'AV must be seeded disabled';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM mqtt_providers
        WHERE provider_key = 'av' AND mqtt_host = 'v2x.aitoms.net' AND mqtt_port = 1883
            AND mqtt_protocol = 'tcp' AND mqtt_auth_type = 'USERNAME_PASSWORD'
            AND payload_format = 'UNSIGNED_UPER' AND rest_auth_type IS NULL AND rest_base_url IS NULL
    ) THEN
        RAISE EXCEPTION 'AV provider seed is wrong';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM mqtt_providers
        WHERE provider_key = 'nmi' AND enabled AND mqtt_host = 'mqtt.us.mobilityinterchange.com'
            AND mqtt_auth_type = 'NONE' AND payload_format = 'IEEE1609_2_SIGNED_UPER'
    ) THEN
        RAISE EXCEPTION 'NMI provider seed is wrong';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM mqtt_providers
        WHERE provider_key = 'etx' AND connection_source = 'ETX_CONNECTION'
            AND mqtt_auth_type = 'CLIENT_CERT' AND payload_format = 'GEO_ROUTED_PROTO_UNSIGNED_UPER'
    ) THEN
        RAISE EXCEPTION 'ETX provider seed is wrong';
    END IF;

    SELECT string_agg(t.topic, ',' ORDER BY t.topic_order) INTO actual
    FROM mqtt_provider_acl_subscribe_topics t
    JOIN mqtt_provider_acl_rules r ON r.id = t.rule_id
    WHERE r.name = 'av.mobile.default';
    IF actual IS DISTINCT FROM 'PSM/unsigned/J2735/{subscribeAgency}/@,BSM/unsigned/J2735/{subscribeAgency}/@,'
            || 'SDSM/unsigned/J2735/{subscribeAgency}/@,SPAT/unsigned/J2735/{subscribeAgency}/@,'
            || 'MAP/unsigned/J2735/{subscribeAgency}/@,TIM/unsigned/J2735/@' THEN
        RAISE EXCEPTION 'AV subscribe topics are wrong: %', actual;
    END IF;

    SELECT string_agg(t.topic, ',' ORDER BY t.topic_order) INTO actual
    FROM mqtt_provider_acl_publish_topics t
    JOIN mqtt_provider_acl_rules r ON r.id = t.rule_id
    WHERE r.name = 'av.mobile.default';
    IF actual IS DISTINCT FROM 'PSM/unsigned/J2735/{publishAgency}/@,BSM/unsigned/J2735/{publishAgency}/@' THEN
        RAISE EXCEPTION 'AV publish topics are wrong: %', actual;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM mqtt_provider_acl_rules r
        JOIN mqtt_provider_acl_subscribe_topics s ON s.rule_id = r.id
        JOIN mqtt_provider_acl_publish_topics p ON p.rule_id = r.id
        WHERE r.name = 'nmi.mobile.default' AND r.subscribe_limit = 36
            AND r.geohash_symbol = '@' AND r.geohash_levels = 7
            AND r.publish_precision = 7 AND r.subscribe_precision = 7 AND r.subscribe_grid_radius = 1
            AND s.topic = 'v1/g32/@/31|19|18|41' AND p.topic = 'v1/g32/@/20|32'
    ) THEN
        RAISE EXCEPTION 'NMI ACL rule seed is wrong';
    END IF;

    -- (5 topics x 2 default subscribe agencies + TIM) x 9 cells
    IF (SELECT subscribe_limit FROM mqtt_provider_acl_rules WHERE name = 'av.mobile.default') <> 99 THEN
        RAISE EXCEPTION 'AV subscribe limit should be 99';
    END IF;

    IF EXISTS (SELECT 1 FROM mqtt_provider_rest_endpoints) THEN
        RAISE EXCEPTION 'REST endpoints must not be seeded (configured from the provider API spec)';
    END IF;

    IF EXISTS (SELECT 1 FROM mqtt_provider_credentials) THEN
        RAISE EXCEPTION 'Credentials must not be seeded';
    END IF;

    IF EXISTS (SELECT 1 FROM mqtt_provider_topic_variables) THEN
        RAISE EXCEPTION 'Topic variables must not be seeded (env defaults apply)';
    END IF;

    IF (SELECT message_id FROM j2735_message_ids WHERE code = 'SDSM') <> 41 THEN
        RAISE EXCEPTION 'SDSM must map to messageId 41';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM j2735_message_ids
            WHERE code = 'TIM' AND message_id = 31 AND asn1_name = 'travelerInformation') THEN
        RAISE EXCEPTION 'TIM must map to messageId 31 / travelerInformation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM j2735_message_ids
            WHERE code = 'RTCM' AND message_id = 28 AND asn1_name = 'rtcmCorrections') THEN
        RAISE EXCEPTION 'RTCM must map to messageId 28 / rtcmCorrections';
    END IF;
    -- Every current J2735 (2024) DSRCmsgID, 18-50, and nothing else.
    IF (SELECT COUNT(*) FROM j2735_message_ids) <> 33
            OR (SELECT MIN(message_id) FROM j2735_message_ids) <> 18
            OR (SELECT MAX(message_id) FROM j2735_message_ids) <> 50 THEN
        RAISE EXCEPTION 'Expected J2735 message ids 18-50 (33 rows)';
    END IF;

    -- Message topics: one per message type and direction, all BINARY with the
    -- provider's payload format.
    SELECT string_agg(m.direction || ':' || m.message_code || '=' || m.topic, ','
            ORDER BY m.direction, m.message_code) INTO actual
    FROM mqtt_provider_message_topics m JOIN mqtt_providers p ON p.id = m.provider_id
    WHERE p.provider_key = 'av';
    IF actual IS DISTINCT FROM 'PUBLISH:BSM=BSM/unsigned/J2735/{publishAgency}/@,'
            || 'PUBLISH:PSM=PSM/unsigned/J2735/{publishAgency}/@,'
            || 'SUBSCRIBE:BSM=BSM/unsigned/J2735/{subscribeAgency}/@,'
            || 'SUBSCRIBE:MAP=MAP/unsigned/J2735/{subscribeAgency}/@,'
            || 'SUBSCRIBE:PSM=PSM/unsigned/J2735/{subscribeAgency}/@,'
            || 'SUBSCRIBE:SDSM=SDSM/unsigned/J2735/{subscribeAgency}/@,'
            || 'SUBSCRIBE:SPAT=SPAT/unsigned/J2735/{subscribeAgency}/@,'
            || 'SUBSCRIBE:TIM=TIM/unsigned/J2735/@' THEN
        RAISE EXCEPTION 'AV message topics are wrong: %', actual;
    END IF;

    SELECT string_agg(m.direction || ':' || m.message_code || '=' || m.topic, ','
            ORDER BY m.direction, m.message_code) INTO actual
    FROM mqtt_provider_message_topics m JOIN mqtt_providers p ON p.id = m.provider_id
    WHERE p.provider_key = 'nmi';
    IF actual IS DISTINCT FROM 'PUBLISH:BSM=v1/g32/@/20,PUBLISH:PSM=v1/g32/@/32,'
            || 'SUBSCRIBE:MAP=v1/g32/@/18,SUBSCRIBE:SDSM=v1/g32/@/41,'
            || 'SUBSCRIBE:SPAT=v1/g32/@/19,SUBSCRIBE:TIM=v1/g32/@/31' THEN
        RAISE EXCEPTION 'NMI message topics are wrong: %', actual;
    END IF;

    -- NMI topics end in the J2735 messageId of their message type.
    IF EXISTS (SELECT 1 FROM mqtt_provider_message_topics m
            JOIN mqtt_providers p ON p.id = m.provider_id
            JOIN j2735_message_ids j ON j.code = m.message_code
            WHERE p.provider_key = 'nmi' AND m.topic <> 'v1/g32/@/' || j.message_id) THEN
        RAISE EXCEPTION 'An NMI message topic does not match its messageId';
    END IF;

    IF EXISTS (SELECT 1 FROM mqtt_provider_message_topics
            WHERE payload_encoding <> 'BINARY' OR payload_format IS NOT NULL) THEN
        RAISE EXCEPTION 'Message topics must be seeded BINARY with the provider payload format';
    END IF;

    IF EXISTS (SELECT 1 FROM mqtt_provider_message_topics m
            JOIN mqtt_providers p ON p.id = m.provider_id WHERE p.provider_key = 'etx') THEN
        RAISE EXCEPTION 'ETX message topics must not be seeded';
    END IF;
END;
$$;

-- Re-running never overwrites or resurrects admin changes.
UPDATE mqtt_providers SET mqtt_host = 'mqtt.edited.example' WHERE provider_key = 'nmi';
DELETE FROM mqtt_provider_acl_subscribe_topics t
USING mqtt_provider_acl_rules r
WHERE r.id = t.rule_id AND r.name = 'av.mobile.default' AND t.topic_order = 5;
INSERT INTO mqtt_provider_rest_endpoints (provider_id, name, path)
SELECT id, 'tim', '/tims' FROM mqtt_providers WHERE provider_key = 'av';
UPDATE j2735_message_ids SET description = 'edited' WHERE code = 'BSM';
-- Simulate a database that ran an earlier draft of 010: it had no auth type
-- check, named CLIENT_CERT ETX_CERT, and used NULL for anonymous.
ALTER TABLE mqtt_providers DROP CONSTRAINT chk_mqtt_providers_mqtt_auth_type;
ALTER TABLE mqtt_providers ALTER COLUMN mqtt_auth_type DROP NOT NULL;
UPDATE mqtt_providers SET mqtt_auth_type = 'ETX_CERT' WHERE provider_key = 'etx';
UPDATE mqtt_providers SET mqtt_auth_type = NULL WHERE provider_key = 'nmi';
UPDATE mqtt_provider_message_topics m SET payload_encoding = 'HEX'
FROM mqtt_providers p
WHERE p.id = m.provider_id AND p.provider_key = 'av' AND m.direction = 'SUBSCRIBE' AND m.message_code = 'MAP';
DELETE FROM mqtt_provider_message_topics m
USING mqtt_providers p
WHERE p.id = m.provider_id AND p.provider_key = 'av' AND m.direction = 'SUBSCRIBE' AND m.message_code = 'TIM';

\ir ../010_add_mqtt_providers.sql

DO $$
BEGIN
    IF (SELECT mqtt_host FROM mqtt_providers WHERE provider_key = 'nmi') <> 'mqtt.edited.example' THEN
        RAISE EXCEPTION 'Re-run overwrote the NMI host';
    END IF;
    IF (SELECT COUNT(*) FROM mqtt_provider_acl_subscribe_topics t
            JOIN mqtt_provider_acl_rules r ON r.id = t.rule_id
            WHERE r.name = 'av.mobile.default') <> 5 THEN
        RAISE EXCEPTION 'Re-run resurrected a deleted AV subscribe topic';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM mqtt_provider_rest_endpoints
            WHERE name = 'tim' AND path = '/tims' AND allowed_methods = 'GET' AND roles IS NULL) THEN
        RAISE EXCEPTION 'Re-run changed an admin-added REST endpoint, or its defaults are wrong';
    END IF;
    IF (SELECT description FROM j2735_message_ids WHERE code = 'BSM') <> 'edited' THEN
        RAISE EXCEPTION 'Re-run overwrote a message id row';
    END IF;
    IF (SELECT mqtt_auth_type FROM mqtt_providers WHERE provider_key = 'etx') <> 'CLIENT_CERT' THEN
        RAISE EXCEPTION 'Re-run did not rename ETX_CERT to CLIENT_CERT';
    END IF;
    IF (SELECT mqtt_auth_type FROM mqtt_providers WHERE provider_key = 'nmi') IS DISTINCT FROM 'NONE' THEN
        RAISE EXCEPTION 'Re-run did not turn a NULL auth type into NONE';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_mqtt_providers_mqtt_auth_type') THEN
        RAISE EXCEPTION 'Re-run did not restore the auth type check';
    END IF;
    IF (SELECT m.payload_encoding FROM mqtt_provider_message_topics m
            JOIN mqtt_providers p ON p.id = m.provider_id
            WHERE p.provider_key = 'av' AND m.direction = 'SUBSCRIBE' AND m.message_code = 'MAP') <> 'HEX' THEN
        RAISE EXCEPTION 'Re-run overwrote an admin-changed payload encoding';
    END IF;
    IF (SELECT COUNT(*) FROM mqtt_provider_message_topics m
            JOIN mqtt_providers p ON p.id = m.provider_id WHERE p.provider_key = 'av') <> 7 THEN
        RAISE EXCEPTION 'Re-run resurrected a deleted AV message topic';
    END IF;
END;
$$;

-- updated_at trigger fires (each psql statement is its own transaction, so
-- CURRENT_TIMESTAMP advances past created_at).
UPDATE mqtt_providers SET display_name = 'ETX' WHERE provider_key = 'etx';
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM mqtt_providers WHERE provider_key = 'etx' AND updated_at > created_at) THEN
        RAISE EXCEPTION 'updated_at trigger did not fire';
    END IF;
END;
$$;

-- Constraints reject invalid rows.
DO $$
BEGIN
    BEGIN
        INSERT INTO mqtt_providers (provider_key, display_name, provider_type, payload_format)
        VALUES ('static-no-host', 'X', 'GENERIC', 'UNSIGNED_UPER');
        RAISE EXCEPTION 'Enabled STATIC provider without host was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_providers (provider_key, display_name, provider_type, payload_format, enabled)
        VALUES ('Bad Key', 'X', 'GENERIC', 'UNSIGNED_UPER', FALSE);
        RAISE EXCEPTION 'Invalid provider_key was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_providers (provider_key, display_name, provider_type, payload_format, enabled, mqtt_auth_type)
        VALUES ('bad-auth', 'X', 'GENERIC', 'UNSIGNED_UPER', FALSE, 'TOKEN');
        RAISE EXCEPTION 'Unknown mqtt_auth_type was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_providers (provider_key, display_name, provider_type, payload_format, enabled, mqtt_auth_type)
        VALUES ('null-auth', 'X', 'GENERIC', 'UNSIGNED_UPER', FALSE, NULL);
        RAISE EXCEPTION 'NULL mqtt_auth_type was accepted';
    EXCEPTION WHEN not_null_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_providers (provider_key, display_name, provider_type, payload_format, enabled)
        VALUES ('bad-format', 'X', 'GENERIC', 'UPER_HEX', FALSE);
        RAISE EXCEPTION 'Unknown payload_format was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_providers (provider_key, display_name, provider_type, payload_format,
                mqtt_host, mqtt_protocol, mqtt_port)
        VALUES ('bad-port', 'X', 'GENERIC', 'UNSIGNED_UPER', 'h', 'tcp', 70000);
        RAISE EXCEPTION 'Invalid port was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_acl_rules (provider_id, name, subscribe_precision)
        SELECT id, 'too-precise', 8 FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'subscribe_precision above geohash_levels was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_acl_rules (provider_id, name, subscribe_grid_radius)
        SELECT id, 'too-wide', 3 FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'subscribe_grid_radius 3 was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_acl_rules (provider_id, name)
        SELECT id, 'nmi.mobile.default' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Duplicate rule name was accepted';
    EXCEPTION WHEN unique_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_acl_rules (provider_id, name, roles)
        SELECT id, 'bad-roles', 'USER,GUEST' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Unknown ACL rule role was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;
END;
$$;

-- REST proxy allowlist: methods, roles, names and paths are checked.
INSERT INTO mqtt_provider_rest_endpoints (provider_id, name, path, allowed_methods, roles)
SELECT id, 'tim-deposit', '/tims', 'GET,POST', 'DEPOSITOR,ADMIN' FROM mqtt_providers WHERE provider_key = 'av';
DO $$
DECLARE
    bad TEXT;
BEGIN
    FOREACH bad IN ARRAY ARRAY['', 'get', 'GET,FOO', 'GET,', 'GET POST'] LOOP
        BEGIN
            INSERT INTO mqtt_provider_rest_endpoints (provider_id, name, path, allowed_methods)
            SELECT id, 'bad-methods', '/x', bad FROM mqtt_providers WHERE provider_key = 'av';
            RAISE EXCEPTION 'Invalid allowed_methods % was accepted', quote_literal(bad);
        EXCEPTION WHEN check_violation THEN
            NULL;
        END;
    END LOOP;

    BEGIN
        INSERT INTO mqtt_provider_rest_endpoints (provider_id, name, path, roles)
        SELECT id, 'bad-roles', '/x', 'USER,GUEST' FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'Unknown REST endpoint role was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_rest_endpoints (provider_id, name, path)
        SELECT id, 'no-slash', 'tims' FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'REST endpoint path without leading / was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_rest_endpoints (provider_id, name, path)
        SELECT id, 'Bad Name', '/x' FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'Invalid REST endpoint name was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;
END;
$$;

-- Credentials: one set per provider and role.
INSERT INTO mqtt_provider_credentials (provider_id, credential_role)
SELECT id, 'USER' FROM mqtt_providers WHERE provider_key = 'av';
INSERT INTO mqtt_provider_credentials (provider_id, credential_role)
SELECT id, 'DEPOSITOR' FROM mqtt_providers WHERE provider_key = 'av';
DO $$
BEGIN
    BEGIN
        INSERT INTO mqtt_provider_credentials (provider_id, credential_role)
        SELECT id, 'USER' FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'Second credential set for the same provider and role was accepted';
    EXCEPTION WHEN unique_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_credentials (provider_id, credential_role)
        SELECT id, 'DEFAULT' FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'Unknown credential role was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_credentials (provider_id)
        SELECT id FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'Credential set without a role was accepted';
    EXCEPTION WHEN not_null_violation THEN
        NULL;
    END;
END;
$$;

-- Topic variable overrides are ordered lists of literal levels.
INSERT INTO mqtt_provider_topic_variables (provider_id, name, value_order, value)
SELECT id, 'subscribeAgency', v.value_order, v.value
FROM mqtt_providers, (VALUES (0, 'Raven'), (1, 'DDOT')) AS v(value_order, value)
WHERE provider_key = 'av';
DO $$
DECLARE
    bad TEXT;
    actual TEXT;
BEGIN
    SELECT string_agg(value, '|' ORDER BY value_order) INTO actual
    FROM mqtt_provider_topic_variables WHERE name = 'subscribeAgency';
    IF actual IS DISTINCT FROM 'Raven|DDOT' THEN
        RAISE EXCEPTION 'Topic variable values lost their order: %', actual;
    END IF;

    BEGIN
        INSERT INTO mqtt_provider_topic_variables (provider_id, name, value_order, value)
        SELECT id, 'subscribeAgency', 2, 'DDOT' FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'Duplicate topic variable value was accepted';
    EXCEPTION WHEN unique_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_topic_variables (provider_id, name, value_order, value)
        SELECT id, 'subscribeAgency', 0, 'MDOT' FROM mqtt_providers WHERE provider_key = 'av';
        RAISE EXCEPTION 'Duplicate topic variable position was accepted';
    EXCEPTION WHEN unique_violation THEN
        NULL;
    END;

    FOREACH bad IN ARRAY ARRAY['DD/OT', 'DDOT|MDOT', '+', '#', '*', '{x}', 'D@T', ' DDOT', ''] LOOP
        BEGIN
            INSERT INTO mqtt_provider_topic_variables (provider_id, name, value_order, value)
            SELECT id, 'bad', 0, bad FROM mqtt_providers WHERE provider_key = 'nmi';
            RAISE EXCEPTION 'Invalid topic variable value % was accepted', quote_literal(bad);
        EXCEPTION WHEN check_violation THEN
            NULL;
        END;
    END LOOP;

    BEGIN
        INSERT INTO mqtt_provider_topic_variables (provider_id, name, value_order, value)
        SELECT id, '1bad', 0, 'x' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Invalid topic variable name was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_topic_variables (provider_id, name, value_order, value)
        SELECT id, 'bad', -1, 'x' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Negative topic variable position was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO j2735_message_ids (code, message_id, asn1_name) VALUES ('rtcm2', 60, 'rtcm2');
        RAISE EXCEPTION 'Lower-case J2735 code was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO j2735_message_ids (code, message_id, asn1_name) VALUES ('RTCM2', 28, 'rtcm2');
        RAISE EXCEPTION 'Duplicate J2735 messageId was accepted';
    EXCEPTION WHEN unique_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO j2735_message_ids (code, message_id, asn1_name) VALUES ('RTCM2', 60, 'rtcmCorrections');
        RAISE EXCEPTION 'Duplicate J2735 ASN.1 name was accepted';
    EXCEPTION WHEN unique_violation THEN
        NULL;
    END;
END;
$$;

-- Message topics: one per provider, direction and message type; known message
-- types, directions and encodings only.
DO $$
DECLARE
    bad TEXT;
BEGIN
    BEGIN
        INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic)
        SELECT id, 'PUBLISH', 'BSM', 'v1/g32/@/20' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Second message topic for the same provider, direction and type was accepted';
    EXCEPTION WHEN unique_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic)
        SELECT id, 'PUBLISH', 'XYZ', 'x' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Unknown message type was accepted';
    EXCEPTION WHEN foreign_key_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic)
        SELECT id, 'BOTH', 'RTCM', 'x' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Unknown direction was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    FOREACH bad IN ARRAY ARRAY['BASE64', 'hex', ''] LOOP
        BEGIN
            INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic, payload_encoding)
            SELECT id, 'SUBSCRIBE', 'RTCM', 'x', bad FROM mqtt_providers WHERE provider_key = 'nmi';
            RAISE EXCEPTION 'Invalid payload_encoding % was accepted', quote_literal(bad);
        EXCEPTION WHEN check_violation THEN
            NULL;
        END;
    END LOOP;

    BEGIN
        INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic, payload_format)
        SELECT id, 'SUBSCRIBE', 'RTCM', 'x', 'UNSIGNED_UPER_HEX' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Invalid payload_format was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic)
        SELECT id, 'SUBSCRIBE', 'RTCM', '  ' FROM mqtt_providers WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Blank message topic was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;
END;
$$;

-- Deleting a provider cascades to its children.
DELETE FROM mqtt_providers WHERE provider_key = 'av';
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM mqtt_provider_acl_rules WHERE name = 'av.mobile.default') THEN
        RAISE EXCEPTION 'AV rules survived provider delete';
    END IF;
    IF (SELECT COUNT(*) FROM mqtt_provider_acl_subscribe_topics) <> 1 THEN
        RAISE EXCEPTION 'AV topics survived provider delete';
    END IF;
    IF EXISTS (SELECT 1 FROM mqtt_provider_topic_variables) THEN
        RAISE EXCEPTION 'AV topic variables survived provider delete';
    END IF;
    IF EXISTS (SELECT 1 FROM mqtt_provider_credentials) THEN
        RAISE EXCEPTION 'AV credentials survived provider delete';
    END IF;
    IF EXISTS (SELECT 1 FROM mqtt_provider_rest_endpoints) THEN
        RAISE EXCEPTION 'AV REST endpoints survived provider delete';
    END IF;
    IF (SELECT COUNT(*) FROM mqtt_provider_message_topics) <> 6 THEN
        RAISE EXCEPTION 'AV message topics survived provider delete';
    END IF;
END;
$$;

\echo '010_add_mqtt_providers_test: OK'
