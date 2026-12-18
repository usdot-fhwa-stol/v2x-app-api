# Vehicle-to-Everything Message Broker (V2X-MB) design

## Goal

V2X-MB is the MQTT broker for v2x-app-api, released as open source with the rest of the
repository. It must support:

- username and password authentication;
- certificate-based authentication;
- role-based ACL rules for publishing and subscribing;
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
(Apache-2.0), golang.org/x/crypto (BSD-3-Clause), Pebble (BSD-3-Clause, via Mochi's
storage hook).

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
    Clients[MQTT clients] -- "MQTT 3/5 over TCP, TLS, WS" --> Broker
    Broker --- Data[(/data<br/>retained messages)]
```

- **Configuration path.** Admin changes go through the API into the `mqtt_broker_*`
  tables. Statement-level triggers send a notification on `mqtt_broker_config`. The
  broker holds a dedicated `LISTEN` connection; on a notification it waits 250 ms for
  related changes, then loads every table in one read-only `REPEATABLE READ`
  transaction and swaps in a new immutable snapshot. It also reloads every 5 minutes
  and whenever the `LISTEN` connection reconnects, bounding worst-case snapshot
  staleness to 5 minutes when Postgres is reachable. If a reload fails, the broker keeps
  the last good snapshot, increments the reload-failure metric (which operators alert
  on), and logs the error. Administrators verify that a change took effect via
  `GET /prd/v3/admin/broker/status` (which reports the active snapshot's load timestamp
  and counts) and `/readyz`.
- **No database on the hot path.** Connect, publish and delivery checks read the
  in-memory snapshot. If Postgres goes down, connected clients keep working and new
  clients authenticate against the last snapshot.
- **Runtime path.** The broker's admin API (`:8081/api/v1/...`) is protected by a shared
  bearer token (`MQTT_BROKER_ADMIN_TOKEN`) and is not published outside the Docker
  network. The API passes the results through, adding Keycloak auth and audit logs.

## Authentication

**Listeners and transport security:** Plaintext TCP (`:1883`) is enabled by default for
local development and trusted internal networks; TLS (`:8883`) activates when
`MQTT_BROKER_TLS_CERT_FILE` and `MQTT_BROKER_TLS_KEY_FILE` are configured, and
WebSocket (`:8083`) is disabled by default (`MQTT_BROKER_WS_ADDRESS` empty). Production
deployments carrying credentials or sensitive V2X payloads must require TLS (either via
`:8883` or a TLS-terminating proxy) and disable or firewall plaintext `:1883`.

Checked in this order when a client connects:

1. **Client certificate (TLS listener).** The leaf certificate must be within its
   validity period. Its SHA-256 fingerprint is looked up among pinned certificates. If
   none matches and `MQTT_BROKER_TLS_CN_AUTH=true`, the certificate must chain to an
   enabled trusted CA (from the database or `MQTT_BROKER_TLS_CLIENT_CA_FILE`) with the
   client-auth extended key usage, and its common name names the user. A username sent
   alongside must match. The TLS layer only requests the certificate
   (`RequestClientCert` / `RequireAnyClientCert`); the broker does the verification
   itself, so self-signed pinned certificates work and trusted CAs change without a
   restart. **No silent fallback on certificate failure:** if a client presents a
   certificate that is expired, untrusted, unknown, or mismatched with the username,
   authentication fails immediately rather than falling back to username/password.
   Password authentication on the TLS listener is used only when no client certificate
   is presented (`MQTT_BROKER_TLS_CLIENT_AUTH=optional`).
2. **Username and password.** bcrypt hashes, compatible with Spring's
   `BCryptPasswordEncoder`, which the API uses to write them. Verified hashes are cached
   in memory as an HMAC of the password under a per-process random key, so reconnect
   storms don't cost a bcrypt each; the cache entry is dropped when the hash changes.
   bcrypt runs are capped at the CPU count. Unknown users cost the same time as wrong
   passwords.
3. **Anonymous**, only with `MQTT_BROKER_ALLOW_ANONYMOUS=true`; such clients get the
   rules of the `MQTT_BROKER_ANONYMOUS_ROLE` role.

**Credential lifecycle and revocation:**

- **Reload-driven revocation:** Each authenticated session records a credential tag
  covering its user's password hash, enabled flag, pinned certificates, and (for
  CA-authenticated sessions) the authenticating trusted CA's fingerprint/enabled state.
  After every reload the broker disconnects clients whose user was deleted or disabled,
  whose password/pinned certs changed, or whose authenticating trusted CA was disabled
  or removed.
- **In-session certificate expiration:** Certificate-authenticated sessions record the
  leaf certificate's `NotAfter` timestamp on connect and are disconnected once the
  certificate expires, rather than staying connected indefinitely.
- **Revocation during PostgreSQL outage:** Because the broker preserves availability by
  continuing to serve from its last immutable snapshot while Postgres is unreachable,
  database-backed revocations cannot propagate until Postgres recovers. For urgent
  revocation during a database outage, administrators disconnect the active client
  directly via `DELETE /prd/v3/admin/broker/client?clientId={encodedId}` (and stop new logins once
  Postgres is restored).

## Authorization

A user's rules are the union of its roles' rules. Rules are compiled per client (with
`${username}` and `${clientid}` substituted) the first time they are needed after each
reload, and grouped by action and permission.

- **Publish:** allowed when an `ALLOW` filter matches the topic and no `DENY` filter
  does.
- **Subscribe:** allowed when an `ALLOW` filter covers the requested filter (every topic
  the filter matches is also matched by the rule) and no `DENY` filter covers it
  entirely. `$share/{group}/` is removed first.
- **Delivery:** Mochi asks again for every message delivered, so a subscription
  `a/#` with a `DENY` on `a/secret/#` doesn't receive `a/secret/x`, and rule changes
  apply to existing subscriptions at their next message, without reconnecting.

A substituted value that is empty or contains `/`, `+`, `#` or NUL could widen a rule,
so such an `ALLOW` rule is dropped, and such a `DENY` rule is widened to `#` from that
level down. Usernames are limited by a database check to characters that are safe in a
topic level; client IDs are not, which this rule covers.

## Retained messages

Mochi stores retained messages; with `MQTT_BROKER_PERSISTENCE=retained` (the default)
its Pebble storage hook keeps them in `/data` so they survive restarts.

A retention hook tracks, for every retained message, the policy that applies (the most
specific matching filter: at the first level where two filters differ, a literal beats
`+`, which beats `#`) and its deadline, `published + ttl`, in a min-heap. A single
goroutine sleeps until the next deadline and deletes the due messages, only if the
retained message on that topic is still the one that was scheduled. When policies
change, it rescans all retained messages and recomputes their deadlines from their
publish time.

Mochi's default 24-hour cap on message expiry would also delete retained messages, so
the broker sets it from `MQTT_BROKER_MAX_MESSAGE_EXPIRY` (0, no cap, by default). A
publisher's MQTT 5 message expiry interval still applies (taking the shorter of the
MQTT 5 expiry and any configured broker policy TTL).

**Interaction with `kafka-producer` and TIM deployments:** `kafka-producer` publishes
retained TIM messages only when a deployment is created, changes, or on producer
startup (it does not periodically republish unchanged retained messages), and clears
them with an empty retained payload when the deployment expires. Consequently, a fixed
broker TTL shorter than an active TIM's lifetime would evict the retained message while
the deployment is still active, leaving new subscribers without it until the next
change or producer restart. Therefore:

- **Safe default for TIM topics:** Do not configure a fixed broker retained TTL policy
  on TIM topics (leave them without a broker TTL policy so lifecycle is governed by
  deployment expiration clears and/or per-message MQTT 5 `MessageExpiryInterval`
  derived from deployment end time). Reserve broker retained TTL policies for topics
  whose publishers do not emit explicit clears or per-message expiry.
- **Recovery:** If retained TIMs are lost (for example, after a misconfigured TTL or
  wiped `/data` storage), restarting `kafka-producer` republishes all active retained
  deployments from PostgreSQL.

## Regional wide-area publishing

Regional topics let a sender publish to a whole level-6 or level-7 geohash area by
filling trailing geohash levels with `-` (under configured regional prefixes). The
broker routes these itself (`internal/regional`):

- **Subscribers.** A hook keeps an index of the subscriptions MQTT matching would
  miss: filters with a literal geohash character at level 7 or 8, grouped by their
  level-6 area. For a wide-area publish it adds the indexed subscriptions in the area
  whose filter intersects the area's cells, after checking each against the client's
  current subscriptions. Mochi keys subscribers by client ID, so each client gets one
  copy, on the published topic. With 10,000 clients each subscribed to a 3×3 grid of
  level-7 cells, selecting the subscribers of a level-6 publish takes about 0.3 ms.
- **Retained messages.** When a client subscribes to a cell, the hook also looks up
  retained messages on the `-` topics of the areas around it. A per-session record of
  the retained wide-area messages sent (topic and payload hash, cleared on disconnect)
  keeps a moving client from receiving the same message again.
- **Authorization.** Mochi checks each delivery against the published topic, so for
  wide-area topics the read check must verify that **at least one cell in the published
  region is effectively authorized** for the client after applying all `DENY` rules
  (not merely that some `ALLOW` rule intersects the region while no single `DENY` rule
  covers the entire region). For example, if a client has both `ALLOW` and `DENY` on
  cell A and no other permissions in region A–Z, delivery is denied. The check considers the union of DENY rules across all 32 possible children at each wildcard level. Both live and
  retained wide-area delivery paths must enforce this check and cover it in tests.

Mochi only offered the subscriber hook for shared subscriptions and had no hook for
retained messages on subscribe, so the broker imports the patched Mochi v2.7.9 fork at
[usdot-fhwa-stol/server](https://github.com/usdot-fhwa-stol/server) directly as
`github.com/usdot-fhwa-stol/server/v2` (pinned in `mqtt-broker/go.mod` to an immutable
release tag such as `v2.7.9-v2x.2`). Patches are kept minimal (session ownership,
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
- **Enforcement and disconnect.** Publishes exceeding the configured age limit or
  failing envelope/clock validation are rejected with granular reason codes and
  disconnect the offending publisher. Will messages are checked at disconnect and again at delayed dispatch before retention or delivery.
- **Observability.** Rejection counters are exported via Prometheus (`mqtt_broker_*`)
  and recent rejection history is served through the internal admin API and surfaced
  by `v2x-app-api` under `/prd/v3/admin/broker/rejections`.

## Standalone admin UI

`mqtt-broker-ui/` provides a lightweight SvelteKit (`adapter-node`) web UI dedicated to
broker administration (status, clients, retained messages, roles/users/certificates,
retained policies, and metrics). It runs as an opt-in Docker Compose service under the
`mqtt-broker-ui` profile.

**Authentication, token handling, and network exposure:**

- **Operator authentication required:** The UI must never hand out an upstream
  `ROLE_ADMIN` bearer token to unauthenticated callers. Operators must authenticate
  with their own Keycloak admin account (via OIDC / server-side login session backed by
  an `HttpOnly`, `Secure`, `SameSite=Lax` session cookie).
- **Upstream tokens stay server-side:** The SvelteKit server holds the operator's
  Keycloak token in the server-side session (refreshing it server-side) and attaches
  `Authorization: Bearer ...` when proxying allowlisted `/api/broker/**` calls to
  `v2x-app-api`'s `/prd/v3/admin/broker/**` endpoints. No upstream bearer token is
  returned to browser JavaScript.
- **Auditability:** Because calls use the signed-in operator's Keycloak token rather
  than a shared service account, `v2x-app-api` audit logs (`created_by`, `updated_by`,
  and request logs) attribute every change to the individual administrator.
- **Network exposure:** Bind the UI to an internal management network or behind an
  authenticating HTTPS reverse proxy; do not expose it directly on the public internet.

## Throughput and latency

- Authorization reads an immutable snapshot through an atomic pointer: no locks or
  database calls per message. Topic matching walks topic levels without allocating.
- Mochi gives every client its own reader and writer goroutines and an outbound queue
  (`MQTT_BROKER_MAX_CLIENT_WRITES_PENDING`); a slow subscriber drops its own messages
  rather than slowing others down (`mqtt_broker_messages_dropped_total`).
- Retained persistence is asynchronous by default (`MQTT_BROKER_PERSISTENCE_SYNC=false`).
  Sessions aren't persisted unless `MQTT_BROKER_PERSISTENCE=full`.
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
- The API never returns password hashes. Request bodies under
  `/prd/v3/admin/broker/users/**` are never cached for, or written to, the error log.
  The API rejects passwords shorter than `MQTT_BROKER_MIN_PASSWORD_LENGTH` (12) or longer
  than bcrypt's 72-byte limit, and certificate uploads that contain a private key.
- Without any users or rules, nobody can connect, and a user without roles can't
  publish or subscribe to anything.

## Operations

- Health: `/healthz` (process up), `/readyz` (configuration loaded and listeners up),
  used by the image's Docker health check.
- Metrics: Prometheus at `/metrics`, prefixed `mqtt_broker_`. Admins also get those
  `mqtt_broker_` samples as JSON from `GET /prd/v3/admin/broker/metrics`. Go and
  process metrics stay on the broker scrape. Listener byte and publish totals
  (`listener_*{listener}`) and `disconnects_total{reason}` use a fixed label set.
  Per-client publish, byte and drop totals are on the client admin record, not
  Prometheus labels.
- Logs: JSON (or text) via `log/slog`, with connection rejections at `info` and
  reasons such as `bad_password` or `unknown_certificate`.
- TLS certificate and key files are reloaded when they change.
- **Failure and recovery:**
  - *Single-node downtime:* Broker crashes, restarts, or upgrades disconnect active
    clients until the container restarts and clients reconnect.
  - *Broker restart:* With `MQTT_BROKER_PERSISTENCE=retained` (default), Pebble
    restores retained messages from `/data` on startup and reloads config from Postgres.
  - *Corrupted `/data` storage:* Stop the broker, wipe or recreate the
    `mqtt_broker_data` volume, start the broker, and restart `kafka-producer` to
    republish active retained TIM deployments from PostgreSQL.
  - *PostgreSQL outage:* Broker continues authenticating and routing using the last
    immutable snapshot; config changes resume automatically on reconnect.

## Testing

- Go unit tests (`go test -race ./...`): topic matching and specificity, ACL
  compilation and substitution (including regional effective-`DENY` precedence),
  retained expiry with a fake clock, authentication (password, certificate, CN,
  revocation, CA removal, cert expiration), the admin API and settings.
- Java tests: topic filter and certificate validation, the admin service (Mockito and
  H2), the runtime client (MockRestServiceServer) and the controllers.
- `resources/postgres/migrations/tests/012_add_mqtt_broker_test.sql` (added in the
  schema PR) checks migration 012 against Postgres.
- `mqtt-broker-ui/`: `svelte-check`, `vitest` (`brokerApi.test.ts`), and production
  `vite build`.

## Implementation plan (PR stack)

Work is split into focused, independently testable PRs stacked in dependency order
(Mochi v2.7.9 patches live in a separate fork repository):

1. **Design doc (`docs/mqtt-broker-design`)** — This design and rollout plan.
2. **Database schema (`feature/mqtt-broker-schema`)** — Migration 012, `init-db.sql`, triggers, SQL tests.
3. **Config admin API (`feature/mqtt-broker-admin-api`)** — Java JPA models, repositories, admin service/controller, OpenAPI.
4. **Broker core (`feature/mqtt-broker-core`)** — Go domain packages (`topic`, `acl`, `retention/policy`, `settings`, `snapshot`, `store`, `reload`, `tlsconf`).
5. **Broker hooks (`feature/mqtt-broker-hooks`)** — Mochi fork dependency and `auth`, `retention`, `clientstats`, and `metrics` hooks.
6. **Broker service (`feature/mqtt-broker-service`)** — Server wiring, internal `:8081` admin API, CLI entrypoint, Dockerfile, Compose service, and CI.
7. **Runtime admin API (`feature/mqtt-broker-runtime-api`)** — Java `BrokerRuntimeClient`, runtime endpoints, Prometheus-to-JSON exposition, OpenAPI.
8. **E2E & throughput scripts (`feature/mqtt-broker-e2e-scripts`)** — Shell/Python verification harness and J2735 fixtures under `mqtt-broker/scripts/`.
9. **Regional wide-area routing (`feature/mqtt-broker-regional-routing`)** — `internal/regional` subscriber/retained routing and deduplication.
10. **J2735 UPER codec (`feature/mqtt-broker-j2735-codec`)** — Emitted ASN.1 Go UPER runtime and generated clock-field decoders.
11. **J2735 freshness enforcement (`feature/mqtt-broker-j2735-freshness`)** — Opt-in age limits, publisher disconnect, granular rejection codes, metrics, and runtime rejection history endpoint.
12. **Standalone admin UI (`feature/mqtt-broker-admin-ui`)** — `mqtt-broker-ui/` SvelteKit admin interface with server-side auth proxy.
