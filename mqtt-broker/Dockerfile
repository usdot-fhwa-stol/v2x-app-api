# === Build ===
FROM golang:1.26 AS builder

WORKDIR /src

# Download modules in their own layer so source-only changes reuse it. The
# patched Mochi copy is a replace target, so it must be present first.
COPY go.mod go.sum ./
COPY third_party ./third_party
RUN go mod download

COPY cmd ./cmd
COPY internal ./internal

ARG VERSION=dev
RUN CGO_ENABLED=0 go build -trimpath \
        -ldflags="-s -w -X github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/broker.Version=${VERSION}" \
        -o /out/mqtt-broker ./cmd/mqtt-broker \
    && mkdir -p /out/data

# === Runtime ===
# Static, non-root image: no shell or package manager.
FROM gcr.io/distroless/static-debian12:nonroot

COPY --from=builder /out/mqtt-broker /mqtt-broker
# Retained messages (and sessions with MQTT_BROKER_PERSISTENCE=full) are kept here.
COPY --from=builder --chown=65532:65532 /out/data /data
VOLUME /data

# 1883 MQTT, 8883 MQTT over TLS, 8083 MQTT over WebSocket (off by default),
# 8081 health, metrics and the internal admin API (keep it off public networks).
EXPOSE 1883 8883 8083 8081

HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=3 CMD ["/mqtt-broker", "healthcheck"]

USER 65532:65532
ENTRYPOINT ["/mqtt-broker"]
