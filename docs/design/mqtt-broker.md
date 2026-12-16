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
    Admin[Admin / Bruno] -- "HTTPS, Keycloak JWT" --> API[v2x-app-api<br/>/prd/v3/admin/broker/**]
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
  and whenever the `LISTEN` connection reconnects, so a missed notification can't
  leave it stale for long. If a reload fails, the broker keeps the last good snapshot.
- **No database on the hot path.** Connect, publish and delivery checks read the
  in-memory snapshot. If Postgres goes down, connected clients keep working and new
  clients authenticate against the last snapshot.
- **Runtime path.** The broker's admin API (`:8081/api/v1/...`) is protected by a shared
  bearer token (`MQTT_BROKER_ADMIN_TOKEN`) and is not published outside the Docker
  network. The API passes the results through, adding Keycloak auth and audit logs.

## Authentication

Checked in this order when a client connects:

1. **Client certificate (TLS listener).** The leaf certificate must be within its
   validity period. Its SHA-256 fingerprint is looked up among pinned certificates. If
   none matches and `MQTT_BROKER_TLS_CN_AUTH=true`, the certificate must chain to an
   enabled trusted CA (from the database or `MQTT_BROKER_TLS_CLIENT_CA_FILE`) with the
   client-auth extended key usage, and its common name names the user. A username sent
   alongside must match. The TLS layer only requests the certificate
   (`RequestClientCert` / `RequireAnyClientCert`); the broker does the verification
   itself, so self-signed pinned certificates work and trusted CAs change without a
   restart.
2. **Username and password.** bcrypt hashes, compatible with Spring's
   `BCryptPasswordEncoder`, which the API uses to write them. Verified hashes are cached
   in memory as an HMAC of the password under a per-process random key, so reconnect
   storms don't cost a bcrypt each; the cache entry is dropped when the hash changes.
   bcrypt runs are capped at the CPU count. Unknown users cost the same time as wrong
   passwords.
3. **Anonymous**, only with `MQTT_BROKER_ALLOW_ANONYMOUS=true`; such clients get the
   rules of the `MQTT_BROKER_ANONYMOUS_ROLE` role.

Each authenticated client records a credential tag (a hash of its user's password
hash, enabled flag and pinned certificates). After every reload the broker disconnects
clients whose user was deleted or disabled or whose tag changed: changing a password
or unpinning a certificate takes effect immediately.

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
publisher's MQTT 5 message expiry interval still applies.

## Regional wide-area publishing

ETX lets a sender publish to a whole level-6 or level-7 geohash area by filling the
trailing geohash levels of a `vzimp/1/Regional/...` topic with `-`. The broker routes
these itself (`internal/regional`):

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
  wide-area topics the read check accepts any `SUBSCRIBE` rule that intersects the
  area's cells, unless a `DENY` rule covers the whole area.

Mochi only offered the subscriber hook for shared subscriptions and had no hook for
retained messages on subscribe, so the broker consumes a patched fork of Mochi v2.7.9
hosted in a separate repository and wired in via `mqtt-broker/go.mod`'s `replace`
directive. The patches are kept small (session ownership, routing/retained hooks,
QoS queue cleanup, and a data race fix) so they can be offered upstream, after which
the fork override can be removed.

## J2735 message freshness

Optional per-message-type age limits (`MQTT_BROKER_J2735_MAX_AGE`) reject stale or
malformed J2735 publishes before delivery (`internal/freshness`):

- **Decode-only UPER clock extraction.** A generated Go UPER decoder backed by a small
  emitted runtime (`third_party/asn1go-runtime`, `internal/freshness/wire`) extracts
  only the timestamp/clock fields needed to compute message age without full payload
  deserialization.
- **Enforcement and disconnect.** Publishes exceeding the configured age limit or
  failing envelope/clock validation are rejected with granular reason codes and
  disconnect the offending publisher.
- **Observability.** Rejection counters are exported via Prometheus (`mqtt_broker_*`)
  and recent rejection history is served through the internal admin API and surfaced
  by `v2x-app-api` under `/prd/v3/admin/broker/rejections`.

## Standalone admin UI

`mqtt-broker-ui/` provides a lightweight SvelteKit (`adapter-node`) web UI dedicated to
broker administration (status, clients, retained messages, roles/users/certificates,
retained policies, and metrics). API credentials stay server-side: the Node server
exchanges them at `/auth/token` via `/api/token` and proxies only allowlisted
`/api/broker/**` paths to `v2x-app-api`'s `/prd/v3/admin/broker/**` endpoints. It runs
as an opt-in Docker Compose service under the `mqtt-broker-ui` profile.

## Throughput and latency

- Authorization reads an immutable snapshot through an atomic pointer: no locks or
  database calls per message. Topic matching walks topic levels without allocating.
- Mochi gives every client its own reader and writer goroutines and an outbound queue
  (`MQTT_BROKER_MAX_CLIENT_WRITES_PENDING`); a slow subscriber drops its own messages
  rather than slowing others down (`mqtt_broker_messages_dropped_total`).
- Retained persistence is asynchronous by default (`MQTT_BROKER_PERSISTENCE_SYNC=false`).
  Sessions aren't persisted unless `MQTT_BROKER_PERSISTENCE=full`.
- The broker is a single node. Horizontal scaling (clustering or bridging) is out of
  scope for now; measure with your own message sizes and client counts before sizing it.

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

## Testing

- Go unit tests (`go test -race ./...`): topic matching and specificity, ACL
  compilation and substitution, retained expiry with a fake clock, authentication
  (password, certificate, CN, revocation), the admin API and settings.
- Java tests: topic filter and certificate validation, the admin service (Mockito and
  H2), the runtime client (MockRestServiceServer) and the controllers.
- [`012_add_mqtt_broker_test.sql`](../../resources/postgres/migrations/tests/012_add_mqtt_broker_test.sql)
  checks the migration against Postgres.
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
