#!/usr/bin/env bash
# Regional wide-area publishing: runs regional.py in a Python container on the
# compose network, so nothing needs installing. Arguments go to regional.py.
#
#   ./07-regional.sh
#   ./07-regional.sh --keep     # keep the reg-* roles and users afterwards
#
# regional.py creates and removes its own broker users (reg-*), so it doesn't
# need 01-setup.sh.
source "$(dirname "$0")/lib.sh"

PYTHON_IMAGE=${PYTHON_IMAGE:-python:3.12-slim}
PAHO_VERSION=${PAHO_VERSION:-2.1.0}
BENCH_API_URL=${BENCH_API_URL:-http://v2x-app-api:8080}

section "Regional wide-area publishing (regional.py)"
ensure_network
docker run --rm --label mqtt-broker-test --network "$NETWORK" \
    -v "$SCRIPTS_DIR:/scripts:ro" \
    -e ADMIN_USER="$ADMIN_USER" -e ADMIN_PASS="$ADMIN_PASS" \
    -e PIP_ROOT_USER_ACTION=ignore -e PIP_DISABLE_PIP_VERSION_CHECK=1 -e PYTHONUNBUFFERED=1 \
    "$PYTHON_IMAGE" sh -c 'pip install -q "paho-mqtt==$0" && exec python /scripts/regional.py "$@"' \
    "$PAHO_VERSION" --broker-host "$BROKER_HOST" --api-url "$BENCH_API_URL" "$@"
status=$?
[ "$status" -eq 0 ] && pass "regional.py" || fail "regional.py" "exit $status"
summary
