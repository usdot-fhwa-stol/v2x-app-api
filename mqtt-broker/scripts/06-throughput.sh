#!/usr/bin/env bash
# Throughput and latency test with J2735 traffic: runs throughput.py in a Python
# container on the compose network, so nothing needs installing. Arguments go to
# throughput.py (see ./throughput.py --help), for example:
#
#   ./06-throughput.sh
#   ./06-throughput.sh --rate 20000 --duration 30 --qos 0
#   ./06-throughput.sh --mix BSM=80,SPAT=20 --sub-types SPAT,MAP,TIM
#   ./06-throughput.sh --wide-rate 50 --grid   # plus wide-area TIMs and 3x3 grids on vzimp/1/Regional
#
# throughput.py creates and removes its own broker users (bench-pub, bench-sub),
# so it doesn't need 01-setup.sh.
source "$(dirname "$0")/lib.sh"

PYTHON_IMAGE=${PYTHON_IMAGE:-python:3.12-slim}
PAHO_VERSION=${PAHO_VERSION:-2.1.0}
BENCH_API_URL=${BENCH_API_URL:-http://v2x-app-api:8080}

section "Throughput (throughput.py)"
ensure_network
docker run --rm --label mqtt-broker-test --network "$NETWORK" \
    -v "$SCRIPTS_DIR:/scripts:ro" \
    -e ADMIN_USER="$ADMIN_USER" -e ADMIN_PASS="$ADMIN_PASS" \
    -e PIP_ROOT_USER_ACTION=ignore -e PIP_DISABLE_PIP_VERSION_CHECK=1 -e PYTHONUNBUFFERED=1 \
    "$PYTHON_IMAGE" sh -c 'pip install -q "paho-mqtt==$0" && exec python /scripts/throughput.py "$@"' \
    "$PAHO_VERSION" --broker-host "$BROKER_HOST" --api-url "$BENCH_API_URL" "$@"
status=$?
[ "$status" -eq 0 ] && pass "throughput.py" || fail "throughput.py" "exit $status"
summary
