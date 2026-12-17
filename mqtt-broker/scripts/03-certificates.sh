#!/usr/bin/env bash
# Client certificate login on the TLS listener (8883): a pinned certificate, a
# common name signed by a trusted CA, and certificates that must be refused.
# Needs 01-setup.sh first and the broker started with the dev certificates
# (MQTT_BROKER_TLS_CERT_FILE=/certs/server.pem) and MQTT_BROKER_TLS_CN_AUTH=true.
source "$(dirname "$0")/lib.sh"

TLS=(-p 8883 --cafile /certs/ca.pem)

section "TLS listener"
sub_start test-mon -u "$MON_USER" -P "$MON_PASS" -t 'test/#' -V mqttv5

out=$(mqtt mosquitto_pub "${TLS[@]}" -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/tls -m tls-password -q 1)
[[ -z "$out" ]] && pass "password login over TLS" || fail "password login over TLS" "$out"

section "Certificate login"
out=$(mqtt mosquitto_pub "${TLS[@]}" --cert /certs/client.pem --key /certs/client.key \
    -t "test/vehicles/$OBU_USER/cert" -m pinned-cert -q 1 -V mqttv5)
[[ -z "$out" ]] && pass "pinned certificate logs in as $OBU_USER (no username or password)" || fail "pinned certificate login" "$out"

out=$(mqtt mosquitto_pub "${TLS[@]}" --cert /certs/cn.pem --key /certs/cn.key \
    -t "test/vehicles/$CN_USER/cert" -m cn-cert -q 1 -V mqttv311)
[[ -z "$out" ]] && pass "CA-signed certificate logs in by common name as $CN_USER" || fail "common-name login" "$out"

out=$(mqtt mosquitto_pub "${TLS[@]}" --cert /certs/rogue.pem --key /certs/rogue.key \
    -t "test/vehicles/$OBU_USER/rogue" -m rogue-cert -q 1 -V mqttv5)
expect_contains "self-signed certificate nobody trusts refused" "Bad User Name or Password\|ot authori" "$out"

out=$(mqtt mosquitto_pub "${TLS[@]}" --cert /certs/client.pem --key /certs/client.key \
    -u "$RSU_USER" -t test/tim/x -m wrong-user -q 1 -V mqttv5)
expect_contains "certificate presented with another username refused" "Bad User Name or Password\|ot authori" "$out"

out=$(mqtt mosquitto_pub "${TLS[@]}" --cert /certs/cn.pem --key /certs/cn.key -t test/tim/x -m cn-outside -q 1 -V mqttv5 -d)
expect_contains "certificate users get their roles' rules too" "rc135\|Not authorized\|135" "$out"

sleep 1
mon=$(sub_output test-mon)
expect_contains "password-over-TLS message delivered" "test/tim/tls tls-password" "$mon"
expect_contains "pinned-certificate message delivered" "test/vehicles/$OBU_USER/cert pinned-cert" "$mon"
expect_contains "common-name message delivered" "test/vehicles/$CN_USER/cert cn-cert" "$mon"
expect_absent "refused clients published nothing" "rogue-cert\|wrong-user\|cn-outside" "$mon"

sub_stop test-mon
summary
