# CV-MEC Kafka Producer

Sidecar service that reads active geofence payloads from PostgreSQL and publishes `GeoHashRoutedMsg` protobuf messages to Kafka (see [Publish loop](#publish-loop)). Cache invalidation uses PostgreSQL `LISTEN` on the `table_updates` channel (requires migration `008_setup_listen_notify.sql` or `init-db.sql` triggers).

## Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `POSTGRES_SERVER_URL` | `jdbc:postgresql://localhost:5432` | JDBC base URL (no database name) |
| `POSTGRES_DB` | `v2x_app_db` | Database name |
| `POSTGRES_USER` | `admin_user` | Database user |
| `POSTGRES_PASSWORD` | _(empty)_ | Database password |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka brokers |
| `SPRING_PROFILES_ACTIVE` | `default` | Set to `local` or `confluent` for profile-specific overrides. In Docker Compose, set via `KAFKA_PRODUCER_SPRING_PROFILES_ACTIVE` in `.env`. |
| `KAFKA_PRODUCER_RETAIN_MESSAGE_TYPES` | `TIM` | Comma-separated message types (`geofence_deployments.msg_type`) sent with `retain = true` (`kafka-producer.retain.message-types`) |
| `KAFKA_PRODUCER_RETAIN_REFRESH_INTERVAL` | `5m` | How often an unchanged retained message is sent again (`kafka-producer.retain.refresh-interval`) |

Topic name is configured under `kafka-producer.kafka.topics.geo-hash-routed-msg` (default: `topic.GeoHashRoutedMsg`).

## Message

`GeoHashRoutedMsg` ([`src/main/proto/GeoHashRoutedMsg.proto`](src/main/proto/GeoHashRoutedMsg.proto),
duplicated in jpo-mec-deposit with the same field numbers):

| # | Field | Meaning |
|---|-------|---------|
| 1 | `msgBytes` | The deployment's payload (UPER bytes) |
| 2 | `time` | When the message was sent |
| 3 | `geohash` | The geohash it is routed to |
| 4 | `retain` | `true` for the message types in `KAFKA_PRODUCER_RETAIN_MESSAGE_TYPES`. jpo-mec-deposit publishes them as MQTT retained messages on provider topics set to `retain`. A TIM topic that ends in a `packetId` level gets the TIM's packet ID there, so each TIM keeps its own retained copy |
| 5 | `expiresAt` | When a retained message stops being relevant: the deployment's `expires_at`. Unset when it has no end time. jpo-mec-deposit works out the MQTT 5 message expiry from it when it publishes. A time already passed (the epoch, on a clear) means "clear only" |

When a retained message is removed from the cache (its deployment was deleted,
deactivated or changed type, or its payload changed), the next publish cycle
first sends a **clear**: the removed message's own `msgBytes` and `geohash`, with
`retain = true` and `expiresAt` at the epoch. jpo-mec-deposit treats a retained
message whose `expiresAt` has passed as "clear only": it doesn't publish it, and
sends an empty retained message to that TIM's own topic (the packet ID comes
from the bytes). A changed payload is a clear for the old message followed by
the new one; when only `expires_at` changes, the new message replaces the old one
on the same topic and no clear is sent. Retained messages and clears are keyed by
geohash, so Kafka keeps them in order.

A deployment that reaches its `expires_at` gets no clear: its MQTT message
expiry already removes it from the broker. Clears are only known while the
service runs: a message removed while it was down is removed by its message
expiry instead.

## Publish loop

The cache is rebuilt from PostgreSQL at startup and on each `table_updates`
notification. The query leaves out inactive deployments and those past their
`expires_at`. Every second the loop:

1. drops cached messages whose deployment has reached its `expires_at`, so an
   expired deployment stops at once rather than when the API deactivates it
   (every `GEOFENCE_EXPIRATION_CLEANUP_INTERVAL`, 5 minutes by default);
2. sends a clear for each retained message removed from the cache (not for
   expired ones);
3. sends every message that isn't retained, as before;
4. sends each retained message only if it is new, has changed (payload or
   `expires_at`), or was last sent at least `KAFKA_PRODUCER_RETAIN_REFRESH_INTERVAL`
   ago. A rebuild with the same rows doesn't count as a change.

A retained message counts as sent only when Kafka acknowledges it, so a failed
send is retried on the next tick; a failed clear is queued again.

jpo-mec-deposit sends each message to every provider, so ETX and NMI, which
don't retain, also get the retained message types (TIMs) only on change and on
each refresh, not every second.

## Profiles

- **local** — `application-local.yaml` sets bootstrap servers to `localhost:9092`
- **confluent** — `application-confluent.yaml` enables SASL_SSL (set `CONFLUENT_KEY` and `CONFLUENT_SECRET`)

## Docker Compose

From the repository root (see root `sample.env`):

```bash
cp sample.env .env
# Set KAFKA_BOOTSTRAP_SERVERS to a broker reachable from Docker
COMPOSE_PROFILES=kafka-producer docker compose up -d postgres kafka-producer
```

## Build and run

```bash
cd kafka-producer
./gradlew bootRun
```

With the monorepo Postgres stack:

```bash
SPRING_PROFILES_ACTIVE=local \
POSTGRES_PASSWORD=change_me_123 \
./gradlew bootRun
```

## Tests

```bash
./gradlew test
```

Unit tests do not require a running Postgres or Kafka instance.
