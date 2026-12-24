# V2X App API

A Spring Boot REST API that acts as an intermediary between mobile applications and the Verizon MEC (Multi-Access Edge Computing) API. The application provides authentication, ETX client registration, V2X message deposit, and J2735 message decoding services.

## Overview

The V2X App API facilitates:
- **Authentication**: Keycloak-based OAuth2/OIDC authentication with role-based access control
- **ETX Registration**: Client registration and connection management for the ETX MQTT Broker
- **V2X Message Deposit**: Deployment of V2X messages (TIM, MAP, etc.) with geospatial geofencing
- **J2735 Decoding**: Conversion of ASN.1 encoded V2X messages between UPER (binary) and XER/JSON formats
- **Path Management**: GeoJSON path data management
- **TIM Configuration**: Traveler Information Message configuration and metadata

## Architecture

The repository consists of five main services:

1. **v2x-app-api** (Port 8080): Spring Boot REST API
   - Java 22 with Foreign Function & Memory API for native J2735 codec integration
   - PostgreSQL for persistence (registration logs, geofence deployments, limits)
   - OAuth2 Resource Server with Keycloak integration

2. **keycloak** (Port 8084): Authentication service
   - OAuth2/OIDC provider
   - User and role management

3. **postgres** (Port 5432): Database
   - Stores registration logs, geofence deployments, vendor/user registration limits
   - `LISTEN/NOTIFY` on `table_updates` for geofence cache invalidation (used by kafka-producer)

4. **kafka-producer**: Sidecar Spring Boot service ([`kafka-producer/`](kafka-producer/))
   - Java 23; reads active geofence payloads from PostgreSQL and publishes `GeoHashRoutedMsg` protobuf to Kafka at 1 Hz
   - Reacts to Postgres `table_updates` notifications; see [`kafka-producer/README.md`](kafka-producer/README.md)

5. **mqtt-broker** (Ports 1883, 8883): Vehicle-to-Everything Message Broker (V2X-MB) ([`mqtt-broker/`](mqtt-broker/README.md))
   - Go, built on Mochi MQTT; MQTT 3.1, 3.1.1 and 5 over TCP, TLS and WebSocket
   - Login with Keycloak tokens, role-based ACL rules, retained messages with per-topic expiry
   - Configuration in Postgres, managed through `/prd/v3/admin/broker/**`; reloads on `mqtt_broker_config` notifications

## Prerequisites

- **Java 22+** (required for FFM API)
- **Docker & Docker Compose** (for containerized deployment)
- **PostgreSQL 17** (if running database separately)
- **Native Library**: `libasnapplication.so` (Linux) or `asnapplication.dll` (Windows)
  - Located in `j2735-ffm-java/lib/`
  - For local development, copy to `/usr/lib/` (Linux) or system PATH (Windows)

## Check an Existing Keycloak Deployment

Check whether the realm still publishes either RSA key exposed by F-01 / CWE-321:

```bash
python3 scripts/check_keycloak_deployment.py --keycloak-url http://localhost:8084
```

Use a reachable Keycloak base URL and `--realm` for a custom realm. This read-only
check exits `1` when a known exposed key is found, `0` when both are absent from
public JWKS, and `2` when the check cannot complete. It does not assess AES/HMAC
secrets or API cached keys. See the [deployment audit and recovery guide](docs/DEPLOYMENT_GUIDE.md#audit-an-existing-deployment)
for result meanings and the full recovery procedure.

## Configuration

### Environment Setup

1. Copy the sample environment file:
   ```bash
   cp sample.env .env
   ```

2. Configure required variables in `.env`:

   **Docker Configuration:**
   - `DOCKER_HOST_IP`: Docker host IP address (used for service URLs)
   - `COMPOSE_PROFILES`: Docker Compose profiles to use (default: `all`). Available profiles: `postgres`, `keycloak`, `v2x-app-api`, `kafka-producer`, `mqtt-broker`, `mqtt-broker-ui`, `all`
   - `RESTART_POLICY`: Docker container restart policy (default: `"no"`). See [Docker documentation](https://docs.docker.com/engine/containers/start-containers-automatically/) for options.

   **Keycloak Configuration:**
   - `KEYCLOAK_ENDPOINT`: Keycloak URL used for token requests, JWKS fetching, and issuer validation (Compose sample default: `http://keycloak:8080`). For host/IDE runs, use `http://localhost:8084`; for external or HTTPS deployments, use a URL reachable from the API and its clients.
   - `KEYCLOAK_REALM`: Realm name (default: `v2x-app`)
   - `KEYCLOAK_CLIENT_NAME`: Client ID (default: `v2x-app-api`)
   - `KEYCLOAK_CLIENT_SECRET`: Client secret (generate a secure 32-character string)
   - `KEYCLOAK_BROKER_CLIENT_SECRET`: Secret of the `v2x-mb` client, which the API uses to issue V2X-MB broker tokens (generate a different 32-character string; when blank, `POST /prd/v3/broker/token` returns 503). An existing realm also needs the [setup script](docs/DEPLOYMENT_GUIDE.md#add-the-v2x-mb-client-to-an-existing-realm)
   - `KEYCLOAK_ADMIN`: Keycloak admin username (default: `admin`)
   - `KEYCLOAK_ADMIN_PASSWORD`: Keycloak admin password

   **ETX Configuration:**
   - `ETX_ENABLED`: Enable ETX integration (default: `true`)
   - `ETX_ENDPOINT`: ETX API endpoint (default: `https://imp.thingspace.verizon.com`)
   - `ETX_VENDOR_ID`: Vendor ID for registrations
   - `ETX_VENDOR_USERNAME`: ETX vendor username
   - `ETX_VENDOR_PASSWORD`: ETX vendor password
   - `ETX_DEPOSITOR_VENDOR_ID`: Separate vendor ID for depositor role (defaults to `ETX_VENDOR_ID`)
   - `GEOFENCE_CLEANUP_ENABLED`: Enable periodic cleanup of inactive TIM geofences (default: `false`)
   - `GEOFENCE_CLEANUP_INTERVAL`: Cleanup interval duration (default: `5m`). Supports duration formats like `5m`, `30s`, `1h`, or ISO-8601 format like `PT5M`.

   **Thingspace Configuration:**
   - `THINGSPACE_ENABLED`: Enable Thingspace integration (default: `true`)
   - `THINGSPACE_KEY`: Thingspace API key
   - `THINGSPACE_SECRET`: Thingspace API secret
   - `THINGSPACE_ENDPOINT`: Thingspace endpoint (default: `https://thingspace.verizon.com`)
   - `THINGSPACE_SESSION_TOKEN_LIFESPAN`: Session token lifespan duration (default: `10m`). Supports duration formats like `10m`, `30s`, `1h`, or ISO-8601 format like `PT10M`.
   - `TOKEN_PERIODIC_REGENERATION`: Enable periodic token regeneration to prevent expiration (default: `true`)

   **Database Configuration:**
   - `POSTGRES_DB`: Database name (default: `v2x_app_db`)
   - `POSTGRES_USER`: Database user (default: `admin_user`)
   - `POSTGRES_PASSWORD`: Database password
   - `SPRING_DATASOURCE_USERNAME`: Spring DataSource username (defaults to `POSTGRES_USER`)
   - `SPRING_DATASOURCE_PASSWORD`: Spring DataSource password (defaults to `POSTGRES_PASSWORD`)

   **Registration Limits:**
   - `ETX_VENDOR_REGISTRATION_LIMIT`: Max registrations per vendor (default: `50`)
   - `ETX_VENDOR_USER_REGISTRATION_LIMIT`: Max registrations per user (default: `5`)
   - `ETX_DEPOSITOR_VENDOR_REGISTRATION_LIMIT`: Max registrations for depositor vendor (default: `10`)
   - `ETX_DEPOSITOR_VENDOR_USER_REGISTRATION_LIMIT`: Max registrations per depositor user (default: `3`)
   - `ACL_RULES_SUBSCRIBE_FILTER_ENABLED`: Narrow the ACL subscribe topics returned to devices (default: `false`). When enabled, only `j2735_gr|j2735` GeoRelevance topics (excluding `Small`) and, optionally, the Private topic are returned. Topics are only narrowed from what Thingspace returns, never added, and rules without existing subscribe permissions are left unchanged.
   - `ACL_RULES_GEORELEVANCE_SUBSCRIBE_MESSAGE_TYPES`: Comma-separated GeoRelevance message types to keep (default: `BSM,SPAT,MAP,TIM`). Wildcard-vendor topics (e.g. SPAT/MAP) are kept with their `*` vendor.
   - `ACL_RULES_GEORELEVANCE_SUBSCRIBE_INCLUDE_VENDORS`: Keep all vendors listed in the ACL instead of only `Public` (default: `false`).
   - `ACL_RULES_PRIVATE_SUBSCRIBE_ENABLED`: Keep the `vzimp/1/Private/...` subscribe topic (default: `false`).

   **Geofence Configuration:**
   - `GEOFENCE_OFFSET_METERS`: Geofence offset in meters (default: `50.0`). For path-based TIMs this is applied as a lateral (width) buffer in addition to lane width; every path end also gets a full-width square cap reaching `lane width + GEOFENCE_OFFSET_METERS` past the end vertex.
   - `GEOFENCE_PATH_LENGTH_OFFSET_METERS`: Extra meters to extend the first and last open (path-based) TIM regions along the path (default: `0.0`). Middle regions are not length-extended, so adjacent TIM segments do not overlap. The extension is a triangular wedge added beyond the square cap, so an extended end reaches `lane width + GEOFENCE_OFFSET_METERS + GEOFENCE_PATH_LENGTH_OFFSET_METERS` past the end vertex. The square-cap corridor is never reduced. Closed-path and circle TIMs are unaffected.
   - `GEOFENCE_PATH_EXTENSION_TIP_WIDTH_METERS`: Lateral width in meters at the outer tip of those triangular extensions (default: `0.0`, pointed triangle). Set to `2 × (lane width + GEOFENCE_OFFSET_METERS)` for a full-width rectangular extension.
   - `DEFAULT_LANE_WIDTH_CM`: Default lane width in centimeters (default: `1500.0`)
   - `GEOFENCE_GEOHASH_PRECISION`: Geohash precision for geofence generation (default: `7`). This determines the spatial resolution of geohash-based geofences. See [Geohash precision documentation](https://en.wikipedia.org/wiki/Geohash#Digits_and_precision_in_km) for details on how precision affects geographic area coverage.
   - `GEOFENCE_GEOHASH_POLYGON_ANALYSIS_PARALLELISM`: Maximum shared CPU workers for scanning disconnected polygon components (default: `4`, capped at the processors visible to the JVM). Set to `1` for sequential analysis. Candidate budgets are always reserved before workers start.
   - `GEOFENCE_LIMITS_MAX_GEOHASHES`: Maximum number of geohashes allowed per geofence deployment (default: `500`). Exceeding this limit returns `413 GEOFENCE_TOO_LARGE`.
   - `GEOFENCE_LIMITS_MAX_CANDIDATE_CELLS`: Maximum number of precision-level cells the API will inspect while covering one deployment region (default: `100000`). Regions whose geohash-aligned bounding envelopes exceed this work budget are rejected with `413 GEOFENCE_TOO_LARGE` before cell enumeration.
   - `GEOFENCE_LIMITS_MIN_GEOHASHES`: Minimum geohashes for small polygons (default: `4`)
   - `GEOFENCE_LIMITS_REPRESENTATIVE_FILTER_THRESHOLD`: Intersecting-cell count at which 3×3 representative thinning begins (default: `20`). Deployments with this many geohashes or fewer keep every intersecting cell. Larger deployments are thinned to one representative per 3×3 block. Set to `0` to always thin.
   - `GEOFENCE_LIMITS_OVERRIDE_GEOHASH_THRESHOLD`: Maximum 3×3-representative geohashes an override geofence may cover (default: `50`). If the override exceeds this count, the partner API generates a geofence from the TIM/MAP message and deploys over that region instead. Applies to both `ETX_CONFIGURATION_API` and `GEOFENCE_MQTT` deposit modes. Set to `0` to always generate from the message. When MQTT keeps the override, it persists every intersecting geohash cell rather than thinning to those 3×3 representatives. MQTT deposits and previews also fall back to message-derived geometry if this full cell set exceeds `GEOFENCE_LIMITS_MAX_GEOHASHES`.
   - `GEOFENCE_LIMITS_ALLOW_OVERLAPPING_GEOHASHES`: When true, multiple TIMs/MAPs may share geohashes (default: `true`)
   - `GEOFENCE_CLEANUP_ENABLED`: Enable periodic cleanup of inactive TIM geofences (default: `false`)
   - `GEOFENCE_CLEANUP_INTERVAL`: Cleanup interval duration (default: `5m`). Supports duration formats like `5m`, `30s`, `1h`, or ISO-8601 format like `PT5M`.
   - `GEOFENCE_EXPIRATION_CLEANUP_ENABLED`: Enable cleanup of expired geofences (default: `true`)
   - `GEOFENCE_EXPIRATION_CLEANUP_INTERVAL`: Expiration cleanup interval duration (default: `5m`). Supports duration formats like `5m`, `30s`, `1h`, or ISO-8601 format like `PT5M`.
   - `GEOFENCE_EXPIRATION_GRACE_PERIOD`: Grace period for geofence expiration (default: `2h`). Supports duration formats like `2h`, `30m`, `1d`, or ISO-8601 format like `PT2H`, `PT30M`, `P1D`.

   **Deployment Mode:**
   - `DEPOSIT_MODE`: Deployment mode for TIM messages (default: `ETX_CONFIGURATION_API`). Options: `ETX_CONFIGURATION_API` (use ETX Configuration API for deployments) or `GEOFENCE_MQTT` (store in database for MQTT broker distribution)

   **TIM Configuration:**
   - `TIM_CONFIG_FILE_PATH`: Path to TIM configuration file (default: `/tim_config_files/tim-config.json`). Use full system path if debugging in IDE, otherwise use relative path to the project root.
   - `TIM_ICONS_DIRECTORY`: Directory path for TIM icons (default: `/tim_config_files/tim-icons`)

   **Secret Configuration:**
   - `ISS_SCMS_TOKEN`: ISS SCMS token
   - `S3_ACCESS_KEY`: AWS S3 access key
   - `S3_SECRET_KEY`: AWS S3 secret key
   - `S3_BUCKET_NAME`: AWS S3 bucket name
   - `S3_REGION`: AWS S3 region
   - `S3_DESTINATION`: AWS S3 destination path
   - `MAPBOX_ACCESS_TOKEN`: Mapbox access token
   - `NOAA_GEOMAG_API_TOKEN`: NOAA Geomagnetic API token

   **MQTT Provider Configuration** (see [AV enablement runbook](docs/AV_ENABLEMENT_RUNBOOK.md)):
   - `PROVIDER_CREDENTIALS_ENCRYPTION_KEY`: Base64 AES-256 key that encrypts provider credentials at rest. Generate with `openssl rand -base64 32` and keep it out of version control. Without it the API still starts, but the credential endpoints and the REST proxy return `503`.
   - `PROVIDER_CREDENTIALS_KEY_VERSION`: Version stored with each encrypted value (default: `1`). Bump it when you change the key, then re-enter the credentials.
   - `AV_PUBLISH_AGENCIES`: Comma-separated agencies the app publishes AV messages under (default: `DDOT`). Fills `{publishAgency}` in AV topics.
   - `AV_SUBSCRIBE_AGENCIES`: Comma-separated agencies the app subscribes to (default: `DDOT,Raven`). Fills `{subscribeAgency}`; several values become `DDOT|Raven`. Values set through the admin API take precedence over both agency variables.
   - `PROVIDER_REST_PROXY_TIMEOUT`: Upstream timeout for the provider REST proxy (default: `30s`); a slower response returns `504`.

   **V2X-MB Configuration** (see [`mqtt-broker/README.md`](mqtt-broker/README.md) for all broker settings):
   - `MQTT_BROKER_ADMIN_TOKEN`: Shared secret between the API and the broker's internal admin API. Generate with `openssl rand -hex 32`. Without it the broker's runtime endpoints (`/prd/v3/admin/broker/status`, `metrics`, `clients`, `retained-messages`, `reload`) return `503`; configuration endpoints still work.
   - `MQTT_BROKER_ADMIN_URL`: The broker's internal admin API (default: `http://mqtt-broker:8081`).
   - `MQTT_BROKER_JWT_ISSUER`, `MQTT_BROKER_JWKS_URL`: Where the broker's tokens come from. Derived from `KEYCLOAK_ENDPOINT` and `KEYCLOAK_REALM`; set them only if that is wrong.
   - `MQTT_BROKER_TLS_CERT_FILE`, `MQTT_BROKER_TLS_KEY_FILE`: Server certificate and key inside the broker container (mount them from `MQTT_BROKER_CERTS_DIR`, default `./resources/mqtt-broker/certs`); they turn on the TLS listener on port 8883.

   **Logging Configuration:**
   - `KC_LOGGING_LEVEL`: Keycloak logging level (default: `"WARN"`). Options: `"ALL"`, `"FATAL"`, `"OFF"`, `"TRACE"`, `"WARN"`
   - `API_LOGGING_LEVEL`: API logging level (default: `INFO`). Options: `"TRACE"`, `"DEBUG"`, `"INFO"`, `"SUCCESS"`, `"WARNING"`, `"ERROR"`, `"CRITICAL"`

   **Let's Encrypt / nginx-proxy** ([`docker-compose-lets-encrypt.yml`](docker-compose-lets-encrypt.yml)):
   - `LETSENCRYPT_EMAIL`: Contact email for Let's Encrypt (required)
   - `KC_DOMAIN`: Public hostname for Keycloak (e.g. `auth.example.com`)
   - `V2X_API_DOMAIN`: Public hostname for the API (e.g. `api.example.com`)
   - `KEYCLOAK_ENDPOINT`: Set to `https://${KC_DOMAIN}` when using the HTTPS overlay
   - `RESTART_POLICY`: Restart policy for all services; nginx-proxy/acme-companion default to `always` in the overlay if unset

   **Kafka Producer Configuration** ([`kafka-producer/`](kafka-producer/)):
   - `KAFKA_PRODUCER_SPRING_PROFILES_ACTIVE`: Spring profile for the kafka-producer service (default: `default`). Use `local` for local Kafka overrides, or `confluent` for Confluent Cloud SASL_SSL.
   - `KAFKA_BOOTSTRAP_SERVERS`: Kafka broker list (default: `localhost:9092`). Must be reachable from the kafka-producer container when using Docker.
   - `POSTGRES_HOST`: Postgres hostname for the kafka-producer JDBC URL in Docker Compose (default: `postgres`).
   - `CONFLUENT_KEY` / `CONFLUENT_SECRET`: Confluent Cloud API key and secret (required when profile is `confluent`).
   - Reuses `POSTGRES_DB`, `POSTGRES_USER`, and `POSTGRES_PASSWORD` from the database configuration above.

### Docker Compose Profiles

Control which services start using profiles:
- `postgres`: PostgreSQL only
- `keycloak`: Keycloak + PostgreSQL
- `v2x-app-api`: API (needs `postgres`)
- `kafka-producer`: Kafka producer sidecar (needs `postgres`, and external or host-reachable Kafka)
- `mqtt-broker`: V2X-MB (needs `postgres`; clients can log in once `keycloak` runs)
- `mqtt-broker-ui`: V2X-MB Admin UI (needs `v2x-app-api`)
- `all`: All services except the Admin UI (default)

Compose reports an undefined service when a profile that needs `postgres` is used without it.

Example:
```bash
COMPOSE_PROFILES=postgres,v2x-app-api docker compose up
```

## Building and Running

### Docker Compose (Recommended)

Build and start all services:
```bash
docker compose up --build -d
```

View logs:
```bash
docker compose logs -f v2x-app-api
docker compose logs -f kafka-producer
```

Start only the kafka-producer sidecar (with Postgres):
```bash
COMPOSE_PROFILES=postgres,kafka-producer docker compose up -d
```

Stop services:
```bash
docker compose down
```

### HTTPS with Let's Encrypt (Production)

Use a **dual compose file** setup:

| File | Role |
|------|------|
| [`docker-compose.yml`](docker-compose.yml) | Base stack: publishes app ports on the host for local dev (`8080`, `8084`, …) |
| [`docker-compose-lets-encrypt.yml`](docker-compose-lets-encrypt.yml) | Overlay: adds nginx-proxy + acme-companion; **overrides** `keycloak` and `v2x-app-api` to drop host port bindings and set `VIRTUAL_HOST` / `LETSENCRYPT_*` env vars |

Compose merges the second file into the first. Service overrides use `ports: !reset []` so published ports from the base file are removed, then `expose` keeps containers reachable only on `v2x-api-network` for nginx-proxy.

**Prerequisites:**
- DNS `A`/`AAAA` records for `KC_DOMAIN` and `V2X_API_DOMAIN` pointing at the server
- Ports `80` and `443` reachable from the internet (Let's Encrypt HTTP-01 challenge)
- `LETSENCRYPT_EMAIL`, `KC_DOMAIN`, and `V2X_API_DOMAIN` set in `.env` (see [`sample.env`](sample.env))

**First-time setup** (creates runtime directories ignored by git):

```bash
mkdir -p certs vhost.d html logs/nginx
cp sample.env .env
# Set KC_DOMAIN, V2X_API_DOMAIN, LETSENCRYPT_EMAIL, and KEYCLOAK_ENDPOINT=https://<KC_DOMAIN>
```

**Local dev** (direct ports, no TLS):

```bash
docker compose up -d
```

**Production with TLS**:

```bash
docker compose -f docker-compose.yml -f docker-compose-lets-encrypt.yml up -d
```

The overlay adds `nginx-proxy` and `letsencrypt`, and patches `keycloak` / `v2x-app-api` with proxy hostname env vars from your sample — without duplicating the full service definitions from the base file.

View proxy / certificate logs:

```bash
docker compose -f docker-compose.yml -f docker-compose-lets-encrypt.yml logs -f nginx-proxy letsencrypt
```

### Local Development

1. **Setup Native Library** (Linux/WSL):
   ```bash
   sudo cp ./j2735-ffm-java/lib/libasnapplication.so /usr/lib/
   ```

2. **Start PostgreSQL and Keycloak**:
   Set `KEYCLOAK_ENDPOINT=http://localhost:8084` in `.env` before starting Keycloak
   when running the API on the host/IDE. The sample's `keycloak` hostname resolves
   only inside the Compose network. Recreate Keycloak if switching endpoint URLs.

   ```bash
   COMPOSE_PROFILES=keycloak docker compose up -d
   ```

3. **Run the Application**:
   ```bash
   cd v2x-app-api
   ./gradlew bootRun
   ```

   Or use VS Code launch configuration: "Java V2X App API"

4. **Access the API**:
   - API: [http://localhost:8080](http://localhost:8080)
   - Swagger UI: [http://localhost:8080/swagger-ui.html](`http://localhost:8080/swagger-ui.html`)
   - API Docs: [http://localhost:8080/api-docs](http://localhost:8080/api-docs)
   - Keycloak: [http://localhost:8084](http://localhost:8084)

## API Endpoints

### Authentication
- `POST /auth/token` - Obtain JWT access token (no auth required)

### Registration
- `POST /prd/v2/registration` - Register ETX client
- `GET /prd/v2/registration` - List registrations
- `GET /prd/v2/registration/{id}` - Get registration details
- `PUT /prd/v2/registration/{id}` - Update registration
- `DELETE /prd/v2/registration/{id}` - Delete registration
- `POST /prd/v2/registration/{id}/connection` - Create connection
- `GET /prd/v2/registration/{id}/connection` - Get connection status
- `DELETE /prd/v2/registration/{id}/connection` - Delete connection

### Deposit
- `POST /prd/v2/deposit/geofence` - Deposit V2X message with geofence. Depositing a TIM replaces any active deployment with the same packetID, whatever its msgCnt.
- `POST /prd/v2/deposit/geofence/preview?check_conflicts=false` - Preview selected geohashes without creating a deployment. Set `check_conflicts=true` to exclude geohashes already claimed by active deployments. Requires `ROLE_ADMIN` or `ROLE_DEPOSITOR`.
- `DELETE /prd/v2/deposit/geofence?identifier={id}` - Delete geofence deployment

### Path Management
- `GET /prd/v2/paths` - Get all paths (GeoJSON format)
- `POST /prd/v2/paths` - Create path
- `GET /prd/v2/paths/{id}` - Get path by ID
- `PUT /prd/v2/paths/{id}` - Update path
- `DELETE /prd/v2/paths/{id}` - Delete path

### TIM Configuration
- `GET /prd/v2/tim/configuration` - Get TIM configuration (ITIS phrases, icons, metadata)
- `GET /prd/v2/tim/icons` - Download TIM icons ZIP

### Admin Endpoints
- `GET /prd/v2/admin/vendor-limits` - Get vendor registration limits
- `PUT /prd/v2/admin/vendor-limits` - Update vendor limits
- `GET /prd/v2/admin/user-limits` - Get user registration limits
- `PUT /prd/v2/admin/user-limits` - Update user limits
- `GET /prd/v2/admin/secrets` - Get secret configuration
- `PUT /prd/v2/admin/secrets` - Update secret configuration

### MQTT Providers (v3)
Open to `ROLE_USER`, `ROLE_DEPOSITOR` and `ROLE_ADMIN`. See the [design](docs/design/mqtt-providers.md).
- `GET /prd/v3/providers` - Enabled MQTT providers: connection settings, payload format, available REST proxy endpoints, and ACL rule, message topic, credential and token paths
- `GET /prd/v3/providers/{key}/acl-rules` - ACL rules with topic variables resolved (ETX returns the same result as `GET /prd/v2/acl-rules`)
- `GET /prd/v3/providers/{key}/message-topics` - The topic, payload format and payload encoding (`BINARY` or `HEX`) for each message type the caller may publish or subscribe to
- `GET /prd/v3/providers/{key}/credentials` - MQTT credentials for the caller's role (`Cache-Control: no-store`)
- `POST /prd/v3/broker/token` - A one-hour V2X-MB token for a caller with a `v2x-mb` role: the MQTT username and password of `KEYCLOAK_JWT` providers (`Cache-Control: no-store`)
- `POST|GET|PUT /prd/v3/providers/{key}/registration`, `POST /prd/v3/providers/{key}/connection` - ETX device registration (client certificate) and connection (MQTT URL); same bodies as the v2 endpoints, ETX-connection providers only
- `/prd/v3/providers/{key}/rest/{endpoint}/...` - REST proxy to the provider's API, using server-held credentials

### Provider Administration (v3, Admin only)
- `GET|POST /prd/v3/admin/providers`, `GET|DELETE /prd/v3/admin/providers/{key}` - List, upsert, get and delete providers
- `POST /prd/v3/admin/providers/{key}/enable|disable` - Enable or disable a provider
- `GET|POST /prd/v3/admin/providers/{key}/acl-rules`, `DELETE .../acl-rules/{name}` - Validated ACL rules
- `GET /prd/v3/admin/providers/{key}/topic-variables[/{name}]`, `PUT|DELETE .../topic-variables/{name}` - Topic variable values; DELETE reverts to the environment default
- `GET /prd/v3/admin/providers/{key}/message-topics[/{direction}/{messageType}]`, `PUT|DELETE .../message-topics/{direction}/{messageType}` - Topic, payload format and payload encoding per message type and direction, checked against the ACL rules
- `GET|POST /prd/v3/admin/providers/{key}/rest-endpoints`, `DELETE .../rest-endpoints/{name}` - REST proxy allowlist
- `GET /prd/v3/admin/providers/{key}/credentials[/{role}][?reveal=true]`, `PUT|DELETE .../credentials/{role}` - Per-role credentials, masked unless revealed (reveals are audit-logged)

### V2X-MB Administration (v3, Admin only)
- `GET|POST /prd/v3/admin/broker/roles`, `GET|DELETE .../roles/{name}` - Roles and their publish/subscribe ACL rules
- `GET|POST /prd/v3/admin/broker/denylist`, `DELETE .../denylist/{id}` - Keycloak user IDs whose tokens the broker refuses, until an expiry time
- `GET|POST /prd/v3/admin/broker/retained-policies`, `DELETE .../retained-policies/{id}` - Retained message expiry by topic filter
- `GET /prd/v3/admin/broker/status`, `GET .../metrics`, `GET .../clients[/{clientId}]`, `DELETE .../clients/{clientId}`, `GET|DELETE .../retained-messages`, `POST .../reload` - Runtime status, `mqtt_broker_` metrics, clients and retained messages (needs `MQTT_BROKER_ADMIN_TOKEN`)

### Decode (No Authentication Required)
- `POST /api/v2/decode/hex` - Decode ASN.1 hex message to JSON

### Health & Monitoring
- `GET /actuator/health` - Health check
- `GET /actuator/prometheus` - Prometheus metrics

## Authentication & Authorization

### Roles

| Role | Description | Access |
|------|-------------|--------|
| `ROLE_USER` | Standard user | Registration, connection, path management, TIM configuration |
| `ROLE_DEPOSITOR` | Data depositor | All user permissions + V2X message deposit |
| `ROLE_ADMIN` | Administrator | Full access including admin endpoints |

### Default Users (Local Development Only)

The realm intentionally seeds the following accounts for local development. The sample
Keycloak administrator password (`change_me_123`) and client secret
(`change_this_for_production_use`) are also development defaults. Before exposing a
production deployment, replace those defaults, create individually credentialed users,
and delete all three seeded accounts. Follow the
[production checklist and key recovery procedure](docs/DEPLOYMENT_GUIDE.md#keycloak-key-security-and-recovery).

| Username | Password | Role |
|----------|----------|------|
| `user` | `12345` | ROLE_USER |
| `depositor` | `12345` | ROLE_DEPOSITOR |
| `admin` | `12345` | ROLE_ADMIN |

### Realm Keys

The committed realm template contains key-provider settings, without private keys,
certificates, symmetric secrets, or exported key identifiers. Keycloak generates fresh
key material during import and persists it in PostgreSQL. Seeded users and local
credential defaults remain available.

Rebuilding the image does **not** rotate keys in an existing realm. If an environment
was initialized from an earlier template, follow the
[key recovery procedure](docs/DEPLOYMENT_GUIDE.md#keycloak-key-security-and-recovery).
Previously committed keys must never be reused.

### Obtaining a Token

```bash
curl -X POST http://localhost:8080/auth/token \
  -H "Content-Type: application/json" \
  -d '{
    "username": "admin",
    "password": "12345"
  }'
```

### Using the Token

```bash
curl -X GET http://localhost:8080/prd/v2/registration \
  -H "Authorization: Bearer <your-token>"
```

## J2735 Message Encoding

The API uses the J2735-2024 FFM library for encoding/decoding V2X messages:

- **XER** (XML Encoding Rules): Human-readable XML format
- **UPER** (Unaligned Packed Encoding Rules): Binary format
- **JER** (JSON Encoding Rules): JSON format (for decode endpoint)

The native library (`libasnapplication.so` / `asnapplication.dll`) is required and must be accessible at runtime.

## Key Features

### Registration Management
- Automatic vendor ID assignment based on user role
- Registration limit enforcement (vendor and user level)
- Connection lifecycle management
- Retry logic for pending registrations

### Geofence Deployments
- Geohash-based geofence generation
- Configurable geofence offset and lane width
- Automatic expiration cleanup
- Maximum geohash limits per deployment

### TIM Configuration
- ITIS phrase management
- Icon metadata and versioning
- Geohash precision configuration (see [Geohash precision documentation](https://en.wikipedia.org/wiki/Geohash#Digits_and_precision_in_km))
- Expiration grace periods

### MQTT Providers
- Runtime configuration of the app's MQTT brokers (ETX, NMI, AV) without app releases
- Topic templates with server-resolved agency variables and app-expanded geohash paths
- Per-role credentials, encrypted at rest, with an audited admin reveal
- REST proxy that keeps provider API credentials on the server
- Rollout steps: [AV enablement runbook](docs/AV_ENABLEMENT_RUNBOOK.md)

### V2X-MB
- Supports MQTT 3 and 5 clients. See [`mqtt-broker/README.md`](mqtt-broker/README.md)
- Login with short-lived Keycloak tokens, role-based ACL rules with `${username}` and `${clientid}`
- Retained messages that expire per topic filter
- Design: [docs/design/mqtt-broker.md](docs/design/mqtt-broker.md)

### Path Management
- GeoJSON-like path storage
- Timestamp and metadata tracking
- CRUD operations for path data

## Development

### Project Structure

```
kafka-producer/          # Geohash → Kafka protobuf publisher (Java 23, Spring Boot)
├── src/main/java/...    # Cache, Postgres LISTEN/NOTIFY, scheduled publish
└── README.md            # Module-specific configuration and run instructions

mqtt-broker/             # V2X-MB (Go, Mochi MQTT)
├── cmd/mqtt-broker/     # Entry point
├── internal/            # Auth, ACL, retention, config reload, admin API
└── README.md            # Settings, access rules and operations

v2x-app-api/
├── src/main/java/usdot/v2x/app/api/
│   ├── broker/          # V2X-MB administration
│   ├── config/          # Configuration classes
│   ├── decode/          # J2735 decode endpoints
│   ├── deposit/         # V2X message deposit
│   ├── etx/             # ETX integration (registration, configuration)
│   ├── keycloak/       # Authentication endpoints
│   ├── path/           # Path management
│   ├── secret/         # Secret management
│   ├── tim/            # TIM configuration
│   └── services/       # Business logic services
├── src/main/resources/
│   └── application.yml # Application configuration
└── build.gradle        # Build configuration
```

### Building

```bash
cd v2x-app-api
./gradlew clean build
```

### Testing

```bash
./gradlew test
```

### OpenAPI Documentation

Generate OpenAPI spec:
```bash
./gradlew generateOpenApiDocs
```

Output: `docs/v2x-app-api-openapi.json`

## Dependencies

- **Spring Boot 3.4.5**: Web framework
- **Spring Security**: OAuth2 resource server
- **PostgreSQL**: Database
- **J2735-2024-FFM-Lib**: Native J2735 codec (via FFM API)
- **JPO ASN Runtime**: ASN.1 runtime library
- **GeoTools**: Geospatial operations
- **JTS**: Geometry operations

## Troubleshooting

### Native Library Not Found
- **Linux/WSL**: Ensure `libasnapplication.so` is in `/usr/lib/` or `LD_LIBRARY_PATH`
- **Windows**: Ensure `asnapplication.dll` is in system PATH
- Check library path in `application.yml`: `j2735.codec.library-path`

### Keycloak Connection Issues
- Verify `KEYCLOAK_ENDPOINT` is accessible
- Check Keycloak logs: `docker compose logs keycloak`
- Ensure realm and client are configured correctly

### Database Connection Issues
- Verify PostgreSQL is running: `docker compose ps postgres`
- Check connection string in `.env`
- Review database logs: `docker compose logs postgres`

## License

See LICENSE file for details.
