-- Migration 013: KEYCLOAK_JWT auth type for MQTT providers
--
-- Lets mqtt_providers.mqtt_auth_type be KEYCLOAK_JWT, for a broker that accepts
-- the token from POST /prd/v3/broker/token as the MQTT password (V2X-MB). No
-- provider is added or changed.
--
-- Idempotent: safe to re-run.
BEGIN;

ALTER TABLE mqtt_providers
    DROP CONSTRAINT IF EXISTS chk_mqtt_providers_mqtt_auth_type,
    -- The name Hibernate uses if it created the table (ddl-auto=update)
    DROP CONSTRAINT IF EXISTS mqtt_providers_mqtt_auth_type_check,
    ADD CONSTRAINT chk_mqtt_providers_mqtt_auth_type
        CHECK (mqtt_auth_type IN ('NONE', 'USERNAME_PASSWORD', 'CLIENT_CERT', 'KEYCLOAK_JWT'));

COMMIT;
