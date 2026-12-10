\set ON_ERROR_STOP on

-- Run against a throwaway database: migrations 010 and 011 create and change
-- real tables and commit their own transactions.
--   createdb mqtt_publish_settings_test
--   psql -X -v ON_ERROR_STOP=1 --dbname=mqtt_publish_settings_test \
--     -f resources/postgres/migrations/tests/011_add_mqtt_publish_settings_test.sql
--   dropdb mqtt_publish_settings_test

\ir ../010_add_mqtt_providers.sql

-- Mark NMI as admin-edited; only AV's unedited row may change.
UPDATE mqtt_providers SET updated_by = 'admin' WHERE provider_key = 'nmi';

\ir ../011_add_mqtt_publish_settings.sql
\ir ../011_add_mqtt_publish_settings.sql

-- Defaults and the AV switch.
DO $$
BEGIN
    IF (SELECT mqtt_version FROM mqtt_providers WHERE provider_key = 'av') <> 'V5' THEN
        RAISE EXCEPTION 'AV must be switched to V5';
    END IF;
    IF (SELECT mqtt_version FROM mqtt_providers WHERE provider_key = 'nmi') <> 'V3_1_1' THEN
        RAISE EXCEPTION 'NMI must stay V3_1_1';
    END IF;
    IF (SELECT mqtt_version FROM mqtt_providers WHERE provider_key = 'etx') <> 'V3_1_1' THEN
        RAISE EXCEPTION 'ETX must stay V3_1_1';
    END IF;
    IF (SELECT updated_by FROM mqtt_providers WHERE provider_key = 'av') <> 'migration-010' THEN
        RAISE EXCEPTION 'AV updated_by must be left as is';
    END IF;
    IF EXISTS (SELECT 1 FROM mqtt_provider_message_topics
            WHERE qos <> 0 OR retain OR message_expiry_seconds IS NOT NULL) THEN
        RAISE EXCEPTION 'Existing message topics must get qos 0, no retain and no expiry';
    END IF;
    IF (SELECT COUNT(*) FROM pg_constraint WHERE conname IN (
            'chk_mqtt_providers_mqtt_version', 'chk_mqtt_providers_etx_mqtt_version',
            'chk_mqtt_provider_message_topics_qos', 'chk_mqtt_provider_message_topics_retain',
            'chk_mqtt_provider_message_topics_message_expiry')) <> 5 THEN
        RAISE EXCEPTION 'Expected each 011 constraint exactly once';
    END IF;
END;
$$;

-- An admin who set AV back to V3_1_1 keeps it on a re-run.
UPDATE mqtt_providers SET mqtt_version = 'V3_1_1', updated_by = 'admin' WHERE provider_key = 'av';
\ir ../011_add_mqtt_publish_settings.sql
DO $$
BEGIN
    IF (SELECT mqtt_version FROM mqtt_providers WHERE provider_key = 'av') <> 'V3_1_1' THEN
        RAISE EXCEPTION 'Re-run overwrote an admin-set AV version';
    END IF;
END;
$$;
UPDATE mqtt_providers SET mqtt_version = 'V5' WHERE provider_key = 'av';

-- Valid and invalid values.
DO $$
DECLARE
    v_av BIGINT := (SELECT id FROM mqtt_providers WHERE provider_key = 'av');
    bad INTEGER;
BEGIN
    -- A retained TIM publish topic with QoS 1 and an expiry is accepted.
    INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic,
            qos, retain, message_expiry_seconds)
    VALUES (v_av, 'PUBLISH', 'TIM', 'TIM/unsigned/J2735/@', 1, TRUE, 3600);

    FOREACH bad IN ARRAY ARRAY[-1, 3] LOOP
        BEGIN
            UPDATE mqtt_provider_message_topics SET qos = bad
            WHERE provider_id = v_av AND direction = 'PUBLISH' AND message_code = 'TIM';
            RAISE EXCEPTION 'qos % was accepted', bad;
        EXCEPTION WHEN check_violation THEN
            NULL;
        END;
    END LOOP;

    FOREACH bad IN ARRAY ARRAY[0, -5] LOOP
        BEGIN
            UPDATE mqtt_provider_message_topics SET message_expiry_seconds = bad
            WHERE provider_id = v_av AND direction = 'PUBLISH' AND message_code = 'TIM';
            RAISE EXCEPTION 'message_expiry_seconds % was accepted', bad;
        EXCEPTION WHEN check_violation THEN
            NULL;
        END;
    END LOOP;

    BEGIN
        UPDATE mqtt_provider_message_topics SET retain = TRUE
        WHERE provider_id = v_av AND direction = 'SUBSCRIBE' AND message_code = 'TIM';
        RAISE EXCEPTION 'retain on a SUBSCRIBE topic was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        UPDATE mqtt_provider_message_topics SET message_expiry_seconds = 60
        WHERE provider_id = v_av AND direction = 'SUBSCRIBE' AND message_code = 'TIM';
        RAISE EXCEPTION 'message expiry on a SUBSCRIBE topic was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    -- QoS applies to both directions.
    UPDATE mqtt_provider_message_topics SET qos = 2
    WHERE provider_id = v_av AND direction = 'SUBSCRIBE' AND message_code = 'TIM';

    BEGIN
        UPDATE mqtt_providers SET mqtt_version = 'V4' WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'Unknown mqtt_version was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        UPDATE mqtt_providers SET mqtt_version = 'V5' WHERE provider_key = 'etx';
        RAISE EXCEPTION 'ETX was allowed to be V5';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        UPDATE mqtt_providers SET mqtt_version = NULL WHERE provider_key = 'nmi';
        RAISE EXCEPTION 'NULL mqtt_version was accepted';
    EXCEPTION WHEN not_null_violation THEN
        NULL;
    END;
END;
$$;

-- A re-run keeps the settings written above.
\ir ../011_add_mqtt_publish_settings.sql
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM mqtt_provider_message_topics m JOIN mqtt_providers p ON p.id = m.provider_id
        WHERE p.provider_key = 'av' AND m.direction = 'PUBLISH' AND m.message_code = 'TIM'
            AND m.qos = 1 AND m.retain AND m.message_expiry_seconds = 3600
    ) THEN
        RAISE EXCEPTION 'Re-run changed the retained TIM topic';
    END IF;
END;
$$;

\echo '011_add_mqtt_publish_settings_test: OK'
