#!/usr/bin/env bash
# Regional wide-area publishing: runs regional.py in a Python container on the
# compose network, so nothing needs installing. Arguments go to regional.py.
#
#   ./07-regional.sh
#   ./07-regional.sh --versions 5   # MQTT 5 only (default: 5 and 3.1.1)
#   ./07-regional.sh --keep         # keep the reg-* roles and users afterwards
#
# regional.py creates and removes its own broker users and roles (reg-*), so it
# doesn't need 01-setup.sh. The TLS checks run when the broker has a
# certificate (MQTT_BROKER_TLS_CERT_FILE, signed by certs/ca.pem); otherwise
# they are skipped.
source "$(dirname "$0")/lib.sh"

section "Regional wide-area publishing (regional.py $*)"
ensure_network
tls=(--ca-file /certs/ca.pem)
if [[ -z "$(broker_env MQTT_BROKER_TLS_CERT_FILE)" ]]; then
    echo "  The broker has no TLS certificate: skipping the TLS checks"
    tls=(--no-tls)
fi
run_python regional.py "${tls[@]}" "$@"
summary
