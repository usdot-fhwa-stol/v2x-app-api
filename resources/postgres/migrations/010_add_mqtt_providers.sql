-- Migration 010: MQTT provider configuration (ETX, NMI, AV)
--
-- Stores the MQTT providers the mobile app pulls at runtime from the
-- /prd/v3/providers endpoints: connection settings, ACL topic templates and
-- topic variables, the message-to-topic mapping, the REST proxy allowlist, and
-- encrypted credentials per role. Also adds a J2735 messageId reference table.
--
-- Idempotent: safe to re-run. Seed rows never overwrite admin edits.
-- Secrets are never seeded; they are entered through the admin API and stored
-- AES-256-GCM encrypted by the application.
BEGIN;

CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$ language 'plpgsql';

-- 1) Providers --------------------------------------------------------------
CREATE TABLE IF NOT EXISTS mqtt_providers (
    id BIGSERIAL PRIMARY KEY,
    provider_key VARCHAR(64) NOT NULL UNIQUE,
    display_name VARCHAR(255) NOT NULL,
    provider_type VARCHAR(32) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    -- STATIC: host/port below; ETX_CONNECTION: app uses POST /prd/v2/connection
    connection_source VARCHAR(32) NOT NULL DEFAULT 'STATIC',
    mqtt_host VARCHAR(255),
    mqtt_protocol VARCHAR(8),
    mqtt_port INTEGER,
    tls_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    -- NONE means anonymous
    mqtt_auth_type VARCHAR(32) NOT NULL DEFAULT 'NONE',
    payload_format VARCHAR(64) NOT NULL,
    rest_base_url VARCHAR(1024),
    rest_auth_type VARCHAR(32),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT chk_mqtt_providers_provider_key CHECK (provider_key ~ '^[a-z0-9-]+$'),
    CONSTRAINT chk_mqtt_providers_display_name CHECK (LENGTH(TRIM(display_name)) > 0),
    CONSTRAINT chk_mqtt_providers_mqtt_protocol CHECK (mqtt_protocol IS NULL OR mqtt_protocol IN ('tcp', 'ssl', 'ws', 'wss')),
    CONSTRAINT chk_mqtt_providers_mqtt_port CHECK (mqtt_port IS NULL OR mqtt_port BETWEEN 1 AND 65535),
    -- UNSIGNED_UPER (AV), IEEE1609_2_SIGNED_UPER (NMI), GEO_ROUTED_PROTO_UNSIGNED_UPER (ETX)
    CONSTRAINT chk_mqtt_providers_mqtt_auth_type CHECK (mqtt_auth_type IN ('NONE', 'USERNAME_PASSWORD', 'CLIENT_CERT')),
    CONSTRAINT chk_mqtt_providers_payload_format CHECK (payload_format IN ('UNSIGNED_UPER', 'IEEE1609_2_SIGNED_UPER', 'GEO_ROUTED_PROTO_UNSIGNED_UPER')),
    -- An enabled STATIC provider must say where to connect.
    CONSTRAINT chk_mqtt_providers_static_connection CHECK (
        connection_source <> 'STATIC' OR enabled = FALSE
        OR (mqtt_host IS NOT NULL AND mqtt_protocol IS NOT NULL AND mqtt_port IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_mqtt_providers_active_enabled ON mqtt_providers(is_active, enabled);

-- Earlier drafts of this migration named CLIENT_CERT ETX_CERT, and used NULL
-- instead of NONE for anonymous.
UPDATE mqtt_providers SET mqtt_auth_type = 'CLIENT_CERT' WHERE mqtt_auth_type = 'ETX_CERT';
UPDATE mqtt_providers SET mqtt_auth_type = 'NONE' WHERE mqtt_auth_type IS NULL;
ALTER TABLE mqtt_providers
    ALTER COLUMN mqtt_auth_type SET DEFAULT 'NONE',
    ALTER COLUMN mqtt_auth_type SET NOT NULL;
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_mqtt_providers_mqtt_auth_type') THEN
        ALTER TABLE mqtt_providers ADD CONSTRAINT chk_mqtt_providers_mqtt_auth_type
            CHECK (mqtt_auth_type IN ('NONE', 'USERNAME_PASSWORD', 'CLIENT_CERT'));
    END IF;
END $$;

CREATE OR REPLACE TRIGGER update_mqtt_providers_updated_at
    BEFORE UPDATE ON mqtt_providers
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- REST proxy allowlist: named endpoints relative to rest_base_url that the app
-- can call through /prd/v3/providers/{key}/rest/{name}. None are seeded; they
-- are configured from the provider's API spec.
CREATE TABLE IF NOT EXISTS mqtt_provider_rest_endpoints (
    provider_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    path VARCHAR(1024) NOT NULL,
    -- comma-separated HTTP methods the proxy forwards
    allowed_methods VARCHAR(64) NOT NULL DEFAULT 'GET',
    -- comma-separated USER/DEPOSITOR/ADMIN; NULL allows every role
    roles VARCHAR(255),
    PRIMARY KEY (provider_id, name),
    CONSTRAINT fk_mqtt_provider_rest_endpoints_provider_id FOREIGN KEY (provider_id)
        REFERENCES mqtt_providers(id) ON DELETE CASCADE,
    CONSTRAINT chk_mqtt_provider_rest_endpoints_name CHECK (name ~ '^[a-z0-9-]+$'),
    CONSTRAINT chk_mqtt_provider_rest_endpoints_path CHECK (path LIKE '/%'),
    CONSTRAINT chk_mqtt_provider_rest_endpoints_methods CHECK (
        allowed_methods ~ '^(GET|HEAD|POST|PUT|PATCH|DELETE)(,(GET|HEAD|POST|PUT|PATCH|DELETE))*$'
    ),
    CONSTRAINT chk_mqtt_provider_rest_endpoints_roles CHECK (roles IS NULL OR roles ~ '^(USER|DEPOSITOR|ADMIN)(,(USER|DEPOSITOR|ADMIN))*$')
);

-- 2) ACL rules ----------------------------------------------------------------
-- Topic templates use ETX syntax plus '@', a whole level that the app expands
-- to the '/'-delimited geohash path (see TopicTemplateValidator).
CREATE TABLE IF NOT EXISTS mqtt_provider_acl_rules (
    id BIGSERIAL PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    name VARCHAR(255) NOT NULL,
    subscribe_limit INTEGER,
    publish_rate_limit INTEGER,
    geohash_symbol VARCHAR(8) NOT NULL DEFAULT '@',
    geohash_levels INTEGER NOT NULL DEFAULT 7,
    publish_precision INTEGER NOT NULL DEFAULT 7,
    subscribe_precision INTEGER NOT NULL DEFAULT 7,
    -- rings of neighbour cells around the current cell; 1 = 3x3 grid
    subscribe_grid_radius INTEGER NOT NULL DEFAULT 1,
    -- comma-separated USER/DEPOSITOR/ADMIN; NULL applies to every role
    roles VARCHAR(255),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT uk_mqtt_provider_acl_rules_provider_name UNIQUE (provider_id, name),
    CONSTRAINT fk_mqtt_provider_acl_rules_provider_id FOREIGN KEY (provider_id)
        REFERENCES mqtt_providers(id) ON DELETE CASCADE,
    CONSTRAINT chk_mqtt_provider_acl_rules_name CHECK (LENGTH(TRIM(name)) > 0),
    CONSTRAINT chk_mqtt_provider_acl_rules_roles CHECK (roles IS NULL OR roles ~ '^(USER|DEPOSITOR|ADMIN)(,(USER|DEPOSITOR|ADMIN))*$'),
    CONSTRAINT chk_mqtt_provider_acl_rules_limits CHECK (
        (subscribe_limit IS NULL OR subscribe_limit > 0)
        AND (publish_rate_limit IS NULL OR publish_rate_limit > 0)
    ),
    CONSTRAINT chk_mqtt_provider_acl_rules_geohash CHECK (
        geohash_levels BETWEEN 1 AND 12
        AND publish_precision BETWEEN 1 AND geohash_levels
        AND subscribe_precision BETWEEN 1 AND geohash_levels
        AND subscribe_grid_radius BETWEEN 0 AND 2
    )
);

CREATE INDEX IF NOT EXISTS idx_mqtt_provider_acl_rules_provider_id ON mqtt_provider_acl_rules(provider_id);

CREATE OR REPLACE TRIGGER update_mqtt_provider_acl_rules_updated_at
    BEFORE UPDATE ON mqtt_provider_acl_rules
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

CREATE TABLE IF NOT EXISTS mqtt_provider_acl_publish_topics (
    rule_id BIGINT NOT NULL,
    topic_order INTEGER NOT NULL,
    topic VARCHAR(1024) NOT NULL,
    PRIMARY KEY (rule_id, topic_order),
    CONSTRAINT fk_mqtt_provider_acl_publish_topics_rule_id FOREIGN KEY (rule_id)
        REFERENCES mqtt_provider_acl_rules(id) ON DELETE CASCADE,
    CONSTRAINT chk_mqtt_provider_acl_publish_topics_topic CHECK (LENGTH(TRIM(topic)) > 0)
);

CREATE TABLE IF NOT EXISTS mqtt_provider_acl_subscribe_topics (
    rule_id BIGINT NOT NULL,
    topic_order INTEGER NOT NULL,
    topic VARCHAR(1024) NOT NULL,
    PRIMARY KEY (rule_id, topic_order),
    CONSTRAINT fk_mqtt_provider_acl_subscribe_topics_rule_id FOREIGN KEY (rule_id)
        REFERENCES mqtt_provider_acl_rules(id) ON DELETE CASCADE,
    CONSTRAINT chk_mqtt_provider_acl_subscribe_topics_topic CHECK (LENGTH(TRIM(topic)) > 0)
);

-- Per-provider values for {name} topic variables in the templates above, as an
-- ordered list (for example av / subscribeAgency / [DDOT, Raven]). Several
-- values become '|' alternatives. Rows here override the API's env/yml
-- defaults (mqtt.topic-variables.*, e.g. AV_PUBLISH_AGENCIES and
-- AV_SUBSCRIBE_AGENCIES); none are seeded.
CREATE TABLE IF NOT EXISTS mqtt_provider_topic_variables (
    provider_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    value_order INTEGER NOT NULL,
    value VARCHAR(255) NOT NULL,
    PRIMARY KEY (provider_id, name, value_order),
    CONSTRAINT uk_mqtt_provider_topic_variables_value UNIQUE (provider_id, name, value),
    CONSTRAINT fk_mqtt_provider_topic_variables_provider_id FOREIGN KEY (provider_id)
        REFERENCES mqtt_providers(id) ON DELETE CASCADE,
    CONSTRAINT chk_mqtt_provider_topic_variables_value_order CHECK (value_order >= 0),
    CONSTRAINT chk_mqtt_provider_topic_variables_name CHECK (name ~ '^[A-Za-z][A-Za-z0-9_]*$'),
    -- one literal topic level: no separators, wildcards, alternatives or braces
    CONSTRAINT chk_mqtt_provider_topic_variables_value CHECK (
        LENGTH(TRIM(value)) > 0 AND value = TRIM(value) AND value !~ '[/+#*|{}@]'
    )
);

-- 3) Credentials (one set per provider and role) -----------------------------
-- The API picks the caller's set in the order ADMIN -> DEPOSITOR -> USER.
-- MQTT credentials are returned to the app; REST credentials are used only by
-- the server-side REST proxy and never leave the server.
-- *_enc columns hold v{keyVersion}:base64(iv || ciphertext || tag)
CREATE TABLE IF NOT EXISTS mqtt_provider_credentials (
    id BIGSERIAL PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    credential_role VARCHAR(16) NOT NULL,
    mqtt_username VARCHAR(255),
    mqtt_password_enc TEXT,
    rest_username VARCHAR(255),
    rest_client_id VARCHAR(255),
    rest_secret_enc TEXT,
    rest_api_key_header VARCHAR(255),
    rest_token_url VARCHAR(1024),
    rest_scope VARCHAR(1024),
    key_version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT uk_mqtt_provider_credentials_provider_role UNIQUE (provider_id, credential_role),
    CONSTRAINT fk_mqtt_provider_credentials_provider_id FOREIGN KEY (provider_id)
        REFERENCES mqtt_providers(id) ON DELETE CASCADE,
    CONSTRAINT chk_mqtt_provider_credentials_role CHECK (credential_role IN ('USER', 'DEPOSITOR', 'ADMIN'))
);

CREATE OR REPLACE TRIGGER update_mqtt_provider_credentials_updated_at
    BEFORE UPDATE ON mqtt_provider_credentials
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- 4) J2735 messageId reference --------------------------------------------------
-- Every current J2735 (2024) DSRCmsgID, 18-50, so topic templates can use any
-- message type (for example TIM 31 or RTCM 28). The deprecated "-D" IDs (0-17)
-- and test messages (240-255) are left out. asn1_name is the DSRCmsgID name in
-- jpo-asn-pojos (DSRCmsgID.named). Kept separate from message_types, which is
-- the FK domain for deposit msg_type.
CREATE TABLE IF NOT EXISTS j2735_message_ids (
    code VARCHAR(16) PRIMARY KEY,
    message_id INTEGER NOT NULL UNIQUE,
    asn1_name VARCHAR(64) NOT NULL UNIQUE,
    description TEXT,
    CONSTRAINT chk_j2735_message_ids_code CHECK (code ~ '^[A-Z][A-Z0-9]*$'),
    CONSTRAINT chk_j2735_message_ids_message_id CHECK (message_id BETWEEN 0 AND 32767),
    CONSTRAINT chk_j2735_message_ids_asn1_name CHECK (asn1_name ~ '^[a-z][A-Za-z0-9]*$')
);

INSERT INTO j2735_message_ids (code, message_id, asn1_name, description) VALUES
    ('MAP', 18, 'mapData', 'MAP Data'),
    ('SPAT', 19, 'signalPhaseAndTimingMessage', 'Signal Phase and Timing'),
    ('BSM', 20, 'basicSafetyMessage', 'Basic Safety Message'),
    ('CSR', 21, 'commonSafetyRequest', 'Common Safety Request'),
    ('EVA', 22, 'emergencyVehicleAlert', 'Emergency Vehicle Alert'),
    ('ICA', 23, 'intersectionCollision', 'Intersection Collision Alert'),
    ('NMEA', 24, 'nmeaCorrections', 'NMEA Corrections'),
    ('PDM', 25, 'probeDataManagement', 'Probe Data Management'),
    ('PVD', 26, 'probeVehicleData', 'Probe Vehicle Data'),
    ('RSA', 27, 'roadSideAlert', 'Road Side Alert'),
    ('RTCM', 28, 'rtcmCorrections', 'RTCM Corrections'),
    ('SRM', 29, 'signalRequestMessage', 'Signal Request Message'),
    ('SSM', 30, 'signalStatusMessage', 'Signal Status Message'),
    ('TIM', 31, 'travelerInformation', 'Traveler Information Message'),
    ('PSM', 32, 'personalSafetyMessage', 'Personal Safety Message'),
    ('RSM', 33, 'roadSafetyMessage', 'Road Safety Message'),
    ('RWM', 34, 'roadWeatherMessage', 'Road Weather Message'),
    ('PDCM', 35, 'probeDataConfigMessage', 'Probe Data Config Message'),
    ('PDRM', 36, 'probeDataReportMessage', 'Probe Data Report Message'),
    ('TAM', 37, 'tollAdvertisementMessage', 'Toll Advertisement Message'),
    ('TUM', 38, 'tollUsageMessage', 'Toll Usage Message'),
    ('TUMACK', 39, 'tollUsageAckMessage', 'Toll Usage Acknowledgement Message'),
    ('CCM', 40, 'cooperativeControlMessage', 'Cooperative Control Message'),
    ('SDSM', 41, 'sensorDataSharingMessage', 'Sensor Data Sharing Message'),
    ('MSCM', 42, 'maneuverSharingAndCoordinatingMessage', 'Maneuver Sharing and Coordinating Message'),
    ('RGA', 43, 'roadGeometryAndAttributes', 'Road Geometry and Attributes'),
    ('PSM2', 44, 'personalSafetyMessage2', 'Personal Safety Message 2'),
    ('TSPAT', 45, 'trafficSignalPhaseAndTiming', 'Traffic Signal Phase and Timing'),
    ('SCPR', 46, 'signalControlAndPrioritizationRequest', 'Signal Control and Prioritization Request'),
    ('SCPS', 47, 'signalControlAndPrioritizationStatus', 'Signal Control and Prioritization Status'),
    ('RUCCM', 48, 'roadUserChargingConfigMessage', 'Road User Charging Config Message'),
    ('RUCRM', 49, 'roadUserChargingReportMessage', 'Road User Charging Report Message'),
    ('TLSM', 50, 'trafficLightStatusMessage', 'Traffic Light Status Message')
ON CONFLICT (code) DO NOTHING;

-- Message-to-topic mapping: which topic the app publishes or subscribes to for
-- each J2735 message type, and how the payload is written. ACL rules say what
-- the broker allows; these rows say where each message goes. Topics use the
-- same template syntax as the ACL rules and must be covered by them (checked
-- by the admin API). payload_format NULL means the provider's payload_format.
-- payload_encoding: BINARY = raw bytes, HEX = the bytes as a hex string.
CREATE TABLE IF NOT EXISTS mqtt_provider_message_topics (
    id BIGSERIAL PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    direction VARCHAR(16) NOT NULL,
    message_code VARCHAR(16) NOT NULL,
    topic VARCHAR(1024) NOT NULL,
    payload_format VARCHAR(64),
    payload_encoding VARCHAR(16) NOT NULL DEFAULT 'BINARY',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    CONSTRAINT uk_mqtt_provider_message_topics_message UNIQUE (provider_id, direction, message_code),
    CONSTRAINT fk_mqtt_provider_message_topics_provider_id FOREIGN KEY (provider_id)
        REFERENCES mqtt_providers(id) ON DELETE CASCADE,
    CONSTRAINT fk_mqtt_provider_message_topics_message_code FOREIGN KEY (message_code)
        REFERENCES j2735_message_ids(code),
    CONSTRAINT chk_mqtt_provider_message_topics_direction CHECK (direction IN ('PUBLISH', 'SUBSCRIBE')),
    CONSTRAINT chk_mqtt_provider_message_topics_topic CHECK (LENGTH(TRIM(topic)) > 0),
    CONSTRAINT chk_mqtt_provider_message_topics_payload_format CHECK (
        payload_format IS NULL OR payload_format IN ('UNSIGNED_UPER', 'IEEE1609_2_SIGNED_UPER', 'GEO_ROUTED_PROTO_UNSIGNED_UPER')
    ),
    CONSTRAINT chk_mqtt_provider_message_topics_payload_encoding CHECK (payload_encoding IN ('BINARY', 'HEX'))
);

CREATE OR REPLACE TRIGGER update_mqtt_provider_message_topics_updated_at
    BEFORE UPDATE ON mqtt_provider_message_topics
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- 5) Seed providers, their default ACL rules and message topics -----------------
-- Child rows are inserted only when the provider row is created by this run, so
-- re-running never resurrects rules or topics an admin has changed. ETX gets no
-- message topics yet (its ACL comes from Thingspace).
DO $$
DECLARE
    v_provider_id BIGINT;
    v_rule_id BIGINT;
BEGIN
    INSERT INTO mqtt_providers (provider_key, display_name, provider_type, enabled,
            connection_source, mqtt_auth_type, payload_format, created_by, updated_by)
    VALUES ('etx', 'ETX', 'ETX', TRUE,
            'ETX_CONNECTION', 'CLIENT_CERT', 'GEO_ROUTED_PROTO_UNSIGNED_UPER', 'migration-010', 'migration-010')
    ON CONFLICT (provider_key) DO NOTHING;
    -- ETX ACL rules come from ETX itself (GET /prd/v2/acl-rules); nothing to seed.

    -- NMI: v1/g32/{geohash}/{messageId}. Subscribe TIM|SPAT|MAP|SDSM over a
    -- 3x3 grid = 4 x 9 = 36 subscriptions.
    INSERT INTO mqtt_providers (provider_key, display_name, provider_type, enabled,
            connection_source, mqtt_host, mqtt_protocol, mqtt_port, tls_enabled,
            mqtt_auth_type, payload_format, created_by, updated_by)
    VALUES ('nmi', 'OmniTrust National Mobility Interchange', 'NMI', TRUE,
            'STATIC', 'mqtt.us.mobilityinterchange.com', 'tcp', 1883, FALSE,
            'NONE', 'IEEE1609_2_SIGNED_UPER', 'migration-010', 'migration-010')
    ON CONFLICT (provider_key) DO NOTHING
    RETURNING id INTO v_provider_id;

    IF v_provider_id IS NOT NULL THEN
        INSERT INTO mqtt_provider_acl_rules (provider_id, name, subscribe_limit, publish_rate_limit,
                created_by, updated_by)
        VALUES (v_provider_id, 'nmi.mobile.default', 36, 10, 'migration-010', 'migration-010')
        RETURNING id INTO v_rule_id;

        INSERT INTO mqtt_provider_acl_publish_topics (rule_id, topic_order, topic) VALUES
            (v_rule_id, 0, 'v1/g32/@/20|32');
        INSERT INTO mqtt_provider_acl_subscribe_topics (rule_id, topic_order, topic) VALUES
            (v_rule_id, 0, 'v1/g32/@/31|19|18|41');

        INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic,
                created_by, updated_by) VALUES
            (v_provider_id, 'PUBLISH', 'BSM', 'v1/g32/@/20', 'migration-010', 'migration-010'),
            (v_provider_id, 'PUBLISH', 'PSM', 'v1/g32/@/32', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'TIM', 'v1/g32/@/31', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'SPAT', 'v1/g32/@/19', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'MAP', 'v1/g32/@/18', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'SDSM', 'v1/g32/@/41', 'migration-010', 'migration-010');
    END IF;

    -- AV: publish {MSG}/unsigned/J2735/{agency}/{geohash}; subscribe
    -- {MSG}/unsigned/J2735/{agency}/+, where + is the sender's ID level (AV's
    -- topics end in one ID level, e.g. MAP/unsigned/J2735/DDOT/2062). TIM has
    -- no agency level and uses the geohash. Publish and subscribe agencies are
    -- separate variables resolved by the API (AV_PUBLISH_AGENCIES default DDOT,
    -- AV_SUBSCRIBE_AGENCIES default DDOT,Raven). Subscribe: 5 topics x 2
    -- agencies + TIM over a 3x3 grid = 19 subscriptions; the limit is 99, AV's
    -- broker limit. Seeded disabled with no REST endpoints or REST auth type;
    -- an admin configures those from AV's API spec, enters credentials, then
    -- enables it.
    v_provider_id := NULL;
    INSERT INTO mqtt_providers (provider_key, display_name, provider_type, enabled,
            connection_source, mqtt_host, mqtt_protocol, mqtt_port, tls_enabled, mqtt_auth_type,
            payload_format, created_by, updated_by)
    VALUES ('av', 'AV', 'AV', FALSE,
            'STATIC', 'v2x.aitoms.net', 'tcp', 1883, FALSE, 'USERNAME_PASSWORD',
            'UNSIGNED_UPER', 'migration-010', 'migration-010')
    ON CONFLICT (provider_key) DO NOTHING
    RETURNING id INTO v_provider_id;

    IF v_provider_id IS NOT NULL THEN
        INSERT INTO mqtt_provider_acl_rules (provider_id, name, subscribe_limit, publish_rate_limit,
                created_by, updated_by)
        VALUES (v_provider_id, 'av.mobile.default', 99, 10, 'migration-010', 'migration-010')
        RETURNING id INTO v_rule_id;

        INSERT INTO mqtt_provider_acl_publish_topics (rule_id, topic_order, topic) VALUES
            (v_rule_id, 0, 'PSM/unsigned/J2735/{publishAgency}/@'),
            (v_rule_id, 1, 'BSM/unsigned/J2735/{publishAgency}/@');
        INSERT INTO mqtt_provider_acl_subscribe_topics (rule_id, topic_order, topic) VALUES
            (v_rule_id, 0, 'PSM/unsigned/J2735/{subscribeAgency}/+'),
            (v_rule_id, 1, 'BSM/unsigned/J2735/{subscribeAgency}/+'),
            (v_rule_id, 2, 'SDSM/unsigned/J2735/{subscribeAgency}/+'),
            (v_rule_id, 3, 'SPAT/unsigned/J2735/{subscribeAgency}/+'),
            (v_rule_id, 4, 'MAP/unsigned/J2735/{subscribeAgency}/+'),
            (v_rule_id, 5, 'TIM/unsigned/J2735/@');

        -- Every AV payload starts as raw UPER bytes; an admin switches a message
        -- to HEX with PUT /prd/v3/admin/providers/av/message-topics/{direction}/{type}.
        INSERT INTO mqtt_provider_message_topics (provider_id, direction, message_code, topic,
                created_by, updated_by) VALUES
            (v_provider_id, 'PUBLISH', 'PSM', 'PSM/unsigned/J2735/{publishAgency}/@', 'migration-010', 'migration-010'),
            (v_provider_id, 'PUBLISH', 'BSM', 'BSM/unsigned/J2735/{publishAgency}/@', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'PSM', 'PSM/unsigned/J2735/{subscribeAgency}/+', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'BSM', 'BSM/unsigned/J2735/{subscribeAgency}/+', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'SDSM', 'SDSM/unsigned/J2735/{subscribeAgency}/+', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'SPAT', 'SPAT/unsigned/J2735/{subscribeAgency}/+', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'MAP', 'MAP/unsigned/J2735/{subscribeAgency}/+', 'migration-010', 'migration-010'),
            (v_provider_id, 'SUBSCRIBE', 'TIM', 'TIM/unsigned/J2735/@', 'migration-010', 'migration-010');
    END IF;
END;
$$;

COMMIT;
