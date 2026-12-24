# Vehicle-to-Everything Message Broker (V2X-MB) design

| | |
|---|---|
| **Status** | Design. Not yet implemented: `mqtt-broker/`, `mqtt-broker-ui/` and the paths referenced below don't exist on `develop`. |
| **Component** | New `mqtt-broker/` Go service, broker admin and token endpoints in v2x-app-api, Keycloak realm clients, migration 012 and the optional `mqtt-broker-ui/`. Mochi fork in [usdot-fhwa-stol/server](https://github.com/usdot-fhwa-stol/server). |
| **Implementation** | [#48](https://github.com/usdot-fhwa-stol/v2x-app-api/pull/48), [#49](https://github.com/usdot-fhwa-stol/v2x-app-api/pull/49) and [#54](https://github.com/usdot-fhwa-stol/v2x-app-api/pull/54)–[#62](https://github.com/usdot-fhwa-stol/v2x-app-api/pull/62), planned for ITSA. These drafts predate the Keycloak design and need rework; the Keycloak client and token exchange PR isn't open yet. |
| **Review** | Comment inline on the PR. |

## Goal

V2X-MB is the MQTT broker for v2x-app-api, released as open source with the rest of the
repository. It must support:

- authentication with JSON Web Tokens (JWTs) issued by Keycloak, for every client;
- role-based ACL rules for publishing and subscribing, with roles taken from the token;
- a denylist that blocks a subject (a Keycloak user) before its token
  expires;
- MQTT 5 and MQTT 3 (3.1 and 3.1.1);
- retained messages, with topics whose retained messages are deleted after a set time;
- low latency and high throughput.

It runs in a Docker container, keeps its configuration in the Postgres database the API
already uses, and is managed through the API's REST interface.

## Decisions

**Broker core: [Mochi MQTT](https://github.com/mochi-mqtt/server) v2, embedded in a small
Go service (`mqtt-broker/`).** Mochi is MIT-licensed, implements MQTT 3.1, 3.1.1 and 5
completely, and exposes hooks for authentication, authorization and retained messages,
which is everything this design needs to customise. Go gives a static, ~20 MB,
non-root container image, goroutine-per-connection I/O and low per-client memory.

Alternatives considered:

| Option | Why not |
| ------ | ------- |
| Eclipse Mosquitto (EPL-2.0/EDL-1.0) | Fast, but auth, ACL and retained expiry from Postgres need a C plugin; per-topic retained TTLs aren't supported. |
| EMQX | Recent releases moved from Apache-2.0 to the Business Source License, which is not an open-source license. |
| HiveMQ CE (Apache-2.0) | Java extension SDK; heavier image; Postgres-backed ACLs and retained TTLs would still be custom code. |
| VerneMQ (Apache-2.0) | Erlang plugins; small community now. |
| Broker inside the Spring Boot API (e.g. Moquette) | Couples MQTT traffic to API deploys, garbage collection pauses and scaling. |

All Go dependencies are permissive: Mochi (MIT), pgx (MIT), Prometheus client_golang
(Apache-2.0), [golang-jwt/jwt/v5](https://github.com/golang-jwt/jwt) (MIT),
[MicahParks/keyfunc/v3](https://github.com/MicahParks/keyfunc) (Apache-2.0), Pebble
(BSD-3-Clause, via Mochi's storage hook).

**Identity: Keycloak only.** The broker has no user, password or client certificate
store. It validates Keycloak JWTs locally, so a login needs no call to Keycloak, the API
or Postgres. The same Keycloak users sign in to the API and connect to the broker.

Alternatives considered:

| Option | Why not |
| ------ | ------- |
| Broker accounts in Postgres | A second set of credentials to issue, rotate and revoke, and password hashing on every connect. |
| Client certificates | Needs a certificate authority, enrolment on every device, and revocation handling. |
| Token introspection on every connect | Makes each login depend on Keycloak being reachable and fast. |
| Renewing tokens in-session with MQTT 5 re-authentication | `jpo-mec-deposit` uses Eclipse Paho Java 1.2.5, whose re-authentication sends a malformed AUTH packet. Deferred; see [Renewing tokens](#renewing-tokens). |
| A separate `client_credentials` client with 24-hour tokens for `jpo-mec-deposit` | Would keep publishing for about 23 hours of a Keycloak outage instead of about 45 minutes, but needs a second client, secret and token flow, direct access to Keycloak, and tokens that stay usable for a day if stolen. |

**Management: in v2x-app-api.** The admin endpoints sit beside the provider admin
endpoints under `/prd/v3/admin/broker/**`, secured by Keycloak (`ROLE_ADMIN`). The API
writes configuration to Postgres; the broker reads it. Runtime operations (clients,
retained messages, status) go from the API to the broker's internal admin API.

## Architecture

```mermaid
flowchart LR
    Admin[Admin / API client] -- "HTTPS, Keycloak JWT" --> API[v2x-app-api<br/>/prd/v3/admin/broker/**]
    API -- "JPA writes" --> PG[(Postgres<br/>mqtt_broker_* tables)]
    PG -- "NOTIFY mqtt_broker_config" --> Broker[V2X-MB<br/>Mochi MQTT]
    Broker -- "SELECT (snapshot)" --> PG
    API -- "HTTP + bearer token<br/>(internal network)" --> BrokerAdmin[V2X-MB :8081<br/>admin API, health, metrics]
    Apps[Mobile apps] -- "POST /prd/v3/broker/token" --> API
    API -- "token exchange (RFC 8693)<br/>as v2x-mb" --> KC[Keycloak<br/>v2x-app realm]
    Deposit[jpo-mec-deposit] -- "POST /prd/v3/broker/token" --> API
    Broker -. "background JWKS refresh" .-> KC
    Apps -- "MQTT 3/5 over TLS<br/>JWT as password" --> Broker
    Deposit -- "MQTT 5 over TLS<br/>JWT as password" --> Broker
    Broker --- Data[(/data<br/>retained messages,<br/>last good JWKS)]
```

- **Token path.** Mobile apps and `jpo-mec-deposit` use the same flow. They sign in to
  v2x-app-api as they do today, then call `POST /prd/v3/broker/token` to exchange their
  API token for a short-lived, broker-only token. Only the API talks to Keycloak on their
  behalf, so Keycloak stays off the public internet.
- **Database tables.** `mqtt_broker_roles`, `mqtt_broker_acl_rules`,
  `mqtt_broker_retained_policies` and a denylist of token subjects. There are no user or
  certificate tables: Keycloak decides who holds a role, Postgres decides what a role may do.
- **Configuration path.** Admin changes go through the API into the `mqtt_broker_*`
  tables. Statement-level triggers send a notification on `mqtt_broker_config`. The
  broker holds a dedicated `LISTEN` connection; on a notification it waits 250 ms for
  related changes, then loads every table in one read-only `REPEATABLE READ`
  transaction and swaps in a new immutable snapshot. It also reloads every 5 minutes
  and whenever the `LISTEN` connection reconnects, bounding worst-case snapshot
  staleness to 5 minutes when Postgres is reachable. A load that takes longer than 30
  seconds fails and is retried on the next reload. If a reload fails, the broker keeps
  the last good snapshot, increments the reload-failure metric (which operators alert
  on), and logs the error. Administrators verify that a change took effect via
  `GET /prd/v3/admin/broker/status` (which reports the active snapshot's load timestamp
  and counts) and `/readyz`.
- **No database on the hot path.** Connect, publish and delivery checks read the
  in-memory snapshot, and token signatures are checked against in-memory keys. If
  Postgres goes down, connected clients keep working and new clients are checked against
  the last snapshot.
- **Runtime path.** The broker's admin API (`:8081/api/v1/...`) is protected by a shared
  bearer token (`MQTT_BROKER_ADMIN_TOKEN`) and is not published outside the Docker
  network. The API passes the results through, adding Keycloak auth and audit logs.

## Authentication

**Listeners and transport security:** Plaintext TCP (`:1883`) is enabled by default for
local development and trusted internal networks; TLS (`:8883`) activates when
`MQTT_BROKER_TLS_CERT_FILE` and `MQTT_BROKER_TLS_KEY_FILE` are configured, and
WebSocket (`:8083`) is disabled by default (`MQTT_BROKER_WS_ADDRESS` empty). Production
deployments must require TLS for token logins (either via `:8883` or a TLS-terminating
proxy) and disable or firewall plaintext `:1883`: a token is a bearer credential, and a
stolen token works for up to an hour.

### Keycloak client

One new client, `v2x-mb`, in the existing `v2x-app` realm serves every MQTT client. The API
uses it for Standard Token Exchange (RFC 8693, Keycloak 26), and its tokens last about 1
hour.

- **Roles and exchange.** `v2x-mb` defines the broker roles as client roles. Each role
  has the same name as a row in `mqtt_broker_roles`. The API makes the exchange request
  with this client's credentials, not with `v2x-app-api`'s: the requesting client
  determines the token's `azp`, lifetime and scopes. Exchanging as `v2x-app-api` would
  give an 8-hour token that carries realm roles and personal data.
- **Publisher account.** `jpo-mec-deposit` keeps the Keycloak user it already signs in to
  the API with. That user must belong to `jpo-mec-deposit` alone and is given only the
  `v2x-mb` roles it needs to publish.
- **Token contents.** The client sets `fullScopeAllowed: false`, uses an explicit audience
  mapper for `aud: v2x-mb`, and uses a minimal scope with no realm roles, email or name.
- **Realm.** `bruteForceProtected` is set to `true`, because these accounts now also
  protect the broker. Repeated failed logins can then lock an account temporarily,
  including the publisher's, so its username should not be guessable.
- **Secret.** The `v2x-mb` client secret is a deployment secret that only the API holds.
  `check_keycloak_realm.py` is extended to cover it.
- **Existing deployments.** Keycloak skips the realm import when the realm already exists,
  so changing `realm.json` isn't enough. A script creates the client, scope, mappers and
  roles in a running realm.
- **Production mode.** Keycloak must run in production mode, not `start-dev`, once the
  broker depends on it.

The first time a user is given a `v2x-mb` role, their current API token doesn't yet name
`v2x-mb` as an audience. They may have to sign in to the API again before the exchange
succeeds. A user without any `v2x-mb` role can't get a broker token.

### How clients discover the broker

V2X-MB is listed in `GET /prd/v3/providers` like any other provider, with two additions:

- `mqtt.authType` is `KEYCLOAK_JWT`, a new `MqttAuthType` value.
- `tokenPath` is `/prd/v3/broker/token`. It is present only when the caller's API token
  carries a `v2x-mb` role. The provider list never contains a token.

The token endpoint returns `username`, `token` and `expiresIn` (seconds). The client sends
the first two as the MQTT username and password. See the
[provider design](mqtt-providers.md#52-mobile-endpoints) for example responses.

- **Migration.** `mqtt_providers.mqtt_auth_type` has a check constraint, so a migration
  must add the new value.
- **Rollout.** Enable the provider only after clients support `KEYCLOAK_JWT`.
  `jpo-mec-deposit` skips a provider whose auth type it doesn't know and keeps publishing
  to the others. The mobile app's handling of an unknown value must be checked first.
- **Two sets of rules.** `/prd/v3/providers/v2x-mb/acl-rules` and `message-topics` tell
  clients which topics to use; `mqtt_broker_acl_rules` is what the broker enforces. They
  are configured separately. Administrators must keep them consistent, or the broker
  refuses topics that the API told clients to use.

### Connecting

The client sends its JWT in the CONNECT password field, which works in MQTT 3.1, 3.1.1
and 5. MQTT 3 clients must also send a username, because those versions don't allow a
password without one. If a username is sent, it must equal the token's
`preferred_username`.

The broker accepts the connection only if every check passes:

1. **Signature**, against a key from Keycloak's JWKS (its published signing keys), with an
   allowed asymmetric algorithm.
2. **`iss`** equals the configured issuer.
3. **`exp`** is present and in the future; **`nbf`**, only if present, is in the past.
   Keycloak doesn't normally send `nbf`.
4. **`aud`** contains `v2x-mb`.
5. **`azp`** is `v2x-mb`.
6. **`sub`** is present and isn't on the denylist.
7. **`preferred_username`** matches the username pattern that is safe in a topic level.
8. **Roles.** Every name in `resource_access.v2x-mb.roles` exists in `mqtt_broker_roles`,
   and there is at least one. One unknown role rejects the login: ignoring it could drop a
   role whose `DENY` rules were meant to apply.

The broker clears the token from the connection's authentication data after checking it,
and never logs or stores it.

**Anonymous** access stays opt-in, only with `MQTT_BROKER_ALLOW_ANONYMOUS=true`, for
clients that send neither a username nor a token. They get the rules of the
`MQTT_BROKER_ANONYMOUS_ROLE` role. A login with an invalid token is never treated as
anonymous.

**Signing keys.** The broker refreshes the JWKS in the background and keeps the last good
copy in `/data`, so it can restart while Keycloak is down. A token with an unknown key ID
is rejected and triggers a rate-limited refresh in the background; CONNECT never waits for
Keycloak. (`keyfunc`'s default lookup for an unknown key does block, so it is turned off.)
The issuer and the JWKS URL are separate settings, because the issuer in the token is
often not an address the broker can reach, and the default `http://keycloak:8080` doesn't
resolve outside the Docker network.

### Session lifetime and revocation

- **Expiry.** A timer per session disconnects the client at its token's `exp`.
- **Denylist.** An entry holds a `sub` and an expiry time. Adding one through the API
  notifies the broker like any other configuration change. The broker then disconnects
  that subject's sessions and rejects its logins until the entry expires.
- **Disconnecting a client.** `DELETE /prd/v3/admin/broker/clients/{id}` only closes the
  connection. The client can reconnect at once with the same token.
- **Urgent revocation** takes two steps: add the subject to the denylist **and** disable
  the user in Keycloak. The denylist stops tokens already issued; disabling the account
  stops new ones. An entry must last at least as long as the `v2x-mb` token lifetime. For
  `jpo-mec-deposit`, disabling the user also stops its access to the API.
- **Role changes.** ACL rule edits apply immediately. Adding or removing a user's role in
  Keycloak applies from their next token.
- **During a Postgres outage** new denylist entries can't reach the broker. Disable the
  account in Keycloak and disconnect the client; a token already issued can still
  reconnect until its `exp` or until Postgres recovers.
- **Persistence.** The broker refuses to start with `MQTT_BROKER_PERSISTENCE=full`, because
  a session restored from disk would have no validated token behind it.

### Renewing tokens

A connection's token can't be replaced in the first release: the broker refuses AUTH
packets from every client, including MQTT 3 clients, for which AUTH isn't a valid packet.
A client renews by reconnecting with a new token:

- **Mobile apps** get a new token and reconnect before `exp`, at a random time within a
  window, so that clients that connected together don't all reconnect together. They close
  the old connection with a normal DISCONNECT so that their Will message isn't published.
- **`jpo-mec-deposit`** gets its token the same way but overlaps two connections, as
  described below.

MQTT 5 Enhanced Authentication (Mochi's `OnAuthPacket` hook) is a later addition that lets
clients renew in place. It needs a client library that supports it: Paho Java 1.2.5
doesn't, while HiveMQ MQTT Client 1.4.2 does if the broker returns the authentication
method in CONNACK.

### Publisher: `jpo-mec-deposit`

`jpo-mec-deposit` carries TIMs and will carry SPaT, MAP and SDSM, some of them at 10 Hz per
intersection. It drops non-retained messages while disconnected and doesn't replay them,
so it can't renew by disconnecting and reconnecting. It stays on Paho 1.2.5 and:

1. fetches a new 1-hour token from `POST /prd/v3/broker/token` every 15 minutes and keeps
   the newest, which every connect and automatic reconnect uses;
2. about 15 minutes before the current connection's token expires, opens a second
   connection with the newest token while the first keeps publishing;
3. once the second is connected, briefly holds new publishes and waits for the first
   connection's pending messages to be acknowledged, so that an older retained TIM can't
   arrive after, and overwrite, a newer one;
4. sends all publishes on the second connection, then closes the first with a normal
   DISCONNECT.

**The two connections must use distinct MQTT client IDs**, for example by alternating the
suffixes `-a` and `-b`. With the same ID, the broker would treat the second connection as a
session takeover and close the first before its messages drain. ACL rules that use
`${clientid}` must allow both IDs.

In a test with Paho 1.2.5 and the forked broker, five switches under load lost none of
3,016 messages, with a longest gap of about 5 ms.

**Sizing.** `jpo-mec-deposit` limits publishing to 100 messages per second per provider by
default (`MQTT_PUBLISH_RATE`) and allows 200 unacknowledged messages (`MAX_PENDING`, a
constant in `ProviderMqttClient`). Ten intersections sending SPaT at 10 Hz use the whole
rate before any MAP, SDSM or TIM. Before streaming SPaT or SDSM for several intersections,
set the rate from the expected total plus headroom, and size `MAX_PENDING` for that rate
multiplied by the longest acknowledgement delay to be tolerated: at 100 messages per
second, 200 covers 2 seconds.

### Keycloak or API outage

Getting a token needs both the API and Keycloak. Connected clients are unaffected until
their token expires.

| Client | Effect of an outage |
| ------ | ------------------- |
| Mobile apps | Can't get a new token. An app loses the broker when the outage outlasts its current token, at most about 1 hour. |
| `jpo-mec-deposit` | Can't get a new token. Its newest token is normally at most 15 minutes old, so it keeps publishing, including through reconnects, for at least about 45 minutes. After that, publishing stops for every intersection until the outage ends. |
| `jpo-mec-deposit`, restarted during the outage | Can't get a token, so can't publish. It already needs the API at startup to load its providers. |
| Broker, restarted during the outage | Accepts valid tokens using the JWKS copy in `/data`. |

Operators should alert when `jpo-mec-deposit` fails to renew its token, because about 45
minutes remain to restore service before live SPaT, MAP and SDSM stop.

## Authorization

A client's rules are the union of the rules of the roles in its token
(`resource_access.v2x-mb.roles`). Rules are compiled per client the first time they are
needed after each reload, and grouped by action and permission. `${username}` is replaced
by the token's `preferred_username` and `${clientid}` by the MQTT client ID. Session
ownership uses `sub`, which, unlike a username, never changes: a client can't take over a
session that belongs to another subject.

- **Publish:** allowed when an `ALLOW` filter matches the topic and no `DENY` filter
  does. A Will is checked at login, where its topic must also be free of wildcards, and
  again when it is published.
- **Subscribe:** allowed when an `ALLOW` filter covers the requested filter (every topic
  the filter matches is also matched by the rule) and no `DENY` filter covers it
  entirely. `$share/{group}/` is removed first.
- **Delivery:** Mochi asks again for every message delivered, so a subscription
  `a/#` with a `DENY` on `a/secret/#` doesn't receive `a/secret/x`, and rule changes
  apply to existing subscriptions at their next message, without reconnecting.
- **Invalid rules:** The API rejects them, but rows written directly to the database can
  still have a malformed filter, an unknown variable or an unknown action. Such an
  `ALLOW` rule is skipped with a warning. Such a `DENY` rule fails the whole reload, with
  an error naming the role and filter, because skipping it would open access; the broker
  keeps the last good snapshot, and one that is starting retries until
  `MQTT_BROKER_STARTUP_DB_TIMEOUT` and then exits with that error. Any permission other
  than exactly `ALLOW` denies.

A substituted value that is empty or contains `/`, `+`, `#` or NUL could widen a rule,
so such an `ALLOW` rule is dropped, and such a `DENY` rule is widened to `#` from that
level down. Usernames are checked at login against a pattern that is safe in a topic
level; client IDs are not, which this rule covers. Keycloak stores usernames in lowercase,
so topics that contain a username must use lowercase too.

## Retained messages

Mochi stores retained messages; with `MQTT_BROKER_PERSISTENCE=retained` (the default)
its Pebble storage hook keeps them in `/data` so they survive restarts.

For retained TIMs, leave broker policies unset and keep
`MQTT_BROKER_MAX_MESSAGE_EXPIRY=0` (no broker cap). jpo-mec-deposit sets the
MQTT 5 Message Expiry Interval to the remaining deployment time, capped by
`messageExpirySeconds`. Without an end time, the topic limit applies.
Mochi removes the retained message when the interval elapses. Early deletion
or a payload change triggers an explicit clear of the old topic.

kafka-producer sends active deployments at startup and on change. It does
not refresh unchanged TIMs. A short expiry can leave new subscribers without
an active TIM until the next update or producer restart. See the
[AV runbook](../AV_ENABLEMENT_RUNBOOK.md)
for an example.

Other publishers can use an optional broker policy. The most specific
matching filter wins (literal before `+` before `#`). Its TTL starts at
publication, including when policies change. The admin API reports the
earliest applicable deadline. Mochi enforces packet expiry, and the retention
hook schedules deletion only when the policy expires first or there is no
packet expiry.

## Regional wide-area publishing

Under configured regional prefixes, topics encode a geohash as one topic level per
character (for example `<prefix>/d/n/h/1/d/p/x/y`). A sender publishes to a wider
geographic area by publishing to a shorter geohash prefix (for example
`<prefix>/d/n/h/1/d/p` for a level-6 area, down to a configured minimum precision)
rather than repeating the publish for every deeper cell. Standard MQTT matching would
not deliver a shorter-prefix publish to clients subscribed only to deeper cell topics,
so the broker routes these itself (`internal/regional`):

- **Topics.** The levels after the prefix are the geohash up to the first level that
  isn't exactly one lowercase geohash character, and at most the configured maximum
  precision (the length of a cell). The first level after the geohash must be at least
  two characters long, since a single character could be read as part of the geohash.
  The broker refuses topics that break this rule or have fewer levels than the minimum
  precision. A wide-area topic then stands for one region: itself and the same topic at
  every deeper geohash down to the cells. Filters and rules apply to it when they match
  any topic in that region.
- **Subscribers.** A hook indexes regional subscriptions that specify deeper geohash
  levels under a configured prefix, grouped by their parent geohash prefixes. On a
  wide-area publish, it adds the indexed subscriptions whose cell filter falls within
  the published geohash prefix, after checking each against the client's current
  subscriptions. Mochi keys subscribers by client ID, so each client gets one copy, on
  the published topic. With 10,000 clients each subscribed to a 3×3 grid of level-7
  cells, selecting the subscribers of a level-6 publish takes about 0.3 ms.
- **Retained messages.** When a client subscribes to a cell, the hook also looks up
  retained messages on the ancestor geohash prefix topics that cover it. A per-session
  record of the retained wide-area messages sent (topic and payload hash, cleared on
  disconnect) keeps a moving client from receiving the same message again.
- **Authorization to receive.** Mochi checks each delivery against the published topic,
  so for wide-area topics the read check must verify that **at least one cell in the
  published region is effectively authorized** for the client after applying all `DENY`
  rules (not merely that some `ALLOW` rule intersects the region while no single `DENY`
  rule covers the entire region). For example, if a client has both `ALLOW` and `DENY`
  on cell A and no other permissions in region A–Z, delivery is denied. The check
  considers the union of `DENY` rules across all 32 possible children at each geohash
  level. It evaluates children that no rule names only once, and refuses the message if
  it can't decide within a fixed number of steps. A `DENY` rule that matches the
  published topic itself, such as `<prefix>/d/n/h/1/d/p/#`, refuses the message. An
  `ALLOW` rule that matches it counts as an `ALLOW` on every cell in the region, so
  `DENY` rules on all the cells still refuse the message. Both live and retained
  wide-area delivery paths must enforce this check and cover it in tests.
- **Authorization to publish.** An `ALLOW` rule must name the published area or a larger
  one; rules for deeper cells never add up to the area. A `DENY` rule that matches any
  topic in the region refuses the whole publish, because the message would reach the
  denied cells.

Mochi only offered the subscriber hook for shared subscriptions and had no hook for
retained messages on subscribe, so the broker imports the patched Mochi v2.7.9 fork at
[usdot-fhwa-stol/server](https://github.com/usdot-fhwa-stol/server) directly as
`github.com/usdot-fhwa-stol/server/v2` (pinned in `mqtt-broker/go.mod` to an immutable
release tag). Patches are kept minimal (session ownership,
routing/retained hooks, QoS queue cleanup, and a data race fix) and maintained by the
`v2x-app-api` maintainers, who track upstream Mochi security releases and cherry-pick
fixes until equivalent hooks land upstream and the fork can be dropped.

## J2735 message freshness

See [supported J2735 messages](SUPPORTED_MESSAGES.md) for message IDs, clock fields
and limits on timestamp precision.

Optional per-message-type age limits (`MQTT_BROKER_J2735_MAX_AGE`) reject stale or
malformed J2735 publishes before delivery (`internal/freshness`):

- **Decode-only UPER clock extraction.** A generated Go UPER decoder backed by a small
  emitted runtime (`third_party/asn1go-runtime`, `internal/freshness/wire`) extracts
  only the timestamp/clock fields needed to compute message age without full payload
  deserialization.
- **Enforcement.** A publish that exceeds its age limit or fails envelope or clock
  validation is never routed or retained. What happens to the connection depends on the
  MQTT version:

  | Client | QoS 0 | QoS 1 and 2 |
  | ------ | ----- | ----------- |
  | MQTT 5 | Message dropped; connection stays open. | PUBACK or PUBREC with an error reason code; connection stays open. |
  | MQTT 3.1 and 3.1.1 | Client disconnected. | Normal PUBACK or PUBREC, then the client is disconnected one second later. |

  MQTT 3 acknowledgements can't carry an error, so closing the connection is the only way
  to tell an MQTT 3 client that something is wrong. Acknowledging first keeps the client
  from sending the same message again after it reconnects.
- **Shared publishers must use MQTT 5.** `jpo-mec-deposit` forwards messages from many
  roadside units over one connection, so a disconnect caused by one unit with a wrong
  clock would interrupt every intersection. It must connect to V2X-MB with MQTT 5, as a
  provider loaded from the API with version `V5`; its `MB_MQTT_*` settings always use
  MQTT 3.1.1. It should publish at QoS 1 where it needs to know about refusals: it already
  counts them and keeps publishing. At QoS 0 an MQTT 5 client isn't told that a message was
  refused, so operators rely on the broker's metrics. Age limits must not be enabled for
  SPaT, MAP or SDSM streams until `jpo-mec-deposit` uses MQTT 5 and the broker keeps
  MQTT 5 connections open after a rejection.
- **Limits.** A wrong broker clock or too tight a limit rejects every message of that type,
  even though connections stay open. Operators should alert on the rejection rate. MAP and
  TIM should have no limit until it is confirmed that their timestamps are refreshed when
  an unchanged message is published again.
- **Observability.** Every rejection is counted in Prometheus (`mqtt_broker_*`). Logs and
  the rejection history record at most one entry per client, topic and reason each minute,
  so a client that stays connected can't flood them and a second faulty intersection is
  still visible. The history is served through the internal admin API and surfaced by
  `v2x-app-api` under `/prd/v3/admin/broker/rejections`.

## Standalone admin UI

`mqtt-broker-ui/` provides a lightweight SvelteKit (`adapter-node`) web UI dedicated to
broker administration (status, clients, retained messages, roles, ACL rules, retained
policies, the subject denylist, rejections, and metrics). Users and their role assignments
are managed in Keycloak. It runs as an opt-in Docker Compose service under the
`mqtt-broker-ui` profile.

**Authentication, token handling, and network exposure:**

- **Operator authentication required:** The UI must never hand out an upstream
  `ROLE_ADMIN` bearer token to unauthenticated callers. Operators must authenticate
  with their own Keycloak admin account (via OIDC / server-side login session backed by
  an `HttpOnly`, `Secure`, `SameSite=Lax` session cookie).
- **Upstream tokens stay server-side:** The SvelteKit server holds the operator's
  Keycloak access token in the server-side session and attaches
  `Authorization: Bearer ...` when proxying allowlisted `/api/broker/**` calls to
  `v2x-app-api`'s `/prd/v3/admin/broker/**` endpoints. No upstream bearer token is
  returned to browser JavaScript.
- **Session lifetime:** The session ends when the access token expires. The UI does not
  refresh tokens; the operator signs in again. The page then reloads all data, and
  unsaved edits are lost.
- **Auditability:** Because calls use the signed-in operator's Keycloak token rather
  than a shared service account, `v2x-app-api` audit logs (`created_by`, `updated_by`,
  and request logs) attribute every change to the individual administrator.
- **Network exposure:** Bind the UI to an internal management network or behind an
  authenticating HTTPS reverse proxy; do not expose it directly on the public internet.
  Compose publishes it on `127.0.0.1` by default.

## Throughput and latency

- Authorization reads an immutable snapshot through an atomic pointer: no locks or
  database calls per message. Topic matching walks topic levels without allocating.
- Mochi gives every client its own reader and writer goroutines and an outbound queue
  (`MQTT_BROKER_MAX_CLIENT_WRITES_PENDING`); a slow subscriber drops its own messages
  rather than slowing others down (`mqtt_broker_messages_dropped_total`).
- Retained persistence is asynchronous by default (`MQTT_BROKER_PERSISTENCE_SYNC=false`).
  Sessions are never persisted.
- Checking a token's RS256 signature takes about 25 µs, so reconnect storms are cheap for
  the broker.
- **Baseline acceptance targets** (verified with `mqtt-broker/scripts/throughput.py` on
  the target deployment host before production rollout): sustain target concurrent
  client count and publish/fan-out rate with 0 unexpected message drops under steady
  load, bounded RSS/goroutine count without growth over soak runs, and p99 end-to-end
  broker delivery latency within V2X operational budgets (e.g., < 50 ms on a local
  network).
- The broker is a single node. Horizontal scaling (clustering or bridging) is out of
  scope for now; restarts and upgrades incur brief broker downtime, and operators
  should measure with their own message sizes and client counts before sizing.

## Security

- The broker image is distroless and runs as a non-root user.
- The internal admin API is off unless `MQTT_BROKER_ADMIN_TOKEN` is set, compares the
  token in constant time, and should never be published outside the Docker network.
- The broker accepts only asymmetrically signed Keycloak tokens issued for it (`aud:
  v2x-mb`) through the `v2x-mb` client (`azp`). API tokens are rejected, and broker
  tokens carry no realm roles that would grant access to the API.
- The API must reject broker tokens (`azp: v2x-mb`) on every endpoint that requires a
  token, including `POST /prd/v3/broker/token`. Without this check, a broker token could
  call endpoints that need only a signed-in user, and a stolen one could be exchanged for
  new tokens. The check belongs in the API's JWT validators, not in individual endpoints.
- A leaked token works until its `exp` unless its subject is on the denylist. TLS is
  therefore required outside local development.
- Tokens and client secrets are never logged, stored in Postgres, or returned by an admin
  endpoint. Responses from `POST /prd/v3/broker/token` are sent with
  `Cache-Control: no-store`, and neither its request nor its response is written to the
  error log.
- Without any roles or rules, nobody can connect, and a role without rules can't publish
  or subscribe to anything.

## Operations

- Health: `/healthz` (process up), `/readyz` (configuration loaded and listeners up),
  used by the image's Docker health check.
- Metrics: Prometheus at `/metrics`, prefixed `mqtt_broker_`. Admins also get those
  `mqtt_broker_` samples as JSON from `GET /prd/v3/admin/broker/metrics`. Go and
  process metrics stay on the broker scrape. Listener byte and publish totals
  (`listener_*{listener}`) and `disconnects_total{reason}` use a fixed label set.
  Per-client publish, byte and drop totals are on the client admin record, not
  Prometheus labels. They last as long as the client's session.
- Logs: JSON (or text) via `log/slog`, with connection rejections at `info` and
  reasons such as `jwt_invalid`, `jwt_expired`, `jwt_bad_audience`, `jwt_bad_client`,
  `jwt_unknown_role`, `username_mismatch` and `subject_denied`. Metrics use the same fixed
  set of reasons. JWKS refresh failures and the age of the current key set are also
  exported, so operators can alert before a key rotation locks clients out.
- Server TLS certificate and key files are reloaded when they change.
- **Failure and recovery:**
  - *Single-node downtime:* Broker crashes, restarts, or upgrades disconnect active
    clients until the container restarts and clients reconnect.
  - *Broker restart:* With `MQTT_BROKER_PERSISTENCE=retained` (default), Pebble
    restores retained messages from `/data` on startup and reloads config from Postgres.
  - *Corrupted `/data` storage:* Stop the broker, wipe or recreate the
    `mqtt_broker_data` volume, start the broker, and restart `kafka-producer` to
    republish active retained TIM deployments from PostgreSQL.
  - *PostgreSQL outage:* Broker continues authenticating and routing using the last
    immutable snapshot; config changes, including denylist entries, resume automatically
    on reconnect.
  - *Keycloak or API outage:* See [Keycloak or API outage](#keycloak-or-api-outage).

## Testing

- Go unit tests (`go test -race ./...`): topic matching and specificity, ACL
  compilation and substitution (including regional effective-`DENY` precedence),
  retained expiry with a fake clock, the admin API and settings.
- Go authentication tests against a mock JWKS server: valid tokens, bad signatures and
  algorithms, `iss`, `exp`, optional `nbf`, `aud`, `azp`, unknown and missing roles,
  username mismatch, denylist on login and on live sessions, disconnect at `exp`, refused
  AUTH packets, key rotation, and a JWKS outage with and without a saved copy.
- Go freshness tests for each MQTT version and QoS: MQTT 5 connections stay open and later
  messages are delivered, MQTT 3 clients are acknowledged and disconnected, retained
  messages are unchanged, and reporting is limited per client, topic and reason.
- Java tests: topic filter validation, the token exchange endpoint, `tokenPath` with
  and without a `v2x-mb` role, rejection of broker tokens by the API, the admin service
  (Mockito and H2), the runtime client (MockRestServiceServer) and the controllers.
- End-to-end scripts get tokens from a real Keycloak and check their claims and lifetimes.
- `jpo-mec-deposit` tests: token refresh every 15 minutes, reconnect with the newest
  token, and overlapping connections under load with no lost or reordered messages.
- `resources/postgres/migrations/tests/012_add_mqtt_broker_test.sql` (added in the
  schema PR) checks migration 012 against Postgres.
- `mqtt-broker-ui/`: `svelte-check`, `vitest` (API helpers, sign-in and proxy routes, and
  the page), production `vite build`, and the Docker image build.

## Implementation plan (PR stack)

Work is split into focused, independently testable PRs stacked in dependency order
(Mochi v2.7.9 patches live in a separate fork repository):

1. **Design doc (`docs/mqtt-broker-design`)** — This design and rollout plan.
2. **Database schema (`feature/mqtt-broker-schema`)** — Migration 012 (roles, ACL rules, retained policies, subject denylist), `init-db.sql`, triggers, SQL tests. Migration 012 is unreleased and is edited in place, so test databases that already ran it must be reset.
3. **Config admin API (`feature/mqtt-broker-admin-api`)** — Java JPA models, repositories, admin service/controller for roles, ACL rules, retained policies and the denylist, OpenAPI.
4. **Broker core (`feature/mqtt-broker-core`)** — Go domain packages (`topic`, `acl`, `retention/policy`, `settings`, `snapshot`, `store`, `reload`, `tlsconf`) and `kcauth` (JWKS cache and token validation).
5. **Keycloak client and token exchange (new)** — `v2x-mb` client in `realm.json`, setup script for existing realms, `check_keycloak_realm.py`, `POST /prd/v3/broker/token`, an API JWT validator that rejects broker tokens, and the `KEYCLOAK_JWT` auth type, its migration and `tokenPath` in `GET /prd/v3/providers`.
6. **Broker hooks (`feature/mqtt-broker-hooks`)** — Mochi fork dependency and `auth`, `retention`, `clientstats`, and `metrics` hooks.
7. **Broker service (`feature/mqtt-broker-service`)** — Server wiring, internal `:8081` admin API, CLI entrypoint, Dockerfile, Compose service with issuer and JWKS settings, and CI.
8. **Runtime admin API (`feature/mqtt-broker-runtime-api`)** — Java `BrokerRuntimeClient`, runtime endpoints, Prometheus-to-JSON exposition, OpenAPI.
9. **E2E & throughput scripts (`feature/mqtt-broker-e2e-scripts`)** — Shell/Python verification harness with Keycloak token helpers, and J2735 fixtures under `mqtt-broker/scripts/`.
10. **Regional wide-area routing (`feature/mqtt-broker-regional-routing`)** — `internal/regional` subscriber/retained routing and deduplication.
11. **J2735 UPER codec (`feature/mqtt-broker-j2735-codec`)** — Emitted ASN.1 Go UPER runtime and generated clock-field decoders.
12. **J2735 freshness enforcement (`feature/mqtt-broker-j2735-freshness`)** — Opt-in age limits, per-message rejection for MQTT 5 and disconnect for MQTT 3, granular rejection codes, metrics, and runtime rejection history endpoint.
13. **Standalone admin UI (`feature/mqtt-broker-admin-ui`)** — `mqtt-broker-ui/` SvelteKit admin interface with server-side auth proxy and a denylist view.

Work outside or after the stack:

- **`jpo-mec-deposit`** (its own repository) — `KEYCLOAK_JWT` support, login through
  `POST /prd/v3/broker/token`, token refresh every 15 minutes, overlapping connections with
  distinct client IDs, and configurable sizing. Needed before it publishes to V2X-MB.
- **MQTT 5 re-authentication** — A separate PR after the admin UI, with its own tests.
