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
| `GET /status` | Version, uptime, client and message counters, configuration version. |
| `GET /metrics` | The broker's `mqtt_broker_` Prometheus samples as JSON. |
| `GET /clients`, `GET/DELETE /clients/{clientId}` | Connected clients and persistent sessions; DELETE disconnects and discards the session. |
| `GET/DELETE /retained-messages` | Lists retained messages (`filter`, `limit`, `includePayload`) or deletes one (`topic`). |
| `GET /rejections` | Recent [rejected J2735 publishes](#rejecting-old-j2735-publishes), newest first (`username`, `limit`). |
| `POST /reload` | Reloads configuration now (not normally needed). |

The runtime endpoints (`/status` and below) call the broker's internal admin API,
which needs the same `MQTT_BROKER_ADMIN_TOKEN` on both services.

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

## Rejecting old J2735 publishes

Set `MQTT_BROKER_J2735_MAX_AGE` in `.env`, then run `docker compose up -d mqtt-broker`
to recreate the container. `docker compose restart` keeps the old value. The default is
empty. Only listed message types are checked. Use comma-separated codes and positive
Go durations. Unknown codes, duplicate entries and invalid durations prevent startup.

```dotenv
MQTT_BROKER_J2735_MAX_AGE=BSM=2s,PSM=2s,SPAT=5s,SDSM=5s
```

These values illustrate the syntax. Choose limits for the actual update rates
and clock accuracy. Leave MAP and TIM without a limit until you have confirmed that their
timestamps are refreshed when an unchanged message is published again. Otherwise the
broker rejects messages that are still valid.

At publish time, the broker checks the generation time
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
| Milliseconds within a minute | BSM, CCM, PSM | Use the most recent matching UTC minute, allowing one second of positive skew. The computed age is always below 59 seconds, so a limit of `59s` or more prevents startup. Whole-minute replays cannot be distinguished. |
| Minute of year | MAP, CSR, EVA, NMEA, PDM, PVD, RSA, RTCM, TIM | Use the end of the indicated minute to avoid premature rejection. Infer the current or previous UTC year, allowing five minutes of positive skew. |
| Minute of year and/or milliseconds | ICA, SPAT, SRM, SSM | Use available precision. Without a minute, the row for milliseconds applies, so a limit of `59s` or more never rejects the message. A single SPAT intersection can refine the frame time. Multiple intersections use only the frame time. |
| Calendar time | PDRM, TAM, SDSM, MSCM, RUCCM, RUCRM, TLSM | Apply the encoded UTC offset when present. Assume UTC otherwise. RUCCM requires a single charger. |

Missing or unavailable clocks and unsupported envelopes pass through. An event's
start time, a TIM validity period and the provider's routing time do not establish
generation time. This check does not protect against forged timestamps.

Keep the broker and sender clocks synchronized. A message dated ahead of the
broker clock passes only within the allowance of its clock:

- **Minute of year:** up to five minutes ahead passes. Beyond that, the broker
  assigns the minute to the previous year and rejects the message as about one
  year old.
- **Milliseconds only:** up to one second ahead passes. Beyond that, the broker
  assigns the mark to the previous minute, so the age is just under one minute.
- **Calendar time:** a future date always passes.

Wills are checked when issued and again before delayed dispatch. Stale or
malformed Wills are discarded before retention or delivery and reported like rejected publishes.
An empty retained clear remains valid. Regional Will topics are validated at CONNECT.

A rejected message is not routed or retained, and existing retained messages stay
intact. What happens to the connection depends on the MQTT version:

| Client | QoS 0 | QoS 1 and 2 |
| --- | --- | --- |
| MQTT 5 | Message dropped without notice; connection stays open. | PUBACK or PUBREC with an error reason code; connection stays open. |
| MQTT 3.1 and 3.1.1 | Client disconnected at once. | Normal PUBACK or PUBREC, then the client is disconnected one second later. |

**Publishers that send for several devices must use MQTT 5.** MQTT 3 can't report an
error, so the broker has to disconnect the client. On a shared connection, such as the one
`jpo-mec-deposit` uses for many roadside units, one unit with a wrong clock would then
interrupt all the others. Don't limit the message types such a publisher sends until it
connects with MQTT 5: `jpo-mec-deposit` does so for a provider loaded from the API with
version `V5`, but its `MB_MQTT_*` settings always use MQTT 3.1.1. It should publish at QoS 1 or 2 if it needs to know about rejections.

MQTT 5 clients receive one of these reason codes in PUBACK or PUBREC:

| Code | Cause |
| --- | --- |
| `0x83` | The message is older than the limit. |
| `0x90` | The message type doesn't match the topic. |
| `0x99` | The envelope, frame or clock is malformed. |

The reason string holds the specific error, for example
`J2735 message age 3.701s exceeds 2s limit`. Use the code, not the text, to
identify the cause. The string is left out if it doesn't fit the client's Maximum Packet
Size. A client that stops reading for 10 seconds while the broker acknowledges a rejected
message is disconnected.

In the second before the disconnect, an MQTT 3 client can finish the QoS 2 handshake, and
its other messages are handled normally. It then has no reason to send the rejected message
again after it reconnects. The broker closes the connection without sending DISCONNECT.

**Alert on `mqtt_broker_j2735_publishes_rejected_total`.** It counts every rejection by
message type and reason. A wrong broker clock or too tight a limit rejects every message of
a type while the connections look healthy, and QoS 0 publishers aren't told.

WARN logs and `GET /rejections` show the client, topic and error without the payload. They
get at most one entry per client ID, topic and reason each minute, and at most 100 entries
per client ID and 10,000 in total each minute. Rejections beyond that are only counted. The
history keeps the last 200 entries.

The messages that [`06-throughput.sh`](#test-a-running-stack) sends have fixed generation
times. Before you run it, leave the message types it sends out of this setting, or
leave the setting empty.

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

## Regional wide-area publishing

Regional topics carry a geohash as one topic level per character after a prefix set in
`MQTT_BROKER_REGIONAL_PREFIXES`. The feature is off until a prefix is set. These examples
use the prefix `region/v1` and the default precisions, 6 to 8:

```text
region/v1/{g1}/{g2}/.../{g8}/{clientType}/{clientSubtype}/{vendorId}/{messageFormat}/{messageType}
```

A sender reaches a whole area by publishing to a shorter geohash:
`region/v1/d/n/h/1/d/p/{clientType}/...` is the level-6 area `dnh1dp` (about
1.2 × 0.6 km), and `region/v1/d/n/h/1/d/p/x/{clientType}/...` is the level-7 area
`dnh1dpx` (about 150 m square). MQTT matching doesn't deliver these to subscribers of
the cells inside the area, so the broker adds them:

| Subscription | Level-6 publish `.../p/...` | Level-7 publish `.../p/x/...` |
| ------------ | --------------------------- | ----------------------------- |
| One cell, `.../p/x/y/#` | yes | yes |
| A level-7 area, `.../p/x/+/#` (for example a 3×3 grid of them) | yes | yes |
| `.../p/#` or `region/v1/#` | yes (MQTT matching) | yes (MQTT matching) |
| Another level-6 area, `.../q/#` | no | no |
| Another level-7 area, `.../p/z/#` | yes | no |

**How a topic is read.** The levels after the prefix are the geohash up to the first
level that isn't exactly one lowercase geohash character
(`0123456789bcdefghjkmnpqrstuvwxyz`), and at most `MQTT_BROKER_REGIONAL_MAX_PRECISION`
of them. What follows is the rest of the topic. Publishes are refused when:

- the first level of the rest is empty or a single character. `.../p/7/TIM` could mean
  the rest `7/TIM` or the smaller area `p7`, and a mistyped cell such as `.../p/A/y/TIM`
  would otherwise reach the whole area `p`. Later levels can be anything;
- there are fewer than `MQTT_BROKER_REGIONAL_MIN_PRECISION` geohash levels.

MQTT 5 clients at QoS 1 or 2 get reason code 0x90 (topic name invalid); other publishes
are acknowledged and dropped. A connection whose Last Will has an invalid regional topic
is refused with 0x90, or with return code 5 (not authorized) on MQTT 3. Set the maximum
precision to the length of the deepest cells your clients use: longer geohashes are
refused.

A wide-area topic stands for a region: itself and the same topic with more geohash
levels, down to the cells. A subscription or rule applies to the message when it matches
any topic in that region. A `+` can stand for a geohash level or a level of the rest,
whichever matches.

- **One copy per client**, on the topic as published, however many of the client's
  subscriptions match.
- **Publishing** needs a `PUBLISH` rule that names the area or a larger one, such as
  `region/v1/d/n/h/1/d/p/#` or `region/v1/#`. Rights to cells don't let a client publish
  to the area around them, even rights to all its cells such as `.../p/+/#`. A `DENY`
  rule for any part of the area refuses the whole publish, because the message would
  reach the denied cells. Publish to smaller areas around them instead.
- **Receiving** needs at least one cell of the area that a `SUBSCRIBE` rule allows and
  no `DENY` rule covers, taking all rules together. A rule for the topic as published,
  or for a level between it and the cells, applies to all cells below that. The check
  stops after 4,096 areas and refuses the message, which takes hundreds of rules or many
  that mix `+` with geohash characters.
- **Shared subscriptions** (`$share/...`) get only what MQTT matching gives them, so
  those to single cells don't receive wide-area messages.

**Retained messages.** A retained wide-area message is sent to a new subscription to
any cell inside its area. Each connection gets it once: a client that moves and
subscribes to new cells in the same area isn't sent it again while it is the last
message the client received on that topic. It is sent again after the message changed,
was published with a later expiry, or was removed and published again, and after the
client received a non-retained message on that topic. The exception is a non-retained
message that the client's Receive Maximum holds back for more than 5 seconds. After
reconnecting, the client gets it once more. For large-area messages such as work-zone
TIMs:

- give each message its own topic, with a unique last level such as the TIM's packet
  ID (`.../j2735/TIM/{packetId}`), since a topic holds one retained message, and
  subscribe with a filter ending in `#`;
- set the MQTT 5 Message Expiry Interval on each publish. For jpo-mec-deposit,
  leave broker TTL policies unset for these topics;
- publish an empty retained message to the same topic to remove one early.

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
| `MQTT_BROKER_J2735_MAX_AGE` | empty | Optional [per-type publish age limits](#rejecting-old-j2735-publishes). |
| `MQTT_BROKER_MAX_INFLIGHT` | `8192` | QoS 1 and 2 messages in flight per client. |
| `MQTT_BROKER_RECEIVE_MAXIMUM` | `1024` | MQTT 5 receive maximum. |
| `MQTT_BROKER_MAX_CLIENT_WRITES_PENDING` | `8192` | Messages queued for a slow client before new ones are dropped. |
| `MQTT_BROKER_MAX_SESSION_EXPIRY` | `86400` | Longest a disconnected persistent session is kept, in seconds. |
| `MQTT_BROKER_MAX_MESSAGE_EXPIRY` | `0` | Longest message expiry, in seconds; 0 is no limit. |
| `MQTT_BROKER_MAX_QOS` | `2` | Highest QoS granted. |
| `MQTT_BROKER_READ_BUFFER_SIZE`, `MQTT_BROKER_WRITE_BUFFER_SIZE` | `4096` | Per-client buffers, in bytes. |
| `MQTT_BROKER_SYS_TOPIC_INTERVAL` | `10` | Seconds between `$SYS` updates. |
| `MQTT_BROKER_REGIONAL_PREFIXES` | | Comma-separated prefixes of regional topics, each followed by a geohash. They must not overlap. Empty turns wide-area publishing off. |
| `MQTT_BROKER_REGIONAL_MIN_PRECISION` | `6` | Geohash length of the largest area a publish may cover, 1 to 12. |
| `MQTT_BROKER_REGIONAL_MAX_PRECISION` | `8` | Geohash length of a cell, the smallest area; at least the minimum and at most 12. |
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
  `jwks_keys`, `jwks_age_seconds`, for regional topics `wide_area_publishes_total`,
  `wide_area_subscribers_added_total`, `wide_area_retained_total{result="sent"|"skipped"}` and
  `regional_publishes_rejected_total`, and for
  [J2735 age limits](#rejecting-old-j2735-publishes)
  `j2735_publishes_rejected_total{message_type,reason}`.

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

### Test a running stack

[`scripts/`](scripts) holds end-to-end checks that run against the compose stack
(postgres, keycloak, v2x-app-api and mqtt-broker). They configure the broker through
v2x-app-api's admin endpoints as the local `admin` user. MQTT clients log in with real
tokens: the scripts create temporary Keycloak users (`test-*`) and `v2x-mb` client roles
through Keycloak's admin API, sign the users in to v2x-app-api and exchange their tokens at
`POST /prd/v3/broker/token`. Run them against a test realm only.

MQTT clients and Python run in the `eclipse-mosquitto` and `python:3.12-slim` images on
the compose network, so the scripts need only bash, curl and Docker. On Windows, use Git
Bash or WSL. With the stack running, from the repository root:

```bash
./mqtt-broker/scripts/run-all.sh             # everything; leaves the test configuration in place
./mqtt-broker/scripts/run-all.sh --cleanup   # and removes it at the end
./mqtt-broker/scripts/02-auth-acl.sh         # or one script at a time, after 01-setup.sh
```

| Script | Checks |
|--------|--------|
| `01-setup.sh` | Creates the `test-*` roles, Keycloak users and a retained policy; input validation |
| `02-auth-acl.sh` | Token claims and lifetime; token login on MQTT 5, 3.1.1 and 3.1, and over TLS when it is on; logins and tokens that must be refused; publish and subscribe rules; DENY rules |
| `04-retained.sh` | Retained delivery, MQTT 5 publish expiry and optional policy expiry, listing and deleting through the API |
| `05-runtime.sh` | Status, clients, disconnecting a client, rule changes on live connections, the denylist, deleting a role |
| `06-throughput.sh` | Runs [`throughput.py`](scripts/throughput.py): J2735 traffic (BSM, SPAT, MAP, TIM and more, as UPER bytes from [`scripts/j2735`](scripts/j2735)) on `v1/g32/{geohash}/{messageId}` topics at a fixed rate. Every message must arrive byte for byte, at no less than 90% of `--rate` plus `--wide-rate` (see `--rate-tolerance`); reports latency and broker counters. `--wide-rate` and `--grid` add wide-area TIMs and 3×3 grid subscribers on the broker's first regional prefix. `--max-p99-ms` also sets a latency limit. Pass `--help` for its options |
| `07-regional.sh` | Skipped unless the broker has a regional prefix and the default precisions. Runs [`regional.py`](scripts/regional.py) with MQTT 5 and 3.1.1 clients: wide-area publishes reach 3×3 level-7 and single-cell subscribers once each, ACL rules for areas, invalid topics refused, retained wide-area messages sent once per session, persistent sessions get messages published while offline. When the broker has a TLS certificate it also checks routing over TLS |
| `08-regional-restart.sh` | Skipped like `07-regional.sh`. Restarts the broker between two `regional.py` phases: a retained wide-area TIM survives and reaches a new 3×3 grid subscription. Other clients are disconnected for a few seconds |
| `cleanup.sh` | Removes what the scripts created, by exact name |

To include TLS, create a certificate for local use before starting the stack. The key is
readable by every local user, because the broker's container runs as UID 65532:

```bash
mkdir -p resources/mqtt-broker/certs && cd resources/mqtt-broker/certs
MSYS_NO_PATHCONV=1 openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj /CN=mqtt-broker \
  -addext subjectAltName=DNS:mqtt-broker,DNS:localhost -keyout server.key -out server.pem
chmod 644 server.key
# and in .env:
#   MQTT_BROKER_TLS_CERT_FILE=/certs/server.pem
#   MQTT_BROKER_TLS_KEY_FILE=/certs/server.key
```

To run the regional checks, set `MQTT_BROKER_REGIONAL_PREFIXES=region/v1` in `.env`.

Settings such as `API_URL`, `ADMIN_USER` and `TLS_CA_FILE` are listed in
[`scripts/lib.sh`](scripts/lib.sh). New scripts can log in with its `broker_login` and
`mqtt`, or in Python with `BrokerUsers` from [`brokerapi.py`](scripts/brokerapi.py).

The throughput check rejects duplicate publisher and sequence IDs as well as
incorrect delivery totals. MQTT 5 carries the ID in user properties. MQTT 3.1.1
uses a 12-byte benchmark header before the UPER sample, removed before byte
comparison. Use MQTT 5 for unmodified wire payloads.

The broker uses Go 1.26 and the [Mochi fork](https://github.com/usdot-fhwa-stol/server/tree/v2.7.9-v2x.7)
pinned in `go.mod`.
Its dependencies are permissively licensed: Mochi MQTT (MIT),
pgx (MIT), Prometheus client_golang (Apache-2.0), golang-jwt (MIT), keyfunc (Apache-2.0) and
Pebble (BSD-3-Clause).

### MQTT client IDs

For exact client lookup and disconnect, use GET or DELETE on
`/prd/v3/admin/broker/client?clientId={encodedId}`. URL-encode the entire ID
as a query value so slashes, spaces and plus signs survive routing.
The original path endpoints remain available for simple IDs.
