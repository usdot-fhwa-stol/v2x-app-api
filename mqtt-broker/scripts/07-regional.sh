#!/usr/bin/env bash
# Regional wide-area publishing: runs regional.py in a Python container on the
# compose network, so nothing needs installing. Arguments go to regional.py.
#
#   ./07-regional.sh
#   ./07-regional.sh --versions 5   # MQTT 5 only (default: 5 and 3.1.1)
#   ./07-regional.sh --keep         # keep the reg-* roles, users and CA afterwards
#
# regional.py creates and removes its own broker users, roles and trusted CA
# (reg-*), so it doesn't need 01-setup.sh. The TLS checks run when the broker
# has a certificate (MQTT_BROKER_TLS_CERT_FILE, signed by certs/ca.pem) and
# MQTT_BROKER_TLS_CN_AUTH=true; otherwise they are skipped.
source "$(dirname "$0")/lib.sh"

PYTHON_IMAGE=${PYTHON_IMAGE:-python:3.12-slim}
PAHO_VERSION=${PAHO_VERSION:-2.1.0}
CRYPTOGRAPHY_VERSION=${CRYPTOGRAPHY_VERSION:-44.0.0}
BENCH_API_URL=${BENCH_API_URL:-http://v2x-app-api:8080}
STATE_DIR=${REGIONAL_STATE_DIR:-$TMP_DIR} # kept between the 08-regional-restart.sh phases

section "Regional wide-area publishing (regional.py $*)"
ensure_network
args=()
broker_env=$(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' \
    "$(docker ps -q --filter label=com.docker.compose.service=mqtt-broker | head -1)")
if ! grep -q '^MQTT_BROKER_TLS_CERT_FILE=.' <<<"$broker_env" || ! grep -qi '^MQTT_BROKER_TLS_CN_AUTH=true' <<<"$broker_env"; then
    echo "  The broker has no TLS certificate or MQTT_BROKER_TLS_CN_AUTH is off: skipping the TLS checks"
    args+=(--no-tls)
fi
docker run --rm --label mqtt-broker-test --network "$NETWORK" \
    -v "$SCRIPTS_DIR:/scripts:ro" -v "$CERTS_DIR:/certs:ro" -v "$STATE_DIR:/state" \
    -e ADMIN_USER="$ADMIN_USER" -e ADMIN_PASS="$ADMIN_PASS" \
    -e PIP_ROOT_USER_ACTION=ignore -e PIP_DISABLE_PIP_VERSION_CHECK=1 -e PYTHONUNBUFFERED=1 \
    "$PYTHON_IMAGE" sh -c 'pip install -q "paho-mqtt==$0" "cryptography==$1" && shift && exec python /scripts/regional.py "$@"' \
    "$PAHO_VERSION" "$CRYPTOGRAPHY_VERSION" --broker-host "$BROKER_HOST" --api-url "$BENCH_API_URL" \
    --ca-file /certs/ca.pem --state-dir /state "${args[@]}" "$@"
status=$?
[ "$status" -eq 0 ] && pass "regional.py $*" || fail "regional.py $*" "exit $status"
summary
