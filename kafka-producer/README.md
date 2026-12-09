# CV-MEC Kafka Producer

Sidecar service that reads active geofence payloads from PostgreSQL and publishes `GeoHashRoutedMsg` protobuf messages to Kafka at 1 Hz. Cache invalidation uses PostgreSQL `LISTEN` on the `table_updates` channel (requires migration `008_setup_listen_notify.sql` or `init-db.sql` triggers).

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

Topic name is configured under `kafka-producer.kafka.topics.geo-hash-routed-msg` (default: `topic.GeoHashRoutedMsg`).

## Message

`GeoHashRoutedMsg` ([`src/main/proto/GeoHashRoutedMsg.proto`](src/main/proto/GeoHashRoutedMsg.proto),
duplicated in jpo-mec-deposit with the same field numbers):

| # | Field | Meaning |
|---|-------|---------|
| 1 | `msgBytes` | The deployment's payload (UPER bytes) |
| 2 | `time` | When the message was sent |
| 3 | `geohash` | The geohash it is routed to |
| 4 | `retain` | `true` for the message types in `KAFKA_PRODUCER_RETAIN_MESSAGE_TYPES`. jpo-mec-deposit publishes them as MQTT retained messages on provider topics set to `retain` (AV's TIM topic), so the last one per geohash wins |
| 5 | `expiresAt` | When a retained message stops being relevant: the deployment's `expires_at`. Unset when it has no end time. jpo-mec-deposit works out the MQTT 5 message expiry from it when it publishes |

When a geohash that had a retained message no longer has one (its deployment
was removed, deactivated or changed type), the next publish cycle first sends
one message for that geohash with `retain = true` and empty `msgBytes`, which
tells jpo-mec-deposit to clear the retained copy on the broker. Retained
messages and these clears are keyed by geohash, so Kafka keeps them in order.
Clears are only known while the service runs: a geohash removed while it was
down is cleared by its message expiry instead.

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
