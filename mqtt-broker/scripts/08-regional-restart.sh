#!/usr/bin/env bash
# Regional wide-area publishing across a broker restart: a retained wide-area
# TIM must survive it and reach a new subscription to a 3x3 grid, which needs the
# broker's regional index rebuilt from storage.
#
# It restarts the broker, so other clients are disconnected for a few seconds.
# It is skipped under the same conditions as 07-regional.sh, and when the broker
# doesn't store retained messages (MQTT_BROKER_PERSISTENCE=none).
source "$(dirname "$0")/lib.sh"

container=$(broker_container)
if [[ -z "$container" ]]; then
    echo "The mqtt-broker container isn't running. Start the stack with: docker compose up -d" >&2
    exit 1
fi
started_at() { docker inspect --format '{{.State.StartedAt}}' "$container"; }

# wait_healthy NAME: waits up to 60 s for the broker container to report healthy
wait_healthy() {
    local label=$1 status
    for _ in $(seq 60); do
        status=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container" 2>/dev/null)
        if [[ "$status" = healthy ]] || [[ "$status" = running ]]; then
            sleep 2  # the broker loads its configuration from Postgres
            pass "$label"
            return 0
        fi
        sleep 1
    done
    fail "$label" "broker status: ${status:-missing}"
    return 1
}

section "Before the restart"
need_regional || { echo "  Skipped"; exit 0; }
if [[ "$(broker_env MQTT_BROKER_PERSISTENCE)" = none ]]; then
    echo "  The broker doesn't store retained messages: skipped"
    exit 0
fi
run_python regional.py --versions 5 --no-tls --phase before-restart

section "Restarting the broker"
started=$(started_at)
if ! output=$(docker restart "$container" 2>&1); then
    fail "broker restarted" "$output"
    summary
    exit 1
fi
wait_healthy "broker healthy after the restart" || { summary; exit 1; }
if [[ "$(started_at)" != "$started" ]]; then
    pass "broker restarted"
else
    fail "broker restarted" "the container has been running since $started"
    summary
    exit 1
fi

section "After the restart"
run_python regional.py --versions 5 --no-tls --phase after-restart
summary
