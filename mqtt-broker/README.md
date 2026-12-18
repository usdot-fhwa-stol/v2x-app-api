# Vehicle-to-Everything Message Broker (V2X-MB)

V2X-MB is the MQTT broker for v2x-app-api. It uses [Mochi MQTT](https://github.com/mochi-mqtt/server)
(MIT). It supports:

- MQTT 3.1, 3.1.1 and 5, over TCP, TLS and (optionally) WebSocket;
- username and password login (bcrypt hashes);
- client certificate login, by pinned certificate or by common name from a trusted CA;
- role-based ACL rules for publishing and subscribing, with `${username}` and
  `${clientid}` in topic filters;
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
docker compose --profile postgres --profile mqtt-broker --profile v2x-app-api up -d --build
```

For TLS-only Compose deployments, configure the server certificate and key and set
`MQTT_BROKER_TCP_ADDRESS=` in `.env`. The published TCP port then has no listener.
TLS rotation compares both files by content and keeps the last usable pair on errors.

By default the broker listens on 1883 (MQTT) and, when a server certificate is set, 8883
(MQTT over TLS). Port 8081 serves health checks, Prometheus metrics and the
internal admin API; it is not published outside the compose network.

On an existing database, apply
[migration 012](../resources/postgres/migrations/012_add_mqtt_broker.sql) first. New
databases get the tables from `init-db.sql`.

Nobody can connect until you create a user. With an admin token from Keycloak:

```bash
API=http://localhost:8080/prd/v3/admin/broker
curl -X POST $API/roles -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "name": "vehicle",
  "rules": [
    {"topicFilter": "vehicles/${username}/#", "action": "PUBLISH"},
    {"topicFilter": "TIM/#", "action": "SUBSCRIBE"},
    {"topicFilter": "TIM/internal/#", "action": "ALL", "permission": "DENY"}
  ]}'
curl -X POST $API/users -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "username": "obu-1234", "password": "a long random password", "roles": ["vehicle"]}'

mosquitto_sub -h localhost -u obu-1234 -P 'a long random password' -t 'TIM/#' -V mqttv5
```

## Admin endpoints (v2x-app-api)

All need a Keycloak token with `ROLE_ADMIN`.

| Endpoint | What it does |
| -------- | ------------ |
| `GET/POST /roles`, `GET/DELETE /roles/{name}` | Roles and their ACL rules. POST upserts by name and replaces the rules. A role users still have can't be deleted (409). |
| `GET/POST /users`, `GET/DELETE /users/{username}` | Users. POST upserts by username; omitting `password` keeps the current one. `?role=` filters the list. |
| `DELETE /users/{username}/password` | Makes the user certificate-only. |
| `GET/POST /users/{username}/certificates`, `DELETE /users/{username}/certificates/{fingerprint}` | Client certificates pinned to a user (PEM in, SHA-256 fingerprint out). |
| `GET/POST /trusted-cas`, `DELETE /trusted-cas/{name}` | CAs for common-name login. |
| `GET/POST /retained-policies`, `DELETE /retained-policies/{id}` | Retained message expiry, upserted by topic filter. |
| `GET /status` | Version, uptime, client and message counters, configuration version. |
| `GET /clients`, `GET/DELETE /clients/{clientId}` | Connected clients and persistent sessions; DELETE disconnects and discards the session. |
| `GET/DELETE /retained-messages` | Lists retained messages (`filter`, `limit`, `includePayload`) or deletes one (`topic`). |
| `POST /reload` | Reloads configuration now (not normally needed). |

The runtime endpoints (`/status` and below) call the broker's internal admin API,
which needs the same `MQTT_BROKER_ADMIN_TOKEN` on both services.

## Access rules

- A client's rules are those of all its user's roles. A rule's `action` is
  `PUBLISH`, `SUBSCRIBE` (subscribing and receiving) or `ALL`.
- A matching `DENY` beats any `ALLOW`. A topic no rule allows is denied.
- A subscription is accepted when an `ALLOW` rule covers the whole filter and no
  `DENY` covers all of it. Messages on topics inside the filter that a `DENY` rule
  matches are not delivered. A refused subscription gets reason code 0x87 (MQTT 5)
  or 0x80 (MQTT 3).
- A refused publish is dropped. At QoS 1 or 2, an MQTT 5 client gets 0x87 in the
  acknowledgement and an MQTT 3 client is disconnected, since MQTT 3 has no way to
  refuse a publish.
- A client ID belongs to its authenticated username until the session is
  discarded or expires. Anonymous clients must start clean to reuse an ID.
  The broker checks read permissions again before replaying queued messages.
- A Last Will needs publish permission at login and when the broker sends it,
  including when the Will has a delay.
- Rule changes apply to connected clients at their next publish or delivery, without
  reconnecting. Deleting or disabling a user, changing its password or certificates
  disconnects its clients.
- `${username}` and `${clientid}` are replaced with the client's values. A rule whose
  value is empty or contains `/`, `+` or `#` never allows anything; a `DENY` rule then
  denies everything from that level down.
- `+` and `#` don't match topics starting with `$`, so `#` doesn't cover `$SYS/#`.
  Shared subscriptions (`$share/group/filter`) are checked against `filter`.

## Certificates

Set `MQTT_BROKER_TLS_CERT_FILE` and `MQTT_BROKER_TLS_KEY_FILE` to turn on the TLS
listener. The files are reloaded when they change, without a restart.

A client certificate logs in:

1. as the user it is **pinned** to (`POST /users/{username}/certificates`), whoever
   issued it; or
2. with `MQTT_BROKER_TLS_CN_AUTH=true`, as the user named by its **common name**, if it
   was issued by an enabled trusted CA (`POST /trusted-cas`, or
   `MQTT_BROKER_TLS_CLIENT_CA_FILE`) and allows client authentication.

The user must exist and be enabled. A client that also sends a username must send the
same one. With `MQTT_BROKER_TLS_CLIENT_AUTH=optional` (the default) a client without an
accepted certificate can still log in with a password; with `required` it can't.
Certificates are checked against their validity dates.

## Rejecting old J2735 publishes

Set `MQTT_BROKER_J2735_MAX_AGE` and restart the broker. The default is empty.
Only listed message types are checked. Use comma-separated codes and positive
Go durations. Unknown codes, duplicate entries and invalid durations prevent startup.

```dotenv
MQTT_BROKER_J2735_MAX_AGE=BSM=2s,PSM=2s,SPAT=5s,SDSM=5s,TIM=30m
```

These values illustrate the syntax. Choose limits for the actual update rates
and clock accuracy. At publish time, the broker checks the generation time
before retaining or forwarding a message. A message exactly at the limit passes.
An empty retained publish still clears the topic. The freshness check runs
only at publish time. For retained TIMs, jpo-mec-deposit sets the MQTT 5
Message Expiry Interval to control removal after acceptance.

The broker recognizes `v1/g32/{geohash path}/{messageId}`,
`{TYPE}/unsigned/J2735/...` and `.../j2735/{TYPE}[/{packetId}]`. It reads
binary or hex UPER MessageFrames, the embedded frame in the provider's routed
protobuf, and the SHA-256 IEEE 1609.2 signedData profile with embedded
unsecuredData. It does not verify signatures. The decoder reads the frame
and fields through the clock. It does not validate the rest of the body.

| Clock | Supported codes | Interpretation |
| --- | --- | --- |
| Milliseconds within a minute | BSM, CCM, PSM | Use the most recent matching UTC minute, allowing one second of positive skew. Whole-minute replays cannot be distinguished. Use limits well below a minute. |
| Minute of year | MAP, CSR, EVA, NMEA, PDM, PVD, RSA, RTCM, TIM | Use the end of the indicated minute to avoid premature rejection. Infer the current or previous UTC year. |
| Minute of year and/or milliseconds | ICA, SPAT, SRM, SSM | Use available precision. A single SPAT intersection can refine the frame time. Multiple intersections use only the frame time. |
| Calendar time | PDRM, TAM, SDSM, MSCM, RUCCM, RUCRM, TLSM | Apply the encoded UTC offset when present. Assume UTC otherwise. RUCCM requires a single charger. |

Missing or unavailable clocks and unsupported envelopes pass through. An event's
start time, a TIM validity period and the provider's routing time do not establish
generation time. Keep the broker and sender clocks synchronized. This check
does not protect against forged timestamps or reject future dates.

Wills are checked when issued and again before delayed dispatch. Stale or
malformed Wills are discarded and recorded before retention or delivery.
An empty retained clear remains valid. Regional Will topics are validated at CONNECT.

At every QoS level, the broker disconnects publishers of rejected messages
without acknowledging, routing or retaining the publish. Existing retained
messages stay intact. MQTT 5 clients receive DISCONNECT with reason code
`0x83` (J2735 message age exceeded limit) or `0x99` (Invalid J2735 ASN.1 payload)
for a malformed frame, invalid clock encoding or `0x90` for a topic/type mismatch.
For MQTT 3.x, the broker closes the connection without sending a packet.
WARN logs include the client, topic and error without the payload.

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
restarts in `/data`; `full` keeps persistent sessions and queued messages too.

## Regional wide-area publishing

ETX-style regional topics carry a geohash as one topic level per character after a
prefix (`vzimp/1/Regional` by default, 8 geohash levels):

```text
vzimp/1/Regional/{g1}/{g2}/.../{g8}/{clientType}/{clientSubtype}/{vendorId}/{messageFormat}/{messageType}
```

A sender reaches a whole area by filling the last geohash levels with `-`:
`d/n/h/1/d/p/-/-` is the level-6 area `dnh1dp` (about 1.2 Ã— 0.6 km), and
`d/n/h/1/d/p/x/-` is the level-7 area `dnh1dpx` (about 150 m square). In MQTT `-` is
only a literal, so the broker adds the clients subscribed to any cell inside the area:

| Subscription | Level-6 publish `p/-/-` | Level-7 publish `p/x/-` |
| ------------ | ----------------------- | ----------------------- |
| One cell, `.../p/x/y/...` | yes | yes |
| A level-7 area, `.../p/x/+/...` (for example a 3Ã—3 grid of them) | yes | yes |
| `.../p/+/+/...` or `vzimp/1/Regional/#` | yes (MQTT matching) | yes (MQTT matching) |
| A cell or area outside, `.../q/...` or `.../p/z/+/...` | no | no |

- **One copy per client**, on the topic as published (with its `-` levels), however
  many of the client's subscriptions are inside the area. The rest of the topic must
  match the subscription as usual.
- **Publishing** needs a `PUBLISH` rule matching the topic with its `-` levels, such
  as `vzimp/1/Regional/d/n/h/1/d/p/#` or `vzimp/1/Regional/#`. Rights to single cells
  don't let a client publish to a whole area.
- **Receiving** needs a `SUBSCRIBE` rule that includes any cell of the area; a `DENY`
  rule refuses the message only if it covers the whole area. A client may also
  subscribe to the literal `.../p/-/-/...` topics of an area it may read.
- **Invalid topics** under the prefix are refused: each geohash level must be one
  geohash character or `-`, `-` may only fill the trailing levels, and at least
  6 geohash characters must remain. MQTT 5 clients at
  QoS 1 or 2 get reason code 0x90 (topic name invalid); other publishes are
  acknowledged and dropped.
- **Shared subscriptions** (`$share/...`) to single cells don't receive wide-area
  messages.

**Retained messages.** A retained wide-area message is sent to a new subscription to
any cell inside its area. Each session gets it once: a client that moves and
subscribes to new cells in the same area isn't sent it again, unless the message
changed. After reconnecting, the client gets it once more. For large-area messages
such as work-zone TIMs:

- give each message its own topic, with a unique last level such as the TIM's packet
  ID (`.../j2735/TIM/{packetId}`), since a topic holds one retained message, and
  subscribe with a filter ending in `#`;
- set the MQTT 5 Message Expiry Interval on each publish. For jpo-mec-deposit,
  leave broker TTL policies unset for these topics;
- publish an empty retained message to the same topic to remove one early.

## Settings

| Variable | Default | Meaning |
| -------- | ------- | ------- |
| `MQTT_BROKER_DATABASE_URL` | | Postgres URL. When empty, the standard `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD`, `PGSSLMODE` variables are used. |
| `MQTT_BROKER_ADMIN_TOKEN` | | Bearer token for the internal admin API. Empty turns it off. |
| `MQTT_BROKER_TCP_ADDRESS` | `:1883` | MQTT listener; empty turns it off. |
| `MQTT_BROKER_TLS_ADDRESS` | `:8883` | MQTT over TLS listener, started when a certificate is set. |
| `MQTT_BROKER_WS_ADDRESS` | | MQTT over WebSocket listener, e.g. `:8083`. |
| `MQTT_BROKER_ADMIN_ADDRESS` | `:8081` | Health, metrics and admin API. |
| `MQTT_BROKER_TLS_CERT_FILE`, `MQTT_BROKER_TLS_KEY_FILE` | | Server certificate (may include the chain) and key, PEM. |
| `MQTT_BROKER_TLS_CLIENT_CA_FILE` | | Extra CAs trusted for client certificates. |
| `MQTT_BROKER_TLS_CLIENT_AUTH` | `optional` | `none`, `optional` or `required`. |
| `MQTT_BROKER_TLS_CN_AUTH` | `false` | Log in by common name with certificates from trusted CAs. |
| `MQTT_BROKER_TLS_MIN_VERSION` | `1.2` | `1.2` or `1.3`. |
| `MQTT_BROKER_TLS_RELOAD_INTERVAL` | `1m` | How often to check the certificate files. |
| `MQTT_BROKER_ALLOW_ANONYMOUS` | `false` | Let clients without credentials in; they get the rules of `MQTT_BROKER_ANONYMOUS_ROLE` (`anonymous`). |
| `MQTT_BROKER_CONFIG_REFRESH_INTERVAL` | `5m` | Full reload even without notifications. |
| `MQTT_BROKER_CONFIG_DEBOUNCE` | `250ms` | Wait for related changes before reloading. |
| `MQTT_BROKER_STARTUP_DB_TIMEOUT` | `2m` | How long to wait for the database at start. |
| `MQTT_BROKER_PERSISTENCE` | `retained` | `none`, `retained` or `full`. |
| `MQTT_BROKER_DATA_DIR` | `/data` | Where persisted data is kept. |
| `MQTT_BROKER_PERSISTENCE_SYNC` | `false` | fsync every write (slower, survives power loss). |
| `MQTT_BROKER_MAX_CLIENTS` | `0` | Most clients connected at once; 0 is unlimited. |
| `MQTT_BROKER_MAX_PACKET_SIZE` | `1048576` | Largest packet, in bytes. |
| `MQTT_BROKER_J2735_MAX_AGE` | empty | Optional [per-type publish age limits](#rejecting-old-j2735-publishes). |
| `MQTT_BROKER_MAX_INFLIGHT` | `8192` | QoS 1 and 2 messages in flight per client. |
| `MQTT_BROKER_RECEIVE_MAXIMUM` | `1024` | MQTT 5 receive maximum. |
| `MQTT_BROKER_MAX_CLIENT_WRITES_PENDING` | `8192` | Messages queued for a slow client before new ones are dropped. |
| `MQTT_BROKER_MAX_SESSION_EXPIRY` | `86400` | Longest a disconnected persistent session is kept, in seconds. |
| `MQTT_BROKER_MAX_MESSAGE_EXPIRY` | `0` | Longest message expiry, in seconds; 0 is no limit. |
| `MQTT_BROKER_MAX_QOS` | `2` | Highest QoS granted. |
| `MQTT_BROKER_READ_BUFFER_SIZE`, `MQTT_BROKER_WRITE_BUFFER_SIZE` | `4096` | Per-client buffers, in bytes. |
| `MQTT_BROKER_SYS_TOPIC_INTERVAL` | `10` | Seconds between `$SYS` updates. |
| `MQTT_BROKER_REGIONAL_PREFIXES` | `vzimp/1/Regional` | Comma-separated prefixes of regional topics, each followed by 8 geohash levels; empty turns wide-area publishing off. |
| `MQTT_BROKER_LOG_LEVEL` | `info` | `debug`, `info`, `warn` or `error`. |
| `MQTT_BROKER_LOG_FORMAT` | `json` | `json` or `text`. |

## Monitoring

Port 8081 serves, without authentication:

- `GET /healthz`: the process is up;
- `GET /readyz`: configuration is loaded and the listeners are serving (the image's
  Docker health check);
- `GET /metrics`: Prometheus metrics, prefixed `mqtt_broker_`: clients, subscriptions,
  retained messages, message, packet and byte counters, `auth_attempts_total{method,result}`,
  `acl_denied_total{action}`, `retained_expired_total`, `config_reloads_total{result}`,
  `config_version`, and for regional topics `wide_area_publishes_total`,
  `wide_area_subscribers_added_total`, `wide_area_retained_total{result="sent"|"skipped"}` and
  `regional_publishes_rejected_total`.

## Develop

```bash
cd mqtt-broker
go vet ./...
go test -race ./...
docker build -t v2x-mqtt-broker .
```

### Test a running stack

[`scripts/`](scripts) holds end-to-end checks that run against the compose stack
(postgres, keycloak, v2x-app-api and mqtt-broker). They configure the broker through
v2x-app-api's admin endpoints as the local `admin` user, and run MQTT clients from the
`eclipse-mosquitto` and `python:3.12-slim` images on the compose network, so they need
only bash, curl and Docker. Run them from the repository root:

```bash
./mqtt-broker/scripts/run-all.sh             # everything; leaves the test configuration in place
./mqtt-broker/scripts/run-all.sh --cleanup   # and removes it at the end
./mqtt-broker/scripts/02-auth-acl.sh         # or one script at a time, after 01-setup.sh
```

| Script | Checks |
|--------|--------|
| `01-setup.sh` | Creates the `test-*` roles, users, a pinned certificate, a trusted CA and a retained policy; input validation |
| `02-auth-acl.sh` | Password login on MQTT 5, 3.1.1 and 3.1; refused logins; publish and subscribe rules; DENY rules |
| `03-certificates.sh` | TLS; pinned-certificate and common-name login; untrusted and mismatched certificates |
| `04-retained.sh` | Retained delivery, MQTT 5 publish expiry and optional policy expiry, listing and deleting through the API |
| `05-runtime.sh` | Status, clients, disconnecting a client, rule changes on live connections, disabling a user |
| `06-throughput.sh` | Runs [`throughput.py`](scripts/throughput.py): J2735 traffic (BSM, SPAT, MAP, TIM and more, as UPER bytes from [`scripts/j2735`](scripts/j2735)) on `v1/g32/{geohash}/{messageId}` topics at a fixed rate. Every message must arrive byte for byte; reports latency and broker counters. `--wide-rate` and `--grid` add wide-area TIMs and 3Ã—3 grid subscribers on `vzimp/1/Regional`. Pass `--help` for its options |
| `07-regional.sh` | Runs [`regional.py`](scripts/regional.py) with MQTT 5 and 3.1.1 clients: wide-area publishes reach 3Ã—3 level-7 and single-cell subscribers once each, ACL rules for areas, invalid topics refused, retained wide-area messages sent once per session, persistent sessions get messages published while offline. When the broker has a TLS certificate it also checks routing over TLS |
| `08-regional-restart.sh` | Restarts the broker between two `regional.py` phases: a retained wide-area TIM survives, and a persistent 3Ã—3 session is restored and receives a wide-area TIM published while it was offline. Runs the broker with `MQTT_BROKER_PERSISTENCE=full` for the test and puts the original setting back; other clients are disconnected for a few seconds |
| `cleanup.sh` | Removes everything the scripts created |

`03-certificates.sh` needs the broker started with a server certificate and common-name
login (`MQTT_BROKER_TLS_CERT_FILE`, `MQTT_BROKER_TLS_CN_AUTH=true`) and the matching
development certificates in `resources/mqtt-broker/certs` (`ca`, `server`, `client`, `cn`
and `rogue`, each a `.pem` and `.key`). Settings such as `API_URL`, `ADMIN_USER` and
`CERTS_DIR` are listed in [`scripts/lib.sh`](scripts/lib.sh).

The throughput check rejects duplicate publisher and sequence IDs as well as
incorrect delivery totals. MQTT 5 carries the ID in user properties. MQTT 3.1.1
uses a 12-byte benchmark header before the UPER sample, removed before byte
comparison. Use MQTT 5 for unmodified wire payloads.

The broker uses Go 1.26 and the [Mochi fork](https://github.com/usdot-fhwa-stol/server/tree/v2.7.9-v2x.2)
pinned in `go.mod`.
Its dependencies are permissively licensed: Mochi MQTT (MIT),
pgx (MIT), Prometheus client_golang (Apache-2.0), golang.org/x/crypto (BSD-3-Clause) and
Pebble (BSD-3-Clause).

### MQTT client IDs

For exact client lookup and disconnect, use GET or DELETE on
`/prd/v3/admin/broker/client?clientId={encodedId}`. URL-encode the entire ID
as a query value so slashes, spaces and plus signs survive routing.
The original path endpoints remain available for simple IDs.
