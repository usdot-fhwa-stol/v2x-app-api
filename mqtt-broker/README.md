# Vehicle-to-Everything Message Broker (V2X-MB)

V2X-MB is the MQTT broker for v2x-app-api. It uses [Mochi MQTT](https://github.com/mochi-mqtt/server)
(MIT). Clients log in with a token from Keycloak: the same users sign in to the API and
connect to the broker.

V2X-MB supports:

- MQTT 3.1, 3.1.1 and 5, over TCP, TLS and (optionally) WebSocket;
- login with a Keycloak JSON Web Token (JWT), checked locally against Keycloak's signing
  keys;
- role-based ACL rules for publishing and subscribing, with `${username}` and
  `${clientid}` in topic filters, and roles taken from the token;
- a denylist that disconnects a Keycloak user and blocks its tokens;
- retained messages, persisted across restarts, and retained message policies that
  delete them a set time after they were published.

Its configuration lives in Postgres (the `mqtt_broker_*` tables from
[migration 012](../resources/postgres/migrations/README.md#012_add_mqtt_brokersql)) and
is managed through v2x-app-api's admin endpoints, `/prd/v3/admin/broker/**`. The broker
reloads within a second of any change, through a Postgres notification. See
[the design](../docs/design/mqtt-broker.md) for how it works.

## Run it

With Docker Compose, from the repository root:

```bash
# once: set MQTT_BROKER_ADMIN_TOKEN in .env (openssl rand -hex 32)
# and check that KEYCLOAK_ENDPOINT and KEYCLOAK_REALM match your realm
docker compose --profile postgres --profile keycloak --profile mqtt-broker --profile v2x-app-api up -d --build
```

For TLS-only Compose deployments, configure the server certificate and key and set
`MQTT_BROKER_TCP_ADDRESS=` in `.env`. The published TCP port then has no listener.
TLS rotation compares both files by content and keeps the last usable pair on errors.

Compose publishes port 1883 for MQTT and 8883 for MQTT over TLS. The TLS
listener starts only when a server certificate and key are configured.
`MQTT_BROKER_TCP_ADDRESS` controls the MQTT listener inside the container.
`MQTT_BROKER_PORT` controls its published host port.

The optional WebSocket listener (`MQTT_BROKER_WS_ADDRESS=:8083`) is unencrypted:
logins and messages cross the network in clear text. Compose does not publish it
to the host. For browsers, run a reverse proxy that terminates TLS on
`v2x-api-network` and forwards `wss://` connections to `ws://mqtt-broker:8083`.

The admin listener defaults to `:8081` on all container interfaces. Compose
does not publish it to the host, but any container on `v2x-api-network` can
reach it. Only `/api/v1/` requires a bearer token. Keep untrusted services
off this network. Outside Compose, set `MQTT_BROKER_ADMIN_ADDRESS` to a private
IP and port, or to `127.0.0.1:8081` for local access only. Loopback prevents
a separate API container from connecting.

Compose mounts the named volume `mqtt_broker_data` at `/data`. When running
the image directly, use `-v mqtt_broker_data:/data` to keep broker state
when replacing the container, and `--stop-timeout 20`, as Compose does, so that
stalled clients can't keep the broker from closing its message store.

On an existing database, apply
[migration 012](../resources/postgres/migrations/012_add_mqtt_broker.sql) first. New
databases get the tables from `init-db.sql`.

## Let a client in

Nobody can connect until a user holds a broker role. A broker role exists in two places
with the same name: in Keycloak, which decides who holds it, and in the broker's
configuration, which decides what it may do. The broker refuses a token that names a role
it doesn't know, so create the rules first.

1. Create the role and its rules through the API, with an admin token from Keycloak:

   ```bash
   API=http://localhost:8080
   curl -X POST $API/prd/v3/admin/broker/roles -H "Authorization: Bearer $ADMIN_TOKEN" \
     -H 'Content-Type: application/json' -d '{
     "name": "vehicle",
     "rules": [
       {"topicFilter": "vehicles/${username}/#", "action": "PUBLISH"},
       {"topicFilter": "TIM/#", "action": "SUBSCRIBE"},
       {"topicFilter": "TIM/internal/#", "action": "ALL", "permission": "DENY"}
     ]}'
   ```

2. In the Keycloak admin console, open the realm's `v2x-mb` client, create a client role
   with the same name (`vehicle`), and assign it to the user under
   *Users > Role mapping*. A realm imported before `v2x-mb` was added needs the client
   first; see [the design](../docs/design/mqtt-broker.md#keycloak-client).

3. As that user, sign in to the API as usual, and exchange the API token for a broker
   token. A user who has just been given their first broker role may have to sign in again.

   ```bash
   curl -X POST $API/prd/v3/broker/token -H "Authorization: Bearer $USER_TOKEN"
   # {"username": "obu-1234", "token": "eyJ...", "expiresIn": 3600}
   ```

4. Connect with the returned username and token as the MQTT username and password:

   ```bash
   mosquitto_sub -h localhost -u obu-1234 -P "$TOKEN" -t 'TIM/#' -V mqttv5
   ```

## Admin endpoints (v2x-app-api)

All need a Keycloak token with `ROLE_ADMIN`.

| Endpoint | What it does |
| -------- | ------------ |
| `GET/POST /roles`, `GET/DELETE /roles/{name}` | Roles and their ACL rules. POST upserts by name and replaces the rules. Deleting a role disconnects every client whose token names it. |
| `GET/POST /retained-policies`, `DELETE /retained-policies/{id}` | Retained message expiry, upserted by topic filter. |
| `GET/POST /denylist`, `DELETE /denylist/{id}` | Denied token subjects (Keycloak user IDs), upserted by subject, each with an expiry time. |

After an outage, the endpoints that call the broker can keep returning 503 for up to
10 seconds once it is back, because the JVM caches failed DNS lookups that long.

## Tokens

The token goes in the CONNECT password. MQTT 3 clients must also send a username; if any
client sends one, it must equal the token's `preferred_username`, which Keycloak keeps in
lower case. The broker accepts a token if:

- it is signed with one of Keycloak's current keys and an asymmetric algorithm;
- `typ` is `Bearer`, so ID and refresh tokens are refused;
- `iss` is `MQTT_BROKER_JWT_ISSUER`, `aud` contains `v2x-mb` and `azp` is `v2x-mb`, so API
  tokens are refused;
- `exp` is in the future and `nbf`, if present, is in the past. The broker allows no clock
  difference, so keep its clock and Keycloak's synchronized;
- `preferred_username` has 1 to 128 letters, digits or `_ . @ : -`. Keycloak also allows
  other characters, such as `+`, which are unsafe in a topic; such users can't log in;
- `sub` isn't on the denylist;
- `resource_access.v2x-mb.roles` has at least one role and the broker knows all of them.

A connection lasts as long as its token. At `exp` the broker disconnects the client (MQTT 5
reason code 0xA0) and doesn't publish its Will. A client renews by reconnecting with a new
token before then. The broker refuses AUTH packets and MQTT 5 enhanced authentication.
With `MQTT_BROKER_ALLOW_ANONYMOUS=true`, a client that sends neither a username nor a
password is anonymous. A bad token never falls back to that.

**Signing keys.** The broker fetches Keycloak's keys from `MQTT_BROKER_JWKS_URL` at start
and every 5 minutes, and keeps the last good set in `/data/jwks.json`. If Keycloak is down
it keeps using the keys it has, also after a restart. Without any keys the broker still
starts, refuses tokens and tries again every 30 seconds. A token signed with a key the
broker doesn't have yet is refused and triggers a refresh, at most every 10 seconds, so a
client's next attempt succeeds.

**Issuer and JWKS URL.** `MQTT_BROKER_JWT_ISSUER` must equal the `iss` in the tokens
exactly. Compose sets it to `${KEYCLOAK_ENDPOINT}/realms/${KEYCLOAK_REALM}`. The JWKS URL
only has to be reachable from the broker, so Compose uses `http://keycloak:8080`.

**Blocking a user.** To revoke access at once, disable the user in Keycloak **and** add
their user ID to the denylist until their last token has expired (the `v2x-mb` token
lifetime, about 1 hour):

```bash
curl -X POST $API/prd/v3/admin/broker/denylist -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"subject": "<Keycloak user ID>", "expiresAt": "2027-01-01T12:00:00Z", "description": "lost device"}'
```

The client list shows each client's `subject` and `tokenExpiresAt`. Disconnecting a client
through the API doesn't revoke its token, so it can reconnect.

## Access rules

- A client's rules are those of all the roles in its token. A rule's `action` is
  `PUBLISH`, `SUBSCRIBE` (subscribing and receiving) or `ALL`.
- A matching `DENY` beats any `ALLOW`. A topic no rule allows is denied.
- A subscription is accepted when an `ALLOW` rule covers the whole filter and no
  `DENY` covers all of it. Messages on topics inside the filter that a `DENY` rule
  matches are not delivered. A refused subscription gets reason code 0x87 (MQTT 5)
  or 0x80 (MQTT 3).
- A refused publish is dropped. At QoS 1 or 2, an MQTT 5 client gets 0x87 in the
  acknowledgement and an MQTT 3 client is disconnected, since MQTT 3 has no way to
  refuse a publish.
- A client ID belongs to the token's subject until the session is discarded or
  expires. Anonymous clients must start clean to reuse an ID.
  The broker checks read permissions again before replaying queued messages.
- A Last Will needs publish permission at login and when the broker sends it,
  including when the Will has a delay.
- Rule changes apply to connected clients at their next publish or delivery, without
  reconnecting. A change of a user's roles in Keycloak applies from its next token.
- Deleting a role disconnects the clients whose token names it, and stops messages for
  their offline sessions, because the role's `DENY` rules are gone too.
- `${username}` and `${clientid}` are replaced with the client's values. A rule whose
  value is empty or contains `/`, `+` or `#` never allows anything; a `DENY` rule then
  denies everything from that level down.
- `+` and `#` don't match topics starting with `$`, so `#` doesn't cover `$SYS/#`.
  Shared subscriptions (`$share/group/filter`) are checked against `filter`.

## TLS

Set `MQTT_BROKER_TLS_CERT_FILE` and `MQTT_BROKER_TLS_KEY_FILE` to turn on the TLS
listener. Outside local development, clients must use it: anyone who can read a token can
use it until it expires. The files are reloaded when they change, without a restart.
The container runs as UID 65532, which must be able to read both files. For the key, use
for example `chown 65532 server.key` and `chmod 400 server.key`. The broker doesn't start
if it can't read one of them.

## Retained messages

For jpo-mec-deposit, leave retained policies unset for the published topics
and keep `MQTT_BROKER_MAX_MESSAGE_EXPIRY=0`. The broker honors the MQTT 5
Message Expiry Interval on each publish. Set the topic's `messageExpirySeconds`
to cover the intended lifetime because unchanged TIMs are not refreshed.

An optional retained message policy deletes retained messages on matching topics `ttlSeconds`
after they were published. When several policies match, the most specific filter
wins: at the first level where they differ, a literal level beats `+`, and `+`
beats `#`. A policy change also applies to messages already retained, counting from
when they were published. The earliest applicable deadline determines expiry.
The admin API includes each such message once in `retainedMessagesWithExpiry`
and reports its deadline as `expiresAt`. A message without a deadline stays
retained until replaced or cleared.

With `MQTT_BROKER_PERSISTENCE=retained` (the default) retained messages survive
restarts in `/data`. Sessions and queued messages never do, because the broker would have
no validated token for them; it refuses to start with `full`.

## Settings

Compose passes these from `.env` to the broker, except those marked with \*. There the
broker uses its defaults and the Compose `postgres` service.

| Variable | Default | Meaning |
| -------- | ------- | ------- |
| `MQTT_BROKER_DATABASE_URL` \* | | Postgres URL. When empty, the standard `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD`, `PGSSLMODE` variables are used. |
| `MQTT_BROKER_ADMIN_TOKEN` | | Bearer token for the internal admin API. Empty turns it off. |
| `MQTT_BROKER_TCP_ADDRESS` | `:1883` | MQTT listener; empty turns it off. |
| `MQTT_BROKER_TLS_ADDRESS` \* | `:8883` | MQTT over TLS listener, started when a certificate is set. |
| `MQTT_BROKER_WS_ADDRESS` | | MQTT over WebSocket listener, e.g. `:8083`. Unencrypted. |
| `MQTT_BROKER_ADMIN_ADDRESS` \* | `:8081` | Health, metrics and admin API. |
| `MQTT_BROKER_TLS_CERT_FILE`, `MQTT_BROKER_TLS_KEY_FILE` | | Server certificate (may include the chain) and key, PEM. |
| `MQTT_BROKER_TLS_MIN_VERSION` | `1.2` | `1.2` or `1.3`. |
| `MQTT_BROKER_TLS_RELOAD_INTERVAL` | `1m` | How often to check the certificate files. |
| `MQTT_BROKER_JWT_ISSUER` | required | Exact `iss` of the tokens. Compose derives it from `KEYCLOAK_ENDPOINT` and `KEYCLOAK_REALM`. |
| `MQTT_BROKER_JWKS_URL` | required | Where the broker fetches Keycloak's signing keys. Compose uses the `keycloak` service. |
| `MQTT_BROKER_ALLOW_ANONYMOUS` | `false` | Let clients without credentials in; they get the rules of `MQTT_BROKER_ANONYMOUS_ROLE`. |
| `MQTT_BROKER_ANONYMOUS_ROLE` | `anonymous` | Role of anonymous clients; empty gives them no rules. |
| `MQTT_BROKER_CONFIG_REFRESH_INTERVAL` | `5m` | Full reload even without notifications. |
| `MQTT_BROKER_CONFIG_DEBOUNCE` | `250ms` | Wait for related changes before reloading. |
| `MQTT_BROKER_STARTUP_DB_TIMEOUT` | `2m` | How long to wait for the database at start. |
| `MQTT_BROKER_PERSISTENCE` | `retained` | `none` or `retained`. |
| `MQTT_BROKER_DATA_DIR` \* | `/data` | Where retained messages and the last good signing keys are kept. |
| `MQTT_BROKER_PERSISTENCE_SYNC` | `false` | fsync every write (slower, survives power loss). |
| `MQTT_BROKER_MAX_CLIENTS` | `0` | Most clients connected at once; 0 is unlimited. |
| `MQTT_BROKER_MAX_PACKET_SIZE` | `1048576` | Largest packet, in bytes. |
| `MQTT_BROKER_MAX_INFLIGHT` | `8192` | QoS 1 and 2 messages in flight per client. |
| `MQTT_BROKER_RECEIVE_MAXIMUM` | `1024` | MQTT 5 receive maximum. |
| `MQTT_BROKER_MAX_CLIENT_WRITES_PENDING` | `8192` | Messages queued for a slow client before new ones are dropped. |
| `MQTT_BROKER_MAX_SESSION_EXPIRY` | `86400` | Longest a disconnected persistent session is kept, in seconds. |
| `MQTT_BROKER_MAX_MESSAGE_EXPIRY` | `0` | Longest message expiry, in seconds; 0 is no limit. |
| `MQTT_BROKER_MAX_QOS` | `2` | Highest QoS granted. |
| `MQTT_BROKER_READ_BUFFER_SIZE`, `MQTT_BROKER_WRITE_BUFFER_SIZE` | `4096` | Per-client buffers, in bytes. |
| `MQTT_BROKER_SYS_TOPIC_INTERVAL` | `10` | Seconds between `$SYS` updates. |
| `MQTT_BROKER_LOG_LEVEL` | `info` | `debug`, `info`, `warn` or `error`. |
| `MQTT_BROKER_LOG_FORMAT` | `json` | `json` or `text`. |

## Monitoring

Port 8081 serves, without authentication:

- `GET /healthz`: the process is up;
- `GET /readyz`: configuration is loaded and the listeners are serving (the image's
  Docker health check). It doesn't depend on Keycloak or its keys;
- `GET /metrics`: Prometheus metrics, prefixed `mqtt_broker_`: clients, subscriptions,
  retained messages (without `$SYS` topics), message, packet and byte counters,
  `auth_attempts_total{method,result}`,
  `acl_denied_total{action}`, `disconnects_total{reason}`, `retained_expired_total`,
  `config_reloads_total{result}`, `config_version`, `jwks_refreshes_total{result}`,
  `jwks_keys` and `jwks_age_seconds`.

Alert on `mqtt_broker_jwks_keys == 0` (no token can log in) and on
`mqtt_broker_jwks_age_seconds` above, for example, 1800: once Keycloak rotates its keys, a
broker that can't fetch them refuses every new token.

Refused logins are logged with a reason, which is also the `result` of
`auth_attempts_total`: `jwt_invalid`, `jwt_expired`, `jwt_bad_audience`, `jwt_bad_client`,
`jwt_unknown_role` (also for no role), `username_mismatch`, `subject_denied`,
`unsupported_auth_method`, `anonymous_not_allowed`, `session_owner_mismatch`,
`will_not_authorized`, `configuration_changed` (the configuration was reloaded during the
login and no longer allows it) and `unavailable`. A `detail` says more, for example that
`iss` doesn't match. Tokens are never logged. Clients only learn that the login was refused.

## Develop

```bash
cd mqtt-broker
go vet ./...
go test -race ./...
docker build -t v2x-mqtt-broker .
```

### MQTT client IDs

For exact client lookup and disconnect, use GET or DELETE on
`/prd/v3/admin/broker/client?clientId={encodedId}`. URL-encode the entire ID
as a query value so slashes, spaces and plus signs survive routing.
The original path endpoints remain available for simple IDs.
