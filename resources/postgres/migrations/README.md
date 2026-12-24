# Migrations

SQL scripts that bring an existing PostgreSQL database up to the schema the API
expects.

## When to apply migrations

Each script is numbered (`001_…` to `013_…`; see the [summary](#summary)), and
the numbers below refer to those scripts.

- **New databases** need no migrations. Docker runs
  [`../init-db.sql`](../init-db.sql) only when the PostgreSQL volume is first
  initialized, and that file already creates the full current schema:
  - everything from migrations 001–008 and 010–013, plus the `error_logs` table,
    which has no migration;
  - the composite `user_limits` constraint that 009 adds, so 009 has nothing to
    change on a new database.
- **Existing databases** need every migration that was added after the database
  was created. Apply them before restarting the API on the new version.
  Hibernate's `ddl-auto=update` adds missing tables and columns, but it does not
  create the views, functions and triggers below, and it does not remove obsolete
  constraints.

## Applying a migration

Apply migrations in numeric order, except for 002 and 003 (see
[002](#002_add_user_limitssql)). Use `ON_ERROR_STOP` so that a failing statement
stops the script. Use `--single-transaction` to roll back a partially applied
script. 001–008 do not manage their own transactions.

```bash
MIGRATION=resources/postgres/migrations/007_set_existing_msg_type.sql
docker compose exec -T postgres sh -c \
  'exec psql -v ON_ERROR_STOP=1 --single-transaction -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < "$MIGRATION"
```

## Summary

| #   | Script | Adds or changes | Safe to re-run |
| --- | ------ | --------------- | -------------- |
| 001 | `001_add_registration_logs.sql` | `registration_logs` table | Yes |
| 002 | `002_add_user_limits.sql` | `user_limits` table, `update_updated_at_column()` | No: trigger already exists |
| 003 | `003_add_vendor_limits.sql` | `vendor_limits` table | No: trigger already exists |
| 004 | `004_add_geofence_deployments.sql` | `geofence_deployments`, `geofence_geohashes`, lookup functions | No: trigger already exists |
| 005 | `005_add_path_configs.sql` | `paths`, `path_coordinates`, `path_timestamps` | No: trigger already exists |
| 006 | `006_add_geohash_view.sql` | `active_geofence_geohashes` view and functions | Yes |
| 007 | `007_set_existing_msg_type.sql` | `message_types` table, `geofence_deployments.msg_type` | Yes |
| 008 | `008_setup_listen_notify.sql` | `table_updates` notification triggers | Yes |
| 009 | `009_user_limits_username_vendor_uniqueness.sql` | `(username, vendor_id)` uniqueness on `user_limits` | Yes (transactional) |
| 010 | `010_add_mqtt_providers.sql` | `mqtt_providers` and child tables, per-role `mqtt_provider_credentials`, `j2735_message_ids`, `mqtt_provider_message_topics`, ETX/NMI/AV seeds | Yes (transactional) |
| 011 | `011_add_mqtt_publish_settings.sql` | `mqtt_providers.mqtt_version`; `qos`, `retain` and `message_expiry_seconds` on `mqtt_provider_message_topics`; AV set to `V5` | Yes (transactional) |
| 012 | `012_add_mqtt_broker.sql` | `mqtt_broker_*` tables (roles, ACL rules, denied subjects, retained message policies) and `mqtt_broker_config` notification triggers | Yes (transactional) |
| 013 | `013_add_keycloak_jwt_auth_type.sql` | `KEYCLOAK_JWT` as a value of `mqtt_providers.mqtt_auth_type` | Yes (transactional) |

"No" means that a second run fails on a plain `CREATE TRIGGER`. The tables and
indexes use `IF NOT EXISTS`, so before you re-run one of these scripts, check
which of its triggers already exist.

## 001_add_registration_logs.sql

Creates `registration_logs`. It records each ETX device registration: device,
client type and subtype, vendor, requesting user, registration count, expiry,
active flag, and unregister and last-connected times. Single-column indexes
support the device, vendor, user, active, created and last-connected lookups.
Composite indexes on `(requested_by | vendor_id, is_active)` and
`(…, last_connected, is_active)` support the per-user and per-vendor limit checks.

## 002_add_user_limits.sql

Creates `user_limits`. It holds a per-user registration limit for each vendor,
with `UNIQUE (username, vendor_id)`. It also creates the shared trigger function
`update_updated_at_column()` and the `update_user_limits_updated_at` trigger.

**Ordering:** 002 and 003 depend on each other.
- `user_limits` has a foreign key to `vendor_limits(vendor_id)`, which 003 creates.
- 003's trigger uses `update_updated_at_column()`, which 002 creates.

Neither script succeeds on an empty database when run first. To apply them by hand:

1. Create `update_updated_at_column()` by running its `CREATE OR REPLACE FUNCTION`
   statement from 002.
2. Apply 003.
3. Apply 002.

The header comments in these files say "Migration 003" and "Migration 004"; go by
the file names.

## 003_add_vendor_limits.sql

Creates `vendor_limits`. It holds the vendor-wide registration limit, with
`vendor_id` unique and non-blank and `max_registrations > 0`. It also adds the
`update_vendor_limits_updated_at` trigger. See [002](#002_add_user_limitssql)
for the order in which to apply 002 and 003.

## 004_add_geofence_deployments.sql

Creates the V2X message deployment tables:

- `geofence_deployments`: one row per deployed TIM or MAP, with the GeoJSON
  region, the hex payload, who deployed it, an active flag and an optional
  `expires_at`. Includes a GIN index on `geojson` and an `updated_at` trigger.
- `geofence_geohashes`: the geohashes for each deployment. Rows cascade-delete
  with their deployment, and `(geofence_deployment_id, geohash)` is unique.

Also adds the helper functions `deactivate_geofence_deployment(geofence_id)`,
`get_geofence_deployments_by_geohash(geohash)` and
`get_geofence_geohashes(geofence_id)`. The API uses `get_geofence_geohashes` to
leave a deployment's own cells out of collision checks when that deployment is
updated.

`msg_type` is added later, by 007.

## 005_add_path_configs.sql

Creates `paths`, a named path with a GeoJSON feature type and geometry type,
and its child tables `path_coordinates` and `path_timestamps`. Both child tables
cascade-delete with their path. Also adds indexes and the
`update_paths_updated_at` trigger. This file has no header comment.

## 006_add_geohash_view.sql

Adds helpers for detecting geohash collisions during deployment:

- View `active_geofence_geohashes`: the distinct geohashes of deployments that
  are active and not expired (`expires_at` is null or later than
  `CURRENT_TIMESTAMP`). The API reads this view to avoid geohashes already
  claimed by another deployment.
- Functions `get_active_geohashes()`, `is_geohash_active(geohash)`,
  `get_active_geohashes_by_prefix(prefix)` and
  `get_active_geohashes_for_list(geohashes[])`.
- Index `idx_geofence_deployments_active_expires` on `(is_active, expires_at)`.

## 007_set_existing_msg_type.sql

Adds message types to deployments:

1. Creates the `message_types` lookup table and seeds `TIM` and `MAP` with their
   ASN.1 message-frame class names. The API maps a decoded frame to its code
   through `asn_class`.
2. Adds `geofence_deployments.msg_type`, **sets every existing row with no
   `msg_type` to `TIM`**, then makes the column `NOT NULL`.
3. Adds the foreign key `fk_geofence_deployments_msg_type` to
   `message_types(code)` if it is missing, and the index
   `idx_geofence_deployments_msg_type`.

If the database already holds MAP deployments with no `msg_type`, correct them
after applying this migration.

## 008_setup_listen_notify.sql

Creates `notify_table_update()` and `AFTER INSERT OR UPDATE OR DELETE` row
triggers on `geofence_deployments` and `geofence_geohashes`. These triggers
publish `<table>:<operation>` on the `table_updates` channel. The
[kafka-producer](../../../kafka-producer/README.md) listens on that channel to
reload its cache. It has no scheduled refresh, so without these triggers it
keeps serving stale deployments until it is restarted or refreshed by hand. The
script drops the triggers before
creating them, so it is safe to re-run.

## 009_user_limits_username_vendor_uniqueness.sql

Needed for databases where Hibernate created `user_limits` with a globally
unique `username`. That schema prevents one user from holding limits for more
than one vendor. The script:

- drops every UNIQUE constraint that covers only `username`, whatever its
  generated name, and keeps primary keys and other unique constraints;
- adds `uk_user_limits_username_vendor UNIQUE (username, vendor_id)` unless an
  equivalent constraint already exists.

Uniqueness also applies to inactive (soft-deleted) rows. The API therefore
updates or reactivates an existing row instead of inserting a duplicate. The
script locks `user_limits`, runs in its own transaction, does nothing when the
table does not exist, and is safe to re-run. On a database created from
`init-db.sql` or migration 002 it changes nothing, because those already define
the composite constraint.

Apply it before restarting the API with the user-limit changes:

```bash
docker compose exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < resources/postgres/migrations/009_user_limits_username_vendor_uniqueness.sql
```

### Test

[`tests/009_user_limits_username_vendor_uniqueness_test.sql`](tests/009_user_limits_username_vendor_uniqueness_test.sql)
applies the migration twice to a temporary `user_limits` table. It then checks
that:

- legacy constraints are dropped, including ones whose names need quoting;
- existing composite and unrelated unique constraints are kept;
- one user can hold rows for several vendors, while a duplicate user/vendor
  pair is rejected.

Temporary tables shadow any real tables for that connection only:

```bash
psql -X -v ON_ERROR_STOP=1 --dbname=test_database \
  -f resources/postgres/migrations/tests/009_user_limits_username_vendor_uniqueness_test.sql
```

## 010_add_mqtt_providers.sql

Adds the MQTT provider configuration that the mobile app pulls at runtime from
the `/prd/v3/providers` endpoints:

- `mqtt_providers`: one row per broker. It holds:
  - key, display name and type;
  - how to connect: `connection_source` (`STATIC` host/protocol/port, or
    `ETX_CONNECTION`, meaning the broker URL is issued per device by ETX and the
    app gets it from the ETX connection endpoint);
  - TLS;
  - `mqtt_auth_type`: `NONE` (anonymous, NMI), `USERNAME_PASSWORD` (AV) or
    `CLIENT_CERT` (ETX), enforced by a CHECK constraint
    ([013](#013_add_keycloak_jwt_auth_typesql) adds `KEYCLOAK_JWT`);
  - `payload_format`: `UNSIGNED_UPER` (AV), `IEEE1609_2_SIGNED_UPER` (NMI) or
    `GEO_ROUTED_PROTO_UNSIGNED_UPER` (ETX), enforced by a CHECK constraint;
  - optional REST base URL and auth type.

  An enabled `STATIC` provider must have a host, protocol and port.
- `mqtt_provider_rest_endpoints`: the REST proxy allowlist. Each row is a named
  path relative to the provider's REST base URL (for example `tim` → `/tims`),
  with the HTTP methods the proxy forwards (`allowed_methods`, default `GET`)
  and optional role scoping (`roles`, `NULL` = every role). None are seeded;
  they are configured from the provider's API spec.
- `mqtt_provider_acl_rules`: ETX-shaped ACL rules (`subscribe_limit`,
  `publish_rate_limit`), plus the geohash expansion settings for the `@` topic
  token: levels, publish and subscribe precision, and subscribe grid radius
  (1 = 3×3 grid). It also has optional role scoping. Topics are kept in order in
  `mqtt_provider_acl_publish_topics` and `mqtt_provider_acl_subscribe_topics`.
- `mqtt_provider_topic_variables`: per-provider values for `{name}` topic
  placeholders, as an ordered list (`value_order`), such as `av` /
  `subscribeAgency` / `DDOT`, `Raven`. The API substitutes each placeholder
  before returning the rules, joining several values as `|` alternatives
  (`DDOT|Raven`), so the app never sees `{subscribeAgency}`.
  - Values here override the API's env/yml defaults
    (`mqtt.topic-variables.<provider>.<name>`): `AV_PUBLISH_AGENCIES`
    (default `DDOT`) and `AV_SUBSCRIBE_AGENCIES` (default `DDOT,Raven`).
  - Each value must be a single literal topic level, and a variable can't list
    the same value twice (both are checked).
  - No values are seeded, so the env defaults apply until an admin sets them.
- `mqtt_provider_credentials`: one credential set per provider and role
  (`credential_role` is `USER`, `DEPOSITOR` or `ADMIN`). The API picks the
  caller's set in the order `ADMIN` → `DEPOSITOR` → `USER`. MQTT credentials
  are returned to the app; REST credentials are used only by the server-side
  REST proxy. Secret columns (`*_enc`) hold AES-256-GCM ciphertext written by
  the API. They are never seeded.
- `j2735_message_ids`: every current J2735 (2024) `DSRCmsgID`, 18–50, so
  topic templates can use any message type, for example TIM 31 and RTCM 28
  alongside the IDs the NMI topics use today (MAP 18, SPAT 19, BSM 20, PSM 32
  and SDSM 41). Each row has a short `code`, the numeric `message_id`, and
  `asn1_name`, the `DSRCmsgID` name in jpo-asn-pojos (`rtcmCorrections`). The
  deprecated `-D` IDs (0–17) and the test messages (240–255) are left out.
  This is a separate table from `message_types`, because `message_types` is
  the foreign-key domain for deposit `msg_type`, and adding rows there would
  change which deposits are accepted.
- `mqtt_provider_message_topics`: which topic the app uses for each J2735
  message type, per provider and direction (`PUBLISH` or `SUBSCRIBE`), and how
  the payload is written: `payload_format` (`NULL` = the provider's, otherwise
  one of the provider values) and
  `payload_encoding` (`BINARY` raw bytes, or `HEX` string). `message_code`
  references `j2735_message_ids`. ACL rules say what the broker allows; these
  rows say where each message goes. The admin API checks that every topic is
  allowed by an ACL rule.

Seeds:

| Provider | Enabled | Connection | Default ACL rule |
| --- | --- | --- | --- |
| `etx` | yes | `ETX_CONNECTION` | none (rules come from ETX) |
| `nmi` | yes | `tcp://mqtt.us.mobilityinterchange.com:1883`, anonymous | `nmi.mobile.default`: publish `v1/g32/@/20\|32`, subscribe `v1/g32/@/31\|19\|18\|41`, limit 36 |
| `av` | **no** | `tcp://v2x.aitoms.net:1883`, username/password | `av.mobile.default`: publish PSM and BSM (`{MSG}/unsigned/J2735/{publishAgency}/@`), subscribe PSM, BSM, SDSM, SPAT and MAP (`{MSG}/unsigned/J2735/{subscribeAgency}/+`) and `TIM/unsigned/J2735/@`, limit 99 |

Message topics are seeded for NMI and AV, one per message type in their rules,
all `BINARY` with the provider's payload format: NMI publish BSM `v1/g32/@/20`
and PSM `v1/g32/@/32`, subscribe MAP 18, SPAT 19, TIM 31 and SDSM 41 on
`v1/g32/@/<id>`; AV publish PSM and BSM, subscribe PSM, BSM, SDSM, SPAT, MAP
and TIM, on the same topics as its rule. ETX has none yet.

AV's subscribe topics end in `+`, its sender-ID level (for example
`MAP/unsigned/J2735/DDOT/2062`); only TIM uses the geohash. That's 5 topics × 2
default subscribe agencies + TIM × 9 grid cells = 19 subscriptions, within the
limit of 99, AV's broker limit. A database that ran an earlier draft of this
migration keeps `@` on those topics until an admin re-posts the rule and message
topics. AV stays disabled, with no REST endpoints or REST auth type, until an
admin configures them from AV's API spec, enters credentials and then enables
it.

Child rows (rules, topics and message topics) are inserted only when their
provider row is created. Re-running the script therefore never overwrites or
restores anything an admin has changed. The script manages its own
transaction:

```bash
docker compose exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < resources/postgres/migrations/010_add_mqtt_providers.sql
```

### Test

[`tests/010_add_mqtt_providers_test.sql`](tests/010_add_mqtt_providers_test.sql)
applies the migration twice and checks:

- the seeds;
- that a re-run keeps admin edits and deletions;
- that the `updated_at` trigger fires;
- the REST endpoint method, role, name and path checks;
- one credential set per provider and role;
- that topic-variable values are ordered, unique and literal levels;
- the J2735 message IDs (18–50, including TIM 31 and RTCM 28) and their code,
  ID and ASN.1-name checks;
- the seeded message topics (NMI topics end in their message ID; all `BINARY`),
  and the direction, message type, encoding and format checks;
- the check, unique and cascade constraints.

Migration 010 creates real tables, so run the test against a throwaway
database:

```bash
createdb mqtt_providers_test
psql -X -v ON_ERROR_STOP=1 --dbname=mqtt_providers_test \
  -f resources/postgres/migrations/tests/010_add_mqtt_providers_test.sql
dropdb mqtt_providers_test
```

## 011_add_mqtt_publish_settings.sql

Adds the MQTT client settings that jpo-mec-deposit reads from the
`/prd/v3/providers` endpoints, replacing its `MQTT_V5_PROVIDERS` and `MQTT_QOS`
settings, so AV TIMs can be published as retained MQTT 5 messages:

- `mqtt_providers.mqtt_version`: `V3_1_1` (default) or `V5`. `ETX_CONNECTION`
  providers must be `V3_1_1`.
- `mqtt_provider_message_topics`:
  - `qos`: 0 (default), 1 or 2;
  - `retain`: default `false`; `PUBLISH` rows only;
  - `message_expiry_seconds`: `NULL` (no expiry) or above 0; `PUBLISH` rows
    only.

  All three are enforced by CHECK constraints. The admin API also requires a
  `V5` provider for `retain` (an MQTT 5 message expiry has no effect on 3.1.1).

AV is set to `V5`, but only while its row still has
`updated_by = 'migration-010'`, so an admin's choice is never overwritten.
Existing message topics get QoS 0, no retain and no expiry; none are set to
retain. To publish AV TIMs as retained messages, an admin then adds AV's TIM
publish topic with `retain: true` (see the
[AV enablement runbook](../../../docs/AV_ENABLEMENT_RUNBOOK.md)).

Run it before deploying the API version that reads these columns. The script
manages its own transaction:

```bash
docker compose exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"'   < resources/postgres/migrations/011_add_mqtt_publish_settings.sql
```

### Test

[`tests/011_add_mqtt_publish_settings_test.sql`](tests/011_add_mqtt_publish_settings_test.sql)
applies 010, then 011 twice, and checks:

- the defaults, and that only AV's unedited row becomes `V5`;
- that a re-run keeps an admin-set version and message-topic settings;
- the version, ETX, QoS, retain and expiry checks.

Run it against a throwaway database:

```bash
createdb mqtt_publish_settings_test
psql -X -v ON_ERROR_STOP=1 --dbname=mqtt_publish_settings_test   -f resources/postgres/migrations/tests/011_add_mqtt_publish_settings_test.sql
dropdb mqtt_publish_settings_test
```

## 012_add_mqtt_broker.sql

Creates the V2X-MB configuration tables (see the
[V2X-MB README](../../../mqtt-broker/README.md)). The admin API
(`/prd/v3/admin/broker/**`) writes them; the broker reads them.

- `mqtt_broker_roles` and `mqtt_broker_acl_rules`: named sets of topic-filter
  rules. Each rule covers `PUBLISH`, `SUBSCRIBE` (subscribing and receiving) or
  `ALL`, and is an `ALLOW` or a `DENY`. A matching `DENY` wins; a topic no rule
  allows is denied. Filters may use `${username}` and `${clientid}`.
  A role has the name of a client role of the Keycloak client `v2x-mb`; Keycloak
  decides who holds it.
- `mqtt_broker_denied_subjects`: token subjects (Keycloak user IDs) that can't
  connect until `expires_at`.
- `mqtt_broker_retained_policies`: retained messages on matching topics are
  deleted `ttl_seconds` after they were published.

Statement-level triggers on every table call `notify_mqtt_broker_config()`,
which sends a notification on the `mqtt_broker_config` channel. The broker
listens on it and reloads its configuration within a second of a change.
Without the triggers the broker still reloads every
`MQTT_BROKER_CONFIG_REFRESH_INTERVAL` (5 minutes by default).

Nothing is seeded. The script uses `IF NOT EXISTS` and `CREATE OR REPLACE`, and
manages its own transaction. Run it before starting an API version that has the
broker admin endpoints:

```bash
docker compose exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < resources/postgres/migrations/012_add_mqtt_broker.sql
```

### Databases that ran an earlier draft

Earlier drafts of this migration, used only in test deployments, had their own
broker users, passwords and certificates. Running the current script on such a
database succeeds but leaves the old tables, **with their password hashes and
certificates**, in place. Reset the broker configuration instead:

1. Stop the API and the broker, or update them to versions without these tables.
   An older API creates them again when it starts.
2. Drop every table that a draft created. This deletes all roles, rules and
   retained policies; export them with the admin API first if you need them.

   ```sql
   DROP TABLE IF EXISTS mqtt_broker_user_roles, mqtt_broker_client_certificates, mqtt_broker_trusted_cas,
       mqtt_broker_users, mqtt_broker_acl_rules, mqtt_broker_roles, mqtt_broker_retained_policies;
   ```
3. Run the script again, and check that no old table is left. This must list only
   `mqtt_broker_acl_rules`, `mqtt_broker_denied_subjects`,
   `mqtt_broker_retained_policies` and `mqtt_broker_roles`:

   ```sql
   SELECT tablename FROM pg_tables WHERE tablename LIKE 'mqtt\_broker\_%' ORDER BY 1;
   ```
4. Delete database backups and dumps that contain the old password hashes when
   you no longer need them, and create the roles in Keycloak.

### Tables created by Hibernate

If the API starts first, `ddl-auto=update` creates these tables without most
of the check constraints, and without the column defaults, cascades and notify
triggers. The script then stops with `mqtt_broker_* tables already exist without the constraints
migration 012 defines` and changes nothing. It never drops a table itself. To
recover:

1. Stop the API, so that it doesn't create the tables again.
2. If the tables contain rows you want to keep, save them:

   ```bash
   docker compose exec -T postgres sh -c 'PGTZ=UTC pg_dump --data-only --column-inserts \
     -t mqtt_broker_roles -t mqtt_broker_acl_rules -t mqtt_broker_denied_subjects -t mqtt_broker_retained_policies \
     -U "$POSTGRES_USER" -d "$POSTGRES_DB"' > mqtt_broker_rows.sql
   ```
3. Drop the tables. Empty tables can be dropped without step 2:

   ```sql
   DROP TABLE IF EXISTS mqtt_broker_acl_rules, mqtt_broker_roles, mqtt_broker_denied_subjects,
       mqtt_broker_retained_policies;
   ```
4. Run the script again. If you saved rows, load `mqtt_broker_rows.sql` with the
   same `psql` command plus `--single-transaction`. A row that breaks a
   constraint stops the load; correct it in the file and load it again.
5. Start the API.

### Test

[`tests/012_add_mqtt_broker_test.sql`](tests/012_add_mqtt_broker_test.sql)
applies the migration twice and checks:

- that it stops, and changes nothing, when a table exists without its
  constraints (`psql` prints the expected errors);
- that each table has exactly one notify trigger, which fires per statement on
  every kind of change and notifies `mqtt_broker_config`;
- that valid rows are accepted and `permission` defaults to `ALLOW`;
- that the `updated_at` triggers fire;
- the name, subject, action, permission and TTL checks, and the unique and
  foreign key constraints;
- that deleting a role cascades to its rules;
- that a third run keeps existing rows.

Run it against a throwaway database:

```bash
createdb mqtt_broker_test
psql -X -v ON_ERROR_STOP=1 --dbname=mqtt_broker_test \
  -f resources/postgres/migrations/tests/012_add_mqtt_broker_test.sql
dropdb mqtt_broker_test
```

## 013_add_keycloak_jwt_auth_type.sql

Adds `KEYCLOAK_JWT` to the values that the CHECK constraint on
`mqtt_providers.mqtt_auth_type` allows. Clients of such a provider get their MQTT
password from `POST /prd/v3/broker/token` (see the
[provider design](../../../docs/design/mqtt-providers.md#52-mobile-endpoints)).
No provider is added or changed. Run it before an administrator adds V2X-MB as a
provider. The script manages its own transaction:

```bash
docker compose exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < resources/postgres/migrations/013_add_keycloak_jwt_auth_type.sql
```

[`tests/013_add_keycloak_jwt_auth_type_test.sql`](tests/013_add_keycloak_jwt_auth_type_test.sql)
applies 010, then 013 twice, and checks that `KEYCLOAK_JWT` is accepted and kept,
and that unknown values are still rejected. Run it against a throwaway database,
like the other tests.
