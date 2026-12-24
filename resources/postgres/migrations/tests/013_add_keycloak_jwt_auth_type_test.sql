\set ON_ERROR_STOP on

-- Run against a throwaway database: migrations 010 and 013 create and change
-- real tables and commit their own transactions.
--   createdb keycloak_jwt_test
--   psql -X -v ON_ERROR_STOP=1 --dbname=keycloak_jwt_test \
--     -f resources/postgres/migrations/tests/013_add_keycloak_jwt_auth_type_test.sql
--   dropdb keycloak_jwt_test

\ir ../010_add_mqtt_providers.sql
ALTER TABLE mqtt_providers ADD CONSTRAINT mqtt_providers_mqtt_auth_type_check
    CHECK (mqtt_auth_type IN ('NONE', 'USERNAME_PASSWORD', 'CLIENT_CERT'));
\ir ../013_add_keycloak_jwt_auth_type.sql
UPDATE mqtt_providers SET mqtt_auth_type = 'KEYCLOAK_JWT' WHERE provider_key = 'av';

-- Re-running 010 or 013 keeps the new value.
\ir ../010_add_mqtt_providers.sql
\ir ../013_add_keycloak_jwt_auth_type.sql
DO $$
BEGIN
    IF (SELECT mqtt_auth_type FROM mqtt_providers WHERE provider_key = 'av') <> 'KEYCLOAK_JWT' THEN
        RAISE EXCEPTION 'KEYCLOAK_JWT was not kept';
    END IF;
    IF (SELECT COUNT(*) FROM pg_constraint WHERE conrelid = 'mqtt_providers'::regclass
            AND pg_get_constraintdef(oid) LIKE '%mqtt_auth_type%CLIENT_CERT%') <> 1 THEN
        RAISE EXCEPTION 'Expected one mqtt_auth_type constraint';
    END IF;
    BEGIN
        UPDATE mqtt_providers SET mqtt_auth_type = 'PASSWORD' WHERE provider_key = 'av';
        RAISE EXCEPTION 'Unknown mqtt_auth_type was accepted';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;
END;
$$;

\echo '013_add_keycloak_jwt_auth_type_test: OK'
