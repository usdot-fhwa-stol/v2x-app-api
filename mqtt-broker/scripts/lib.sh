#!/usr/bin/env bash
# shellcheck disable=SC2034 # variables here are used by the scripts that source this file
# Shared helpers for the MQTT broker test scripts. Sourced by the other scripts.
#
# The scripts talk to a running Docker Compose stack (postgres, keycloak,
# v2x-app-api, mqtt-broker):
# - configuration goes through v2x-app-api's admin endpoints (/prd/v3/admin/broker/**),
#   with a Keycloak token for an admin user;
# - MQTT clients are mosquitto_pub/mosquitto_sub from the eclipse-mosquitto image,
#   run on the compose network, so nothing needs installing.
#
# Settings (environment variables):
#   API_URL        v2x-app-api base URL            (default http://localhost:8080)
#   ADMIN_USER     Keycloak user with ROLE_ADMIN   (default admin, the local dev user)
#   ADMIN_PASS     its password                    (default 12345, the local dev password)
#   CERTS_DIR      dev certificates and keys       (default resources/mqtt-broker/certs)
#   BROKER_HOST    broker host on the compose network (default mqtt-broker)
#   PYTHON_IMAGE   image for throughput.py and regional.py (default python:3.12-slim)
#   PYTHON_API_URL v2x-app-api URL on the compose network, for those scripts (default http://v2x-app-api:8080)

set -uo pipefail

SCRIPTS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd "$SCRIPTS_DIR/../.." && pwd)

API_URL=${API_URL:-http://localhost:8080}
ADMIN_USER=${ADMIN_USER:-admin}
ADMIN_PASS=${ADMIN_PASS:-12345}
CERTS_DIR=${CERTS_DIR:-$REPO_ROOT/resources/mqtt-broker/certs}
BROKER_HOST=${BROKER_HOST:-mqtt-broker}
MOSQUITTO_IMAGE=${MOSQUITTO_IMAGE:-eclipse-mosquitto:2}
BROKER_API="$API_URL/prd/v3/admin/broker"

# Test identities, used by the scripts that source this file. Passwords are
# throwaway values for a local stack only.
OBU_USER=test-obu-1
OBU_PASS=test-obu-password-1
RSU_USER=test-rsu-1
RSU_PASS=test-rsu-password-1
MON_USER=test-monitor
MON_PASS=test-monitor-password-1
CN_USER=cn-user # the common name in certs/cn.pem

PASSES=0
FAILS=0
TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"; docker rm -f $(docker ps -aq --filter label=mqtt-broker-test) >/dev/null 2>&1' EXIT

# ---------------------------------------------------------------- reporting

section() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
pass() { local label=$1; printf '  \033[32mPASS\033[0m %s\n' "$label"; PASSES=$((PASSES + 1)); }
fail() { local label=$1 detail=${2:-}; printf '  \033[31mFAIL\033[0m %s\n' "$label"; [[ -n "$detail" ]] && printf '       %s\n' "$detail"; FAILS=$((FAILS + 1)); }

# expect_contains NAME PATTERN TEXT: passes when TEXT matches the grep pattern
expect_contains() { local label=$1 pattern=$2 text=$3;
    if grep -q -- "$pattern" <<<"$text"; then pass "$label"; else fail "$label" "wanted '$pattern', got: $(tr '\n' ' ' <<<"$text" | cut -c1-240)"; fi
}
# expect_absent NAME PATTERN TEXT: passes when TEXT doesn't match
expect_absent() { local label=$1 pattern=$2 text=$3;
    if grep -q -- "$pattern" <<<"$text"; then fail "$label" "did not want '$pattern'"; else pass "$label"; fi
}
expect_status() { local label=$1 expected=$2; # NAME EXPECTED
    if [[ "$HTTP_STATUS" = "$expected" ]]; then pass "$label"; else fail "$label" "HTTP $HTTP_STATUS (wanted $expected): $(cut -c1-240 <<<"$HTTP_BODY")"; fi
}

summary() {
    printf '\n\033[1m%s passed, %s failed\033[0m\n' "$PASSES" "$FAILS"
    [[ "$FAILS" -eq 0 ]]
}

# ---------------------------------------------------------------- REST API

TOKEN=""
# ensure_token: fetches an admin token once (call it outside $(...) so it sticks)
ensure_token() {
    if [[ -z "$TOKEN" ]]; then
        local body
        body=$(curl -s -X POST "$API_URL/auth/token" -H 'Content-Type: application/json' \
            -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
        TOKEN=$(sed -n 's/.*"access_token" *: *"\([^"]*\)".*/\1/p' <<<"$body")
        if [[ -z "$TOKEN" ]]; then
            echo "Could not get a token from $API_URL/auth/token: $(cut -c1-200 <<<"$body")" >&2
            exit 1
        fi
    fi
}

# api METHOD PATH [JSON]: calls the broker admin API; sets HTTP_STATUS and HTTP_BODY
api() {
    local method=$1 path=$2 data=${3:-}
    ensure_token
    local args=(-s -o "$TMP_DIR/body" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $TOKEN")
    if [[ -n "$data" ]]; then
        args+=(-H 'Content-Type: application/json' --data-binary "$data")
    fi
    HTTP_STATUS=$(curl "${args[@]}" "$BROKER_API$path")
    HTTP_BODY=$(cat "$TMP_DIR/body")
}

# json_pem FILE: a PEM file as a JSON string body (newlines escaped)
json_pem() { local file=$1; awk '{printf "%s\\n", $0}' "$file"; }

# urlencode TOPIC: a topic or filter as a query parameter value
urlencode() { local value=$1; sed 's|/|%2F|g; s|#|%23|g; s|+|%2B|g' <<<"$value"; }

# policy_ids FILTER_PATTERN: IDs of the retained message policies whose topic
# filter matches the grep pattern, one per line
policy_ids() { local pattern=$1;
    api GET /retained-policies
    grep -o "\"id\":[0-9]*,\"topicFilter\":\"$pattern\"" <<<"$HTTP_BODY" | sed 's/"id":\([0-9]*\).*/\1/'
}

# delete_retained FILTER: deletes every retained message matching the filter
delete_retained() { local filter=$1;
    local t
    api GET "/retained-messages?filter=$(urlencode "$filter")&limit=10000"
    for t in $(grep -o '"topic":"[^"]*"' <<<"$HTTP_BODY" | sed 's/"topic":"\(.*\)"/\1/'); do
        api DELETE "/retained-messages?topic=$(urlencode "$t")"
    done
}

# ---------------------------------------------------------------- MQTT clients

NETWORK=""
# ensure_network: finds the compose network the broker is on (once)
ensure_network() {
    if [[ -z "$NETWORK" ]]; then
        local id
        id=$(broker_container)
        if [[ -z "$id" ]]; then
            echo "The mqtt-broker container isn't running. Start the stack with: docker compose up -d" >&2
            exit 1
        fi
        NETWORK=$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' "$id" | awk '{print $1}')
    fi
}

# mqtt CMD ARGS...: runs mosquitto_pub or mosquitto_sub against the broker (TCP 1883
# unless the arguments say otherwise) and prints its output
mqtt() {
    local cmd=$1
    shift
    ensure_network
    docker run --rm -i --network "$NETWORK" -v "$CERTS_DIR:/certs:ro" "$MOSQUITTO_IMAGE" \
        "$cmd" -h "$BROKER_HOST" "$@" 2>&1
}

# sub_start NAME ARGS...: starts a background mosquitto_sub (prints with -v)
sub_start() {
    local name=$1
    shift
    ensure_network
    docker rm -f "$name" >/dev/null 2>&1
    docker run -d --name "$name" --label mqtt-broker-test --network "$NETWORK" -v "$CERTS_DIR:/certs:ro" \
        "$MOSQUITTO_IMAGE" mosquitto_sub -h "$BROKER_HOST" -v "$@" >/dev/null
    sleep 1.5
}
sub_output() { local container=$1; docker logs "$container" 2>&1; }
sub_running() { local container=$1; [[ "$(docker inspect -f '{{.State.Running}}' "$container" 2>/dev/null)" = true ]]; }
sub_stop() { local container=$1; docker rm -f "$container" >/dev/null 2>&1; }

# ---------------------------------------------------------------- Python scripts

PYTHON_IMAGE=${PYTHON_IMAGE:-python:3.12-slim}
PAHO_VERSION=${PAHO_VERSION:-2.1.0}
PYTHON_API_URL=${PYTHON_API_URL:-http://v2x-app-api:8080}

# run_python SCRIPT ARGS...: runs scripts/SCRIPT with paho-mqtt in a Python
# container on the compose network, against the broker and v2x-app-api there,
# and records a pass or fail
run_python() {
    local script=$1
    shift
    ensure_network
    docker run --rm --label mqtt-broker-test --network "$NETWORK" \
        -v "$SCRIPTS_DIR:/scripts:ro" -v "$CERTS_DIR:/certs:ro" \
        -e ADMIN_USER="$ADMIN_USER" -e ADMIN_PASS="$ADMIN_PASS" \
        -e PIP_ROOT_USER_ACTION=ignore -e PIP_DISABLE_PIP_VERSION_CHECK=1 -e PYTHONUNBUFFERED=1 \
        "$PYTHON_IMAGE" sh -c 'pip install -q "paho-mqtt==$0" && script=$1 && shift && exec python "/scripts/$script" "$@"' \
        "$PAHO_VERSION" "$script" --broker-host "$BROKER_HOST" --api-url "$PYTHON_API_URL" "$@"
    local status=$?
    [[ "$status" -eq 0 ]] && pass "$script $*" || fail "$script $*" "exit $status"
    return "$status"
}

# broker_container: the running mqtt-broker container's ID
broker_container() { docker ps -q --filter label=com.docker.compose.service=mqtt-broker | head -1; }

# broker_env NAME: a setting from the broker container's environment
broker_env() { local setting=$1;
    docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$(broker_container)" | sed -n "s/^$setting=//p"
}


# Configuration changes reach the broker within a second (Postgres NOTIFY + 250 ms debounce)
wait_for_reload() { sleep 1.5; }
