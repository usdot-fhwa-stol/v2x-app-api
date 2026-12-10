-- Migration 011: MQTT version per provider, and QoS, retain and message expiry
-- per message topic.
--
-- jpo-mec-deposit reads these from /prd/v3/providers and
-- /prd/v3/providers/{key}/message-topics instead of its MQTT_V5_PROVIDERS and
-- MQTT_QOS settings, so AV TIMs can be published as retained MQTT 5 messages.
--
-- - mqtt_providers.mqtt_version: V3_1_1 (default) or V5.
-- - mqtt_provider_message_topics.qos: 0-2, default 0.
-- - mqtt_provider_message_topics.retain: default false; PUBLISH rows only.
-- - mqtt_provider_message_topics.message_expiry_seconds: NULL (none) or > 0;
--   PUBLISH rows only. MQTT 5 only; the API requires a V5 provider for retain.
--
-- AV is switched to V5 only if an admin hasn't changed its row since 010.
--
-- Idempotent: safe to re-run.
BEGIN;

ALTER TABLE mqtt_providers
    ADD COLUMN IF NOT EXISTS mqtt_version VARCHAR(8) NOT NULL DEFAULT 'V3_1_1';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_mqtt_providers_mqtt_version') THEN
        ALTER TABLE mqtt_providers ADD CONSTRAINT chk_mqtt_providers_mqtt_version
            CHECK (mqtt_version IN ('V3_1_1', 'V5'));
    END IF;
END $$;

-- ETX brokers are MQTT 3.1.1.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_mqtt_providers_etx_mqtt_version') THEN
        ALTER TABLE mqtt_providers ADD CONSTRAINT chk_mqtt_providers_etx_mqtt_version
            CHECK (connection_source <> 'ETX_CONNECTION' OR mqtt_version = 'V3_1_1');
    END IF;
END $$;

ALTER TABLE mqtt_provider_message_topics
    ADD COLUMN IF NOT EXISTS qos SMALLINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS retain BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS message_expiry_seconds INTEGER;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_mqtt_provider_message_topics_qos') THEN
        ALTER TABLE mqtt_provider_message_topics ADD CONSTRAINT chk_mqtt_provider_message_topics_qos
            CHECK (qos BETWEEN 0 AND 2);
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_mqtt_provider_message_topics_retain') THEN
        ALTER TABLE mqtt_provider_message_topics ADD CONSTRAINT chk_mqtt_provider_message_topics_retain
            CHECK (retain = FALSE OR direction = 'PUBLISH');
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_mqtt_provider_message_topics_message_expiry') THEN
        ALTER TABLE mqtt_provider_message_topics ADD CONSTRAINT chk_mqtt_provider_message_topics_message_expiry
            CHECK (message_expiry_seconds IS NULL OR (message_expiry_seconds > 0 AND direction = 'PUBLISH'));
    END IF;
END $$;

-- AV's broker is MQTT 5. updated_by is left as is, so a re-run still matches
-- and init-db.sql seeds the same row.
UPDATE mqtt_providers SET mqtt_version = 'V5'
WHERE provider_key = 'av' AND updated_by = 'migration-010' AND mqtt_version <> 'V5';

COMMIT;
