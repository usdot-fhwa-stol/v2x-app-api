#!/usr/bin/env bash
# Username/password login on MQTT 3.1, 3.1.1 and 5, and the role-based ACL rules.
# Needs 01-setup.sh first.
source "$(dirname "$0")/lib.sh"

section "Login"
out=$(mqtt mosquitto_pub -t test/x -m x -V mqttv5)
expect_contains "anonymous client refused" "Bad User Name or Password\|ot authori\|refused" "$out"
out=$(mqtt mosquitto_pub -u "$OBU_USER" -P wrong-password-123 -t test/x -m x -V mqttv5)
expect_contains "wrong password refused" "Bad User Name or Password\|ot authori" "$out"
out=$(mqtt mosquitto_pub -u no-such-user -P whatever-password -t test/x -m x -V mqttv311)
expect_contains "unknown user refused (MQTT 3.1.1)" "ot authori\|refused" "$out"

# A monitor sees everything under test/ that is actually delivered
sub_start test-mon -u "$MON_USER" -P "$MON_PASS" -t 'test/#' -V mqttv5

for v in mqttv5 mqttv311 mqttv31; do
    out=$(mqtt mosquitto_pub -u "$OBU_USER" -P "$OBU_PASS" -t "test/vehicles/$OBU_USER/$v" -m "hello-$v" -q 1 -V $v)
    [[ -z "$out" ]] && pass "password login and publish ($v)" || fail "password login and publish ($v)" "$out"
done

section "Publish rules"
out=$(mqtt mosquitto_pub -u "$OBU_USER" -P "$OBU_PASS" -t test/vehicles/someone-else/x -m stolen-v5 -q 1 -V mqttv5 -d)
expect_contains "publish outside test/vehicles/\${username} refused (MQTT 5 PUBACK 0x87)" "rc135\|Not authorized\|135" "$out"
mqtt mosquitto_pub -u "$OBU_USER" -P "$OBU_PASS" -t test/vehicles/someone-else/y -m stolen-qos0 -q 0 >/dev/null
# MQTT 3 has no refusal code: the broker disconnects the client instead
mqtt mosquitto_pub -u "$OBU_USER" -P "$OBU_PASS" -t test/tim/x -m stolen-v311 -q 1 -V mqttv311 >/dev/null

section "Subscribe rules"
out=$(mqtt mosquitto_sub -u "$OBU_USER" -P "$OBU_PASS" -t 'test/vehicles/#' -V mqttv5 -C 1 -W 3)
expect_contains "subscription outside the rules refused" "denied\|Not authori" "$out"
out=$(mqtt mosquitto_sub -u "$OBU_USER" -P "$OBU_PASS" -t 'test/tim/internal/#' -V mqttv5 -C 1 -W 3)
expect_contains "subscription inside a DENY refused" "denied\|Not authori" "$out"

sub_start test-obu -u "$OBU_USER" -P "$OBU_PASS" -t 'test/tim/#' -V mqttv5
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/public/1 -m public-tim -q 1 >/dev/null
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/internal/1 -m internal-tim -q 1 >/dev/null
sleep 1
obu=$(sub_output test-obu)
expect_contains "allowed message delivered" "test/tim/public/1 public-tim" "$obu"
expect_absent "DENY rule filters messages inside an allowed subscription" "internal-tim" "$obu"

sleep 1
mon=$(sub_output test-mon)
for v in mqttv5 mqttv311 mqttv31; do
    expect_contains "monitor received $v message" "test/vehicles/$OBU_USER/$v hello-$v" "$mon"
done
expect_absent "refused publishes never delivered" "stolen" "$mon"

sub_stop test-mon
sub_stop test-obu
summary
