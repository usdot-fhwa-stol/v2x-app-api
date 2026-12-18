#!/usr/bin/env bash
# Regional wide-area publishing across a broker restart: a retained wide-area
# TIM must survive it, and a persistent session subscribed to a 3x3 grid must be
# restored (with the broker's regional index rebuilt from it) and receive a
# wide-area TIM published while it was offline.
#
# Persistent sessions survive a restart only with MQTT_BROKER_PERSISTENCE=full,
# so if the broker runs with another setting this script recreates it with
# "full" for the test and puts the original setting back afterwards. It
# restarts the broker, so other clients are disconnected for a few seconds.
source "$(dirname "$0")/lib.sh"

container=$(broker_container)
if [[ -z "$container" ]]; then
    echo "The mqtt-broker container isn't running. Start the stack with: docker compose up -d" >&2
    exit 1
fi
project=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}' "$container")
workdir=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$container")
compose() { (cd "$workdir" && docker compose -p "$project" "$@"); }
persistence=$(broker_env MQTT_BROKER_PERSISTENCE)

# wait_healthy NAME: waits up to 60 s for the broker container to report healthy
wait_healthy() {
    local label=$1 id status
    for _ in $(seq 60); do
        id=$(docker ps -q --filter label=com.docker.compose.service=mqtt-broker --filter "label=com.docker.compose.project=$project" | head -1)
        status=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null)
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

section "Broker persistence"
if [[ "$persistence" != full ]]; then
    echo "  MQTT_BROKER_PERSISTENCE is ${persistence:-unset}; recreating the broker with full for this test"
    MQTT_BROKER_PERSISTENCE=full compose up -d --no-build mqtt-broker >/dev/null 2>&1
    wait_healthy "broker running with MQTT_BROKER_PERSISTENCE=full" || { summary; exit 1; }
else
    pass "broker already runs with MQTT_BROKER_PERSISTENCE=full"
fi

section "Before the restart"
run_python regional.py --versions 5 --no-tls --phase before-restart

section "Restarting the broker"
compose restart mqtt-broker >/dev/null 2>&1
wait_healthy "broker restarted"

section "After the restart"
run_python regional.py --versions 5 --no-tls --phase after-restart

if [[ "$persistence" != full ]]; then
    section "Putting the broker's persistence setting back"
    compose up -d --no-build mqtt-broker >/dev/null 2>&1
    wait_healthy "broker running with MQTT_BROKER_PERSISTENCE=${persistence:-its default}"
fi
summary
