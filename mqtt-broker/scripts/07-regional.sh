#!/usr/bin/env bash
# Regional wide-area publishing: runs regional.py in a Python container on the
# compose network, so nothing needs installing. Arguments go to regional.py.
#
#   ./07-regional.sh
#   ./07-regional.sh --versions 5   # MQTT 5 only (default: 5 and 3.1.1)
#   ./07-regional.sh --keep         # keep the reg-* roles and users afterwards
#
# regional.py creates and removes its own Keycloak users and roles (reg-*), so it
# doesn't need 01-setup.sh. It is skipped unless the broker has a regional
# prefix (MQTT_BROKER_REGIONAL_PREFIXES) and the default precisions. The TLS
# checks are skipped unless the broker has a certificate
# (MQTT_BROKER_TLS_CERT_FILE).
source "$(dirname "$0")/lib.sh"

section "Regional wide-area publishing (regional.py $*)"
ensure_network
need_regional || { echo "  Skipped"; exit 0; }
ca=$(tls_ca_file)
if [[ -n "$ca" ]]; then
    tls=(--ca-file "$ca")
else
    echo "  The broker has no TLS certificate: skipping the TLS checks"
    tls=(--no-tls)
fi
run_python regional.py "${tls[@]}" "$@"
summary
