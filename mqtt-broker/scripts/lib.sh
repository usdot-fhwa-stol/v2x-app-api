#!/usr/bin/env bash
# shellcheck disable=SC2034 # variables here are used by the scripts that source this file
# Shared helpers for the MQTT broker test scripts. Sourced by the other scripts.
#
# The scripts talk to a running Docker Compose stack (postgres, keycloak,
# v2x-app-api, mqtt-broker):
# - configuration goes through v2x-app-api's admin endpoints (/prd/v3/admin/broker/**),
#   with a Keycloak token for an admin user;
# - MQTT clients log in with real tokens. brokerapi.py makes temporary Keycloak users
#   (test-*) with v2x-mb client roles, signs them in to v2x-app-api and exchanges their
#   API tokens at POST /prd/v3/broker/token. The tokens are kept in files in a private
#   temporary folder, never in arguments or output;
# - MQTT clients are mosquitto_pub/mosquitto_sub from the eclipse-mosquitto image, and
#   Python scripts run in a python image, both on the compose network, so nothing needs
#   installing.
#
# Settings (environment variables):
#   API_URL        v2x-app-api base URL            (default http://localhost:8080)
#   ADMIN_USER     Keycloak user with ROLE_ADMIN   (default admin, the local dev user)
#   ADMIN_PASS     its password                    (default 12345, the local dev password)
#   KEYCLOAK_ADMIN, KEYCLOAK_ADMIN_PASSWORD  Keycloak administrator, to make the test users
#                                          (default: the keycloak container's settings)
#   KEYCLOAK_URL   Keycloak on the compose network (default http://keycloak:8080)
#   KEYCLOAK_REALM realm of the test users         (default: v2x-app-api's setting)
#   CERTS_DIR      folder the broker has at /certs (default resources/mqtt-broker/certs)
#   TLS_CA_FILE    CA of the broker's certificate, under /certs (default: that certificate)
#   BROKER_HOST    broker host on the compose network (default mqtt-broker)
#   PYTHON_IMAGE   image for the Python scripts    (default python:3.12-slim)
#   PYTHON_API_URL v2x-app-api URL on the compose network, for those scripts (default http://v2x-app-api:8080)
#   COMPOSE_PROJECT_NAME  project of the stack to test (default: this checkout's project)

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
export ADMIN_USER ADMIN_PASS # so docker run can pass them by name

# Test users and their broker roles, used by the scripts that source this file
OBU_USER=test-obu-1       # test-vehicle
RSU_USER=test-rsu-1       # test-rsu
MON_USER=test-monitor-1   # test-monitor
NO_ROLE_USER=test-norole-1

PASSES=0
FAILS=0
TMP_DIR=$(mktemp -d) # only this user can read it
mkdir "$TMP_DIR/logins"
# On Git Bash, Docker needs the Windows path
LOGINS_DIR=$(cd "$TMP_DIR/logins" && { pwd -W 2>/dev/null || pwd; })
clean_up() { rm -rf "$TMP_DIR"; docker rm -fv $(docker ps -aq --filter label=mqtt-broker-test=$$) >/dev/null 2>&1; }
trap clean_up EXIT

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
        # The password goes through stdin to keep it out of the process list
        body=$(printf '{"username":"%s","password":"%s"}' "$ADMIN_USER" "$ADMIN_PASS" |
            curl -s -X POST "$API_URL/auth/token" -H 'Content-Type: application/json' --data-binary @-)
        TOKEN=$(sed -n 's/.*"access_token" *: *"\([^"]*\)".*/\1/p' <<<"$body")
        if [[ -z "$TOKEN" ]]; then
            echo "Could not get a token from $API_URL/auth/token: $(cut -c1-200 <<<"$body")" >&2
            exit 1
        fi
        # curl reads the header from a file, to keep the token out of the process list
        printf 'header = "Authorization: Bearer %s"\n' "$TOKEN" >"$TMP_DIR/curlrc"
    fi
}

# api METHOD PATH [JSON]: calls the broker admin API; sets HTTP_STATUS and HTTP_BODY
api() {
    local method=$1 path=$2 data=${3:-}
    ensure_token
    local args=(-s -o "$TMP_DIR/body" -w '%{http_code}' -X "$method" -K "$TMP_DIR/curlrc")
    if [[ -n "$data" ]]; then
        args+=(-H 'Content-Type: application/json' --data-binary "$data")
    fi
    HTTP_STATUS=$(curl "${args[@]}" "$BROKER_API$path")
    HTTP_BODY=$(cat "$TMP_DIR/body")
}

# urlencode TOPIC: a topic or filter as a query parameter value
urlencode() { local value=$1; sed 's|/|%2F|g; s|#|%23|g; s|+|%2B|g' <<<"$value"; }

# policy_ids FILTER_PATTERN: IDs of the retained message policies whose topic
# filter matches the grep pattern, one per line
policy_ids() { local pattern=$1;
    api GET /retained-policies
    grep -o "\"id\":[0-9]*,\"topicFilter\":\"$pattern\"" <<<"$HTTP_BODY" | sed 's/"id":\([0-9]*\).*/\1/'
}

# clear_denylist: removes the denylist entries that 05-runtime.sh makes
clear_denylist() {
    local id
    api GET /denylist
    for id in $(grep -o '"id":[0-9]*,[^}]*"description":"Test: 05-runtime.sh"' <<<"$HTTP_BODY" | sed 's/"id":\([0-9]*\).*/\1/'); do
        api DELETE "/denylist/$id"
        expect_deleted "denylist entry $id"
    done
}

# expect_deleted NAME: passes when the last DELETE removed NAME or found nothing to remove
expect_deleted() { local label=$1;
    if [[ "$HTTP_STATUS" = 200 ]] || [[ "$HTTP_STATUS" = 404 ]]; then
        pass "$label removed"
    else
        fail "delete $label" "HTTP $HTTP_STATUS: $(cut -c1-240 <<<"$HTTP_BODY")"
    fi
}

# ---------------------------------------------------------------- MQTT clients

# Git Bash on Windows rewrites arguments such as /certs/ca.pem into Windows paths;
# turn that off for docker only, since curl needs it for its output file
docker() { MSYS_NO_PATHCONV=1 command docker "$@"; }

# service_container SERVICE: the ID of a running container in the Compose project under test
service_container() { local service=$1; (cd "$REPO_ROOT" && docker compose --profile all ps -q "$service" 2>/dev/null); }
broker_container() { service_container mqtt-broker; }
# service_env SERVICE NAME: a setting from a container's environment
service_env() { local service=$1 setting=$2;
    docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$(service_container "$service")" | sed -n "s/^$setting=//p"
}
broker_env() { local setting=$1; service_env mqtt-broker "$setting"; }

NETWORK=""
# ensure_network: finds the compose network the broker is on (once)
ensure_network() {
    if [[ -z "$NETWORK" ]]; then
        local id
        id=$(broker_container)
        if [[ -z "$id" ]]; then
            echo "The mqtt-broker container isn't running in this Compose project. Start the stack with: docker compose up -d" >&2
            echo "If it runs under another project name, set COMPOSE_PROJECT_NAME." >&2
            exit 1
        fi
        NETWORK=$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' "$id" | awk '{print $1}')
    fi
}

# need_regional: sets REGIONAL_PREFIX to the broker's first regional prefix. Fails
# with a message when the broker isn't configured for the regional checks.
need_regional() {
    REGIONAL_PREFIX=$(broker_env MQTT_BROKER_REGIONAL_PREFIXES | tr -d ' ')
    REGIONAL_PREFIX=${REGIONAL_PREFIX%%,*}
    export REGIONAL_PREFIX # so docker run can pass it by name
    local precisions
    precisions=$(broker_env MQTT_BROKER_REGIONAL_MIN_PRECISION)-$(broker_env MQTT_BROKER_REGIONAL_MAX_PRECISION)
    if [[ -z "$REGIONAL_PREFIX" ]] || [[ "$precisions" != 6-8 && "$precisions" != - ]]; then
        echo "  The regional checks need MQTT_BROKER_REGIONAL_PREFIXES set, such as region/v1, and precisions 6 to 8"
        return 1
    fi
}

# client_args USER: sets CLIENT_ARGS, the docker arguments for an MQTT client that logs in
# as USER, a name given to broker_login or login_variant; "-" is anonymous. The clients
# read the username and token from a file in XDG_CONFIG_HOME.
client_args() {
    local user=$1
    CLIENT_ARGS=(--network "$NETWORK" -v "$CERTS_DIR:/certs:ro")
    [[ "$user" = - ]] || CLIENT_ARGS+=(-v "$LOGINS_DIR/$user:/login:ro" -e XDG_CONFIG_HOME=/login)
}

# mqtt USER CMD ARGS...: runs mosquitto_pub or mosquitto_sub as USER against the broker
# (TCP 1883 unless the arguments say otherwise) and prints its output
mqtt() {
    local user=$1 cmd=$2
    shift 2
    ensure_network
    client_args "$user"
    docker run --rm -i "${CLIENT_ARGS[@]}" "$MOSQUITTO_IMAGE" "$cmd" -h "$BROKER_HOST" "$@" 2>&1
}

# sub_start NAME USER ARGS...: starts a background mosquitto_sub as USER (prints with -v). The
# container's name and label carry this script's PID, so runs don't touch each other's.
sub_start() {
    local name=$1-$$ user=$2
    shift 2
    ensure_network
    client_args "$user"
    docker rm -fv "$name" >/dev/null 2>&1
    docker run -d --name "$name" --label "mqtt-broker-test=$$" "${CLIENT_ARGS[@]}" \
        "$MOSQUITTO_IMAGE" mosquitto_sub -h "$BROKER_HOST" -v "$@" >/dev/null
    sleep 1.5
}
sub_output() { local container=$1-$$; docker logs "$container" 2>&1; }
sub_running() { local container=$1-$$; [[ "$(docker inspect -f '{{.State.Running}}' "$container" 2>/dev/null)" = true ]]; }
sub_stop() { local container=$1-$$; docker rm -fv "$container" >/dev/null 2>&1; }

# tls_ca_file: the CA file for the broker's TLS listener, under /certs; empty when TLS is off
tls_ca_file() {
    local cert
    cert=$(broker_env MQTT_BROKER_TLS_CERT_FILE)
    [[ -z "$cert" ]] || echo "${TLS_CA_FILE:-$cert}"
}

# ---------------------------------------------------------------- Python scripts

PYTHON_IMAGE=${PYTHON_IMAGE:-python:3.12-slim}
PAHO_VERSION=${PAHO_VERSION:-2.1.0}
PYTHON_API_URL=${PYTHON_API_URL:-http://v2x-app-api:8080}

# python_container ARGS...: docker run on the compose network with the scripts, the
# certificates and the settings of brokerapi.py. Secrets are passed by name.
python_container() {
    ensure_network
    export KEYCLOAK_ADMIN=${KEYCLOAK_ADMIN:-$(service_env keycloak KC_BOOTSTRAP_ADMIN_USERNAME)}
    export KEYCLOAK_ADMIN_PASSWORD=${KEYCLOAK_ADMIN_PASSWORD:-$(service_env keycloak KC_BOOTSTRAP_ADMIN_PASSWORD)}
    export KEYCLOAK_REALM=${KEYCLOAK_REALM:-$(service_env v2x-app-api KEYCLOAK_REALM)}
    export KEYCLOAK_URL=${KEYCLOAK_URL:-http://keycloak:8080}
    docker run --rm --label "mqtt-broker-test=$$" --network "$NETWORK" \
        -v "$SCRIPTS_DIR:/scripts:ro" -v "$CERTS_DIR:/certs:ro" \
        -e ADMIN_USER -e ADMIN_PASS -e KEYCLOAK_ADMIN -e KEYCLOAK_ADMIN_PASSWORD -e KEYCLOAK_REALM -e KEYCLOAK_URL \
        -e REGIONAL_PREFIX \
        -e PIP_ROOT_USER_ACTION=ignore -e PIP_DISABLE_PIP_VERSION_CHECK=1 -e PYTHONUNBUFFERED=1 "$@"
}

# run_python SCRIPT ARGS...: runs scripts/SCRIPT with paho-mqtt against the broker and
# v2x-app-api, and records a pass or fail
run_python() {
    local script=$1
    shift
    python_container "$PYTHON_IMAGE" \
        sh -c 'pip install -q "paho-mqtt==$0" && script=$1 && shift && exec python "/scripts/$script" "$@"' \
        "$PAHO_VERSION" "$script" --broker-host "$BROKER_HOST" --api-url "$PYTHON_API_URL" "$@"
    local status=$?
    [[ "$status" -eq 0 ]] && pass "$script $*" || fail "$script $*" "exit $status"
    return "$status"
}

# broker_users COMMAND ARGS...: runs brokerapi.py (create, login, api-token or remove); prints only errors
broker_users() {
    python_container --user "$(id -u):$(id -g)" -v "$LOGINS_DIR:/logins" \
        "$PYTHON_IMAGE" python /scripts/brokerapi.py --api-url "$PYTHON_API_URL" "$@" 2>&1
}

# broker_login USER...: gets each user a broker token, checks its claims and lifetime, and
# makes the user's name valid as the USER of mqtt and sub_start. Ends the script on failure.
broker_login() {
    local out
    if out=$(broker_users login --dir /logins "$@"); then
        pass "tokens issued, with the right claims and lifetime: $*"
    else
        fail "tokens issued: $*" "$out"
        summary
        exit 1
    fi
}
subject_of() { local user=$1; cat "$TMP_DIR/logins/$user/subject"; }

# login_variant NAME USER SED_SCRIPT: a changed copy of USER's login, usable as NAME. The
# file has a line "-u username" and a line "-P token".
login_variant() {
    local name=$1 user=$2 script=$3 file
    mkdir -p "$TMP_DIR/logins/$name"
    for file in mosquitto_pub mosquitto_sub; do
        (umask 077; sed "$script" "$TMP_DIR/logins/$user/$file" >"$TMP_DIR/logins/$name/$file")
    done
}

# Configuration changes reach the broker within a second (Postgres NOTIFY + 250 ms debounce)
wait_for_reload() { sleep 1.5; }
