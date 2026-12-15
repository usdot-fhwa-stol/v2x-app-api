-- Database initialization script for the v2x-app API
-- This script sets up the PostgreSQL database for both Keycloak and the v2x-app API

-- Create the keycloak schema for Keycloak tables
CREATE SCHEMA IF NOT EXISTS keycloak;

-- Grant permissions to the application user
GRANT ALL PRIVILEGES ON SCHEMA keycloak TO admin_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA keycloak TO admin_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA keycloak TO admin_user;

-- Grant permissions for future tables in the keycloak schema
ALTER DEFAULT PRIVILEGES IN SCHEMA keycloak GRANT ALL ON TABLES TO admin_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA keycloak GRANT ALL ON SEQUENCES TO admin_user;

-- Grant permissions for the public schema (for error_logs table)
GRANT ALL PRIVILEGES ON SCHEMA public TO admin_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA public TO admin_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public TO admin_user;

-- Grant permissions for future tables in the public schema
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO admin_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON SEQUENCES TO admin_user;

-- Create the error_logs table with simplified schema (no user_id or session_id)
CREATE TABLE IF NOT EXISTS error_logs (
    id BIGSERIAL PRIMARY KEY,
    timestamp TIMESTAMP NOT NULL,
    error_type VARCHAR NOT NULL,
    error_message VARCHAR(1000) NOT NULL,
    stack_trace TEXT,
    request_path VARCHAR,
    request_method VARCHAR,
    request_body TEXT,
    user_agent VARCHAR,
    client_ip VARCHAR,
    severity VARCHAR NOT NULL
);

-- Create indexes for better performance on error_logs table
CREATE INDEX IF NOT EXISTS idx_error_logs_timestamp ON error_logs(timestamp);
CREATE INDEX IF NOT EXISTS idx_error_logs_severity ON error_logs(severity);
CREATE INDEX IF NOT EXISTS idx_error_logs_error_type ON error_logs(error_type);
CREATE INDEX IF NOT EXISTS idx_error_logs_request_path ON error_logs(request_path);

-- Create the registration_logs table for tracking ETX registrations
CREATE TABLE IF NOT EXISTS registration_logs (
    id BIGSERIAL PRIMARY KEY,
    device_id VARCHAR(255) NOT NULL,
    client_type VARCHAR(50) NOT NULL,
    client_subtype VARCHAR(50) NOT NULL,
    vendor_id VARCHAR(255) NOT NULL,
    requested_by VARCHAR(255) NOT NULL,
    registration_count INTEGER NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    unregister_at TIMESTAMP,
    last_connected TIMESTAMP
);

-- Create indexes for better performance on registration_logs table
CREATE INDEX IF NOT EXISTS idx_registration_logs_device_id ON registration_logs(device_id);
CREATE INDEX IF NOT EXISTS idx_registration_logs_vendor_id ON registration_logs(vendor_id);
CREATE INDEX IF NOT EXISTS idx_registration_logs_requested_by ON registration_logs(requested_by);
CREATE INDEX IF NOT EXISTS idx_registration_logs_client_type ON registration_logs(client_type);
CREATE INDEX IF NOT EXISTS idx_registration_logs_is_active ON registration_logs(is_active);
CREATE INDEX IF NOT EXISTS idx_registration_logs_created_at ON registration_logs(created_at);
CREATE INDEX IF NOT EXISTS idx_registration_logs_expires_at ON registration_logs(expires_at);
CREATE INDEX IF NOT EXISTS idx_registration_logs_last_connected ON registration_logs(last_connected);

-- Create composite indexes for common queries
CREATE INDEX IF NOT EXISTS idx_registration_logs_user_active ON registration_logs(requested_by, is_active);
CREATE INDEX IF NOT EXISTS idx_registration_logs_vendor_active ON registration_logs(vendor_id, is_active);
CREATE INDEX IF NOT EXISTS idx_registration_logs_vendor_type_active ON registration_logs(vendor_id, client_type, is_active);
CREATE INDEX IF NOT EXISTS idx_registration_logs_user_last_connected ON registration_logs(requested_by, last_connected, is_active);
CREATE INDEX IF NOT EXISTS idx_registration_logs_vendor_last_connected ON registration_logs(vendor_id, last_connected, is_active);

-- Create the vendor_limits table for vendor-wide registration limits
CREATE TABLE IF NOT EXISTS vendor_limits (
    id BIGSERIAL PRIMARY KEY,
    vendor_id VARCHAR(255) NOT NULL UNIQUE,
    max_registrations INTEGER NOT NULL DEFAULT 50,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    -- Ensure vendor_id is not null and has reasonable constraints
    CONSTRAINT chk_vendor_limits_vendor_id CHECK (vendor_id IS NOT NULL AND LENGTH(TRIM(vendor_id)) > 0),
    CONSTRAINT chk_vendor_limits_max_registrations CHECK (max_registrations > 0)
);

-- Create indexes for vendor_limits table
CREATE INDEX IF NOT EXISTS idx_vendor_limits_vendor_id ON vendor_limits(vendor_id);
CREATE INDEX IF NOT EXISTS idx_vendor_limits_is_active ON vendor_limits(is_active);

-- Create the user_limits table for configurable user restrictions
CREATE TABLE IF NOT EXISTS user_limits (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(255) NOT NULL,
    vendor_id VARCHAR(255) NOT NULL,
    max_registrations INTEGER NOT NULL DEFAULT 5,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    -- Ensure unique combination of username and vendor_id
    CONSTRAINT uk_user_limits_username_vendor UNIQUE (username, vendor_id),
    -- Foreign key constraint to ensure vendor exists in vendor_limits
    CONSTRAINT fk_user_limits_vendor_id FOREIGN KEY (vendor_id) 
        REFERENCES vendor_limits(vendor_id) ON DELETE CASCADE
);

-- Create indexes for user_limits table
CREATE INDEX IF NOT EXISTS idx_user_limits_username ON user_limits(username);
CREATE INDEX IF NOT EXISTS idx_user_limits_vendor_id ON user_limits(vendor_id);
CREATE INDEX IF NOT EXISTS idx_user_limits_is_active ON user_limits(is_active);
CREATE INDEX IF NOT EXISTS idx_user_limits_username_vendor ON user_limits(username, vendor_id);
CREATE INDEX IF NOT EXISTS idx_user_limits_user_vendor_active ON user_limits(username, vendor_id, is_active);

-- Add trigger function for updating timestamps
CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$ language 'plpgsql';

-- Add triggers for automatic timestamp updates
CREATE TRIGGER update_vendor_limits_updated_at 
    BEFORE UPDATE ON vendor_limits 
    FOR EACH ROW 
    EXECUTE FUNCTION update_updated_at_column();

CREATE TRIGGER update_user_limits_updated_at 
    BEFORE UPDATE ON user_limits 
    FOR EACH ROW 
    EXECUTE FUNCTION update_updated_at_column();

-- Create the geofence_deployments table for V2X message deployments
CREATE TABLE IF NOT EXISTS geofence_deployments (
    id BIGSERIAL PRIMARY KEY,
    geofence_id VARCHAR(255) NOT NULL UNIQUE,
    geojson JSONB NOT NULL,
    msg_type TEXT NOT NULL,
    hex_payload TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deployed_by VARCHAR(255) NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    expires_at TIMESTAMP,
    -- Constraints
    CONSTRAINT chk_geofence_deployments_geofence_id CHECK (geofence_id IS NOT NULL AND LENGTH(TRIM(geofence_id)) > 0),
    CONSTRAINT chk_geofence_deployments_geojson CHECK (geojson IS NOT NULL),
    CONSTRAINT chk_geofence_deployments_hex_payload CHECK (hex_payload IS NOT NULL AND LENGTH(TRIM(hex_payload)) > 0),
    CONSTRAINT chk_geofence_deployments_deployed_by CHECK (deployed_by IS NOT NULL AND LENGTH(TRIM(deployed_by)) > 0)
);

-- Lookup table for allowed V2X message types
CREATE TABLE IF NOT EXISTS message_types (
    code TEXT PRIMARY KEY,
    description TEXT,
    asn_class TEXT UNIQUE
);

-- Seed allowed message types
INSERT INTO message_types (code, description, asn_class) VALUES
    ('TIM', 'Traveler Information Message', 'us.dot.its.jpo.asn.j2735.r2024.TravelerInformation.TravelerInformationMessageFrame'),
    ('MAP', 'MAP Message', 'us.dot.its.jpo.asn.j2735.r2024.MapData.MapDataMessageFrame')
ON CONFLICT (code) DO NOTHING;

-- Create the geofence_geohashes table for storing individual geohashes with references to geofence deployments
CREATE TABLE IF NOT EXISTS geofence_geohashes (
    id BIGSERIAL PRIMARY KEY,
    geofence_deployment_id BIGINT NOT NULL,
    geohash VARCHAR(255) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- Constraints
    CONSTRAINT chk_geofence_geohashes_geohash CHECK (geohash IS NOT NULL AND LENGTH(TRIM(geohash)) > 0),
    -- Foreign key constraint to ensure deployment exists
    CONSTRAINT fk_geofence_geohashes_deployment_id FOREIGN KEY (geofence_deployment_id) 
        REFERENCES geofence_deployments(id) ON DELETE CASCADE,
    -- Ensure unique combination of deployment and geohash
    CONSTRAINT uk_geofence_geohashes_deployment_geohash UNIQUE (geofence_deployment_id, geohash)
);

-- Create indexes for geofence_geohashes table
CREATE INDEX IF NOT EXISTS idx_geofence_geohashes_geofence_deployment_id ON geofence_geohashes(geofence_deployment_id);
CREATE INDEX IF NOT EXISTS idx_geofence_geohashes_geohash ON geofence_geohashes(geohash);

-- Create indexes for geofence_deployments table
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_geofence_id ON geofence_deployments(geofence_id);
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_deployed_by ON geofence_deployments(deployed_by);
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_is_active ON geofence_deployments(is_active);
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_created_at ON geofence_deployments(created_at);
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_expires_at ON geofence_deployments(expires_at);
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_msg_type ON geofence_deployments(msg_type);

-- Create GIN index for JSONB column for efficient geospatial queries
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_geojson ON geofence_deployments USING GIN (geojson);

-- Create composite indexes for common queries
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_user_active ON geofence_deployments(deployed_by, is_active);
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_expires_active ON geofence_deployments(expires_at, is_active);

-- Add trigger to automatically update updated_at timestamp for geofence_deployments
CREATE TRIGGER update_geofence_deployments_updated_at 
    BEFORE UPDATE ON geofence_deployments 
    FOR EACH ROW 
    EXECUTE FUNCTION update_updated_at_column();

-- Add function to deactivate a geofence deployment
CREATE OR REPLACE FUNCTION deactivate_geofence_deployment(
    p_geofence_id VARCHAR(255)
) RETURNS BOOLEAN AS $$
DECLARE
    v_updated_rows INTEGER;
BEGIN
    -- Update the geofence deployment to set is_active = false
    UPDATE geofence_deployments 
    SET is_active = FALSE, updated_at = CURRENT_TIMESTAMP
    WHERE geofence_id = p_geofence_id AND is_active = TRUE;
    
    -- Get the number of updated rows
    GET DIAGNOSTICS v_updated_rows = ROW_COUNT;
    
    -- Return true if a row was updated, false otherwise
    RETURN v_updated_rows > 0;
END;
$$ LANGUAGE plpgsql;

-- Add function to get geofence deployments by geohash
CREATE OR REPLACE FUNCTION get_geofence_deployments_by_geohash(p_geohash VARCHAR(255))
RETURNS TABLE (
    geofence_id VARCHAR(255),
    geojson JSONB,
    hex_payload TEXT,
    created_at TIMESTAMP,
    deployed_by VARCHAR(255),
    is_active BOOLEAN
) AS $$
BEGIN
    RETURN QUERY
    SELECT 
        gd.geofence_id, gd.geojson, gd.hex_payload, 
        gd.created_at, gd.deployed_by, gd.is_active
    FROM geofence_deployments gd
    INNER JOIN geofence_geohashes gg ON gd.id = gg.geofence_deployment_id
    WHERE gg.geohash = p_geohash;
END;
$$ LANGUAGE plpgsql;

-- Add function to get all geohashes for a geofence deployment
CREATE OR REPLACE FUNCTION get_geofence_geohashes(
    p_geofence_id VARCHAR(255)
) RETURNS TABLE (
    geohash VARCHAR(255)
) AS $$
BEGIN
    RETURN QUERY
    SELECT gg.geohash
    FROM geofence_geohashes gg
    INNER JOIN geofence_deployments gd ON gg.geofence_deployment_id = gd.id
    WHERE gd.geofence_id = p_geofence_id;
END;
$$ LANGUAGE plpgsql;

-- Create the paths table for storing GeoJSON-like path data
CREATE TABLE IF NOT EXISTS paths (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    type VARCHAR(50) NOT NULL DEFAULT 'Feature',
    geometry_type VARCHAR(50) NOT NULL DEFAULT 'LineString',
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    updated_by VARCHAR(255),
    -- Constraints
    CONSTRAINT chk_paths_name CHECK (name IS NOT NULL AND LENGTH(TRIM(name)) > 0),
    CONSTRAINT chk_paths_type CHECK (type IS NOT NULL AND LENGTH(TRIM(type)) > 0),
    CONSTRAINT chk_paths_geometry_type CHECK (geometry_type IS NOT NULL AND LENGTH(TRIM(geometry_type)) > 0)
);

-- Create the path_coordinates table for storing coordinate data
CREATE TABLE IF NOT EXISTS path_coordinates (
    id BIGSERIAL PRIMARY KEY,
    path_id BIGINT NOT NULL,
    coordinate VARCHAR(255) NOT NULL,
    -- Foreign key constraint to ensure path exists
    CONSTRAINT fk_path_coordinates_path_id FOREIGN KEY (path_id) 
        REFERENCES paths(id) ON DELETE CASCADE,
    -- Ensure coordinate is not null and has reasonable format
    CONSTRAINT chk_path_coordinates_coordinate CHECK (coordinate IS NOT NULL AND LENGTH(TRIM(coordinate)) > 0)
);

-- Create the path_timestamps table for storing timestamp data
CREATE TABLE IF NOT EXISTS path_timestamps (
    id BIGSERIAL PRIMARY KEY,
    path_id BIGINT NOT NULL,
    timestamp BIGINT NOT NULL,
    -- Foreign key constraint to ensure path exists
    CONSTRAINT fk_path_timestamps_path_id FOREIGN KEY (path_id) 
        REFERENCES paths(id) ON DELETE CASCADE,
    -- Ensure timestamp is not null and non-negative
    CONSTRAINT chk_path_timestamps_timestamp CHECK (timestamp IS NOT NULL AND timestamp >= 0)
);

-- Create indexes for paths table
CREATE INDEX IF NOT EXISTS idx_paths_name ON paths(name);
CREATE INDEX IF NOT EXISTS idx_paths_is_active ON paths(is_active);
CREATE INDEX IF NOT EXISTS idx_paths_created_at ON paths(created_at);
CREATE INDEX IF NOT EXISTS idx_paths_created_by ON paths(created_by);
CREATE INDEX IF NOT EXISTS idx_paths_updated_by ON paths(updated_by);

-- Create indexes for path_coordinates table
CREATE INDEX IF NOT EXISTS idx_path_coordinates_path_id ON path_coordinates(path_id);

-- Create indexes for path_timestamps table
CREATE INDEX IF NOT EXISTS idx_path_timestamps_path_id ON path_timestamps(path_id);

-- Create composite indexes for common queries
CREATE INDEX IF NOT EXISTS idx_paths_name_active ON paths(name, is_active);
CREATE INDEX IF NOT EXISTS idx_paths_created_by_active ON paths(created_by, is_active);

-- Add trigger to automatically update updated_at timestamp for paths
CREATE TRIGGER update_paths_updated_at 
    BEFORE UPDATE ON paths 
    FOR EACH ROW 
    EXECUTE FUNCTION update_updated_at_column();

-- Verify the setup
SELECT current_database(), current_user;
SELECT schema_name FROM information_schema.schemata WHERE schema_name IN ('public', 'keycloak');

-- -----------------------------------------------------------------------------
-- Active geohash lookup helpers for collision avoidance during deployment
-- -----------------------------------------------------------------------------

-- View of currently active geohashes (joins deployments and filters active/valid window)
CREATE OR REPLACE VIEW active_geofence_geohashes AS
SELECT DISTINCT gg.geohash
FROM geofence_geohashes gg
JOIN geofence_deployments gd ON gg.geofence_deployment_id = gd.id
WHERE gd.is_active = TRUE
  AND (gd.expires_at IS NULL OR gd.expires_at > CURRENT_TIMESTAMP);

-- Function: return all active geohashes
CREATE OR REPLACE FUNCTION get_active_geohashes()
RETURNS TABLE (geohash VARCHAR)
LANGUAGE sql
AS $$
    SELECT geohash FROM active_geofence_geohashes;
$$;

-- Function: check if a specific geohash is active
CREATE OR REPLACE FUNCTION is_geohash_active(p_geohash VARCHAR)
RETURNS BOOLEAN
LANGUAGE sql
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM geofence_geohashes gg
        JOIN geofence_deployments gd ON gg.geofence_deployment_id = gd.id
        WHERE gg.geohash = p_geohash
          AND gd.is_active = TRUE
          AND (gd.expires_at IS NULL OR gd.expires_at > CURRENT_TIMESTAMP)
    );
$$;

-- Function: return active geohashes matching a given prefix (e.g., level prefix)
CREATE OR REPLACE FUNCTION get_active_geohashes_by_prefix(p_prefix VARCHAR)
RETURNS TABLE (geohash VARCHAR)
LANGUAGE sql
AS $$
    SELECT gg.geohash
    FROM geofence_geohashes gg
    JOIN geofence_deployments gd ON gg.geofence_deployment_id = gd.id
    WHERE gg.geohash LIKE (p_prefix || '%')
      AND gd.is_active = TRUE
      AND (gd.expires_at IS NULL OR gd.expires_at > CURRENT_TIMESTAMP)
    GROUP BY gg.geohash;
$$;

-- Function: return active geohashes intersecting a provided list
CREATE OR REPLACE FUNCTION get_active_geohashes_for_list(p_geohashes VARCHAR[])
RETURNS TABLE (geohash VARCHAR)
LANGUAGE sql
AS $$
    SELECT gg.geohash
    FROM geofence_geohashes gg
    JOIN geofence_deployments gd ON gg.geofence_deployment_id = gd.id
    WHERE gg.geohash = ANY(p_geohashes)
      AND gd.is_active = TRUE
      AND (gd.expires_at IS NULL OR gd.expires_at > CURRENT_TIMESTAMP)
    GROUP BY gg.geohash;
$$;

-- Helpful indexes (some already exist); ensure optimal filtering
-- geofence_geohashes(geohash) exists (idx_geofence_geohashes_geohash)
-- geofence_deployments(is_active) exists (idx_geofence_deployments_is_active)
-- geofence_deployments(expires_at) exists (idx_geofence_deployments_expires_at)
-- Optional: composite to speed active filtering with join
CREATE INDEX IF NOT EXISTS idx_geofence_deployments_active_expires
    ON geofence_deployments(is_active, expires_at);

-- Function to send notifications on table updates
CREATE OR REPLACE FUNCTION notify_table_update()
RETURNS TRIGGER AS $$
BEGIN
    -- Send notification with table name and operation type
    PERFORM pg_notify('table_updates', TG_TABLE_NAME || ':' || TG_OP);
    RETURN COALESCE(NEW, OLD);
END;
$$ LANGUAGE plpgsql;

-- Drop existing triggers if they exist
DROP TRIGGER IF EXISTS geofence_deployments_notify ON geofence_deployments;
DROP TRIGGER IF EXISTS geofence_geohashes_notify ON geofence_geohashes;

-- Create triggers for geofence_deployments table
-- This will notify when deployments are inserted, updated, or deleted
-- Especially important for is_active status changes
CREATE TRIGGER geofence_deployments_notify
    AFTER INSERT OR UPDATE OR DELETE ON geofence_deployments
    FOR EACH ROW
    EXECUTE FUNCTION notify_table_update();

-- Create triggers for geofence_geohashes table  
-- This will notify when geohash associations change
CREATE TRIGGER geofence_geohashes_notify
    AFTER INSERT OR UPDATE OR DELETE ON geofence_geohashes
    FOR EACH ROW
    EXECUTE FUNCTION notify_table_update();

-- ============================================================================
-- MQTT provider configuration (same as migrations/010_add_mqtt_providers.sql
-- and 011_add_mqtt_publish_settings.sql)
-- ============================================================================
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
    -- MQTT protocol version the server-side publisher uses (migration 011)
    mqtt_version VARCHAR(8) NOT NULL DEFAULT 'V3_1_1',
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
    ),
    CONSTRAINT chk_mqtt_providers_mqtt_version CHECK (mqtt_version IN ('V3_1_1', 'V5')),
    -- ETX brokers are MQTT 3.1.1.
    CONSTRAINT chk_mqtt_providers_etx_mqtt_version CHECK (connection_source <> 'ETX_CONNECTION' OR mqtt_version = 'V3_1_1')
);

CREATE INDEX IF NOT EXISTS idx_mqtt_providers_active_enabled ON mqtt_providers(is_active, enabled);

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
    -- Publish settings (migration 011). retain and message_expiry_seconds
    -- apply to PUBLISH rows only; NULL expiry means none.
    qos SMALLINT NOT NULL DEFAULT 0,
    retain BOOLEAN NOT NULL DEFAULT FALSE,
    message_expiry_seconds INTEGER,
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
    CONSTRAINT chk_mqtt_provider_message_topics_payload_encoding CHECK (payload_encoding IN ('BINARY', 'HEX')),
    CONSTRAINT chk_mqtt_provider_message_topics_qos CHECK (qos BETWEEN 0 AND 2),
    CONSTRAINT chk_mqtt_provider_message_topics_retain CHECK (retain = FALSE OR direction = 'PUBLISH'),
    CONSTRAINT chk_mqtt_provider_message_topics_message_expiry CHECK (
        message_expiry_seconds IS NULL OR (message_expiry_seconds > 0 AND direction = 'PUBLISH')
    )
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
            payload_format, mqtt_version, created_by, updated_by)
    VALUES ('av', 'AV', 'AV', FALSE,
            'STATIC', 'v2x.aitoms.net', 'tcp', 1883, FALSE, 'USERNAME_PASSWORD',
            'UNSIGNED_UPER', 'V5', 'migration-010', 'migration-010')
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

-- ============================================================================
-- MQTT broker configuration (same as migrations/012_add_mqtt_broker.sql)
-- ============================================================================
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
