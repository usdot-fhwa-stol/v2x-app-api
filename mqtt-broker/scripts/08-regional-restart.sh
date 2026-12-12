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

container=$(docker ps -q --filter label=com.docker.compose.service=mqtt-broker | head -1)
if [ -z "$container" ]; then
    echo "The mqtt-broker container isn't running. Start the stack with: docker compose up -d" >&2
    exit 1
fi
project=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}' "$container")
workdir=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$container")
compose() { (cd "$workdir" && docker compose -p "$project" "$@"); }
persistence=$(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$container" |
    sed -n 's/^MQTT_BROKER_PERSISTENCE=//p')

# wait_healthy NAME: waits up to 60 s for the broker container to report healthy
wait_healthy() {
    local id status
    for _ in $(seq 60); do
        id=$(docker ps -q --filter label=com.docker.compose.service=mqtt-broker --filter "label=com.docker.compose.project=$project" | head -1)
        status=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null)
        if [ "$status" = healthy ] || [ "$status" = running ]; then
            sleep 2  # the broker loads its configuration from Postgres
            pass "$1"
            return 0
        fi
        sleep 1
    done
    fail "$1" "broker status: ${status:-missing}"
    return 1
}

section "Broker persistence"
if [ "$persistence" != full ]; then
    echo "  MQTT_BROKER_PERSISTENCE is ${persistence:-unset}; recreating the broker with full for this test"
    MQTT_BROKER_PERSISTENCE=full compose up -d --no-build mqtt-broker >/dev/null 2>&1
    wait_healthy "broker running with MQTT_BROKER_PERSISTENCE=full" || { summary; exit 1; }
else
    pass "broker already runs with MQTT_BROKER_PERSISTENCE=full"
fi

STATE_DIR=$TMP_DIR
export REGIONAL_STATE_DIR=$STATE_DIR
bash "$SCRIPTS_DIR/07-regional.sh" --versions 5 --no-tls --phase before-restart && before=ok || before=failed
[ "$before" = ok ] && pass "before the restart" || fail "before the restart"

section "Restarting the broker"
compose restart mqtt-broker >/dev/null 2>&1
wait_healthy "broker restarted"

bash "$SCRIPTS_DIR/07-regional.sh" --versions 5 --no-tls --phase after-restart && after=ok || after=failed
[ "$after" = ok ] && pass "after the restart" || fail "after the restart"

if [ "$persistence" != full ]; then
    section "Putting the broker's persistence setting back"
    compose up -d --no-build mqtt-broker >/dev/null 2>&1
    wait_healthy "broker running with MQTT_BROKER_PERSISTENCE=${persistence:-its default}"
fi
summary
