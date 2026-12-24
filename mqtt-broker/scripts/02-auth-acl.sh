#!/usr/bin/env bash
# Login with a Keycloak token on MQTT 3.1, 3.1.1 and 5, logins that must be refused, and the
# role-based ACL rules. Needs 01-setup.sh first. When the broker has a TLS certificate
# (MQTT_BROKER_TLS_CERT_FILE), it also logs in on the TLS listener.
source "$(dirname "$0")/lib.sh"

section "Tokens"
broker_login "$OBU_USER" "$RSU_USER" "$MON_USER"
out=$(broker_users login --dir /logins "$NO_ROLE_USER")
expect_contains "user without a v2x-mb role gets no token" "HTTP 403" "$out"

section "Refused logins"
# refused NAME USER [VERSION]
refused() {
    local label=$1 user=$2 version=${3:-mqttv5}
    expect_contains "$label refused" "Bad User Name or Password\|ot authori" \
        "$(mqtt "$user" mosquitto_pub -t "test/vehicles/$OBU_USER/x" -m refused -V "$version")"
}
refused "anonymous client" -
out=$(broker_users api-token --broker-host "$BROKER_HOST" "$OBU_USER")
[[ -z "$out" ]] && pass "API token refused" || fail "API token refused" "$out"
login_variant other-name "$OBU_USER" "s/^-u .*/-u $RSU_USER/"
refused "token with another username" other-name
login_variant bad-signature "$OBU_USER" 's/^\(-P .*\).\{8\}$/\1AAAAAAAA/'
refused "token with a changed signature" bad-signature
refused "token with a changed signature (MQTT 3.1.1)" bad-signature mqttv311
login_variant password "$OBU_USER" 's/^-P .*/-P not-a-token/'
refused "password that isn't a token" password
api GET /metrics
for reason in jwt_bad_client username_mismatch jwt_invalid; do
    expect_contains "refusals counted as $reason" "\"result\":\"$reason\"" "$HTTP_BODY"
done

section "Login"
# A monitor sees everything under test/ that is actually delivered
sub_start test-mon "$MON_USER" -t 'test/#' -V mqttv5

for v in mqttv5 mqttv311 mqttv31; do
    out=$(mqtt "$OBU_USER" mosquitto_pub -t "test/vehicles/$OBU_USER/$v" -m "hello-$v" -q 1 -V $v)
    [[ -z "$out" ]] && pass "token login and publish ($v)" || fail "token login and publish ($v)" "$out"
done
login_variant no-name "$OBU_USER" '/^-u /d'
out=$(mqtt no-name mosquitto_pub -t "test/vehicles/$OBU_USER/no-name" -m x -q 1 -V mqttv5)
[[ -z "$out" ]] && pass "token login without a username (mqttv5)" || fail "token login without a username (mqttv5)" "$out"
ca=$(tls_ca_file)
if [[ -n "$ca" ]]; then
    out=$(mqtt "$OBU_USER" mosquitto_pub -p 8883 --cafile "$ca" -t "test/vehicles/$OBU_USER/tls" -m x -q 1 -V mqttv5)
    [[ -z "$out" ]] && pass "token login over TLS" || fail "token login over TLS" "$out"
else
    echo "  The broker has no TLS certificate: skipping the TLS login"
fi

section "Publish rules"
out=$(mqtt "$OBU_USER" mosquitto_pub -t test/vehicles/someone-else/x -m stolen-v5 -q 1 -V mqttv5 -d)
expect_contains "publish outside test/vehicles/\${username} refused (MQTT 5 PUBACK 0x87)" "rc135\|Not authorized\|135" "$out"
mqtt "$OBU_USER" mosquitto_pub -t test/vehicles/someone-else/y -m stolen-qos0 -q 0 >/dev/null
# MQTT 3 has no refusal code: the broker disconnects the client instead
mqtt "$OBU_USER" mosquitto_pub -t test/tim/x -m stolen-v311 -q 1 -V mqttv311 >/dev/null

section "Subscribe rules"
out=$(mqtt "$OBU_USER" mosquitto_sub -t 'test/vehicles/#' -V mqttv5 -C 1 -W 3)
expect_contains "subscription outside the rules refused" "denied\|Not authori" "$out"
out=$(mqtt "$OBU_USER" mosquitto_sub -t 'test/tim/internal/#' -V mqttv5 -C 1 -W 3)
expect_contains "subscription inside a DENY refused" "denied\|Not authori" "$out"

sub_start test-obu "$OBU_USER" -t 'test/tim/#' -V mqttv5
mqtt "$RSU_USER" mosquitto_pub -t test/tim/public/1 -m public-tim -q 1 >/dev/null
mqtt "$RSU_USER" mosquitto_pub -t test/tim/internal/1 -m internal-tim -q 1 >/dev/null
sleep 1
obu=$(sub_output test-obu)
expect_contains "allowed message delivered" "test/tim/public/1 public-tim" "$obu"
expect_absent "DENY rule filters messages inside an allowed subscription" "internal-tim" "$obu"

sleep 1
mon=$(sub_output test-mon)
for v in mqttv5 mqttv311 mqttv31; do
    expect_contains "monitor received $v message" "test/vehicles/$OBU_USER/$v hello-$v" "$mon"
done
expect_contains "monitor received the message the DENY rule filtered" "test/tim/internal/1 internal-tim" "$mon"
expect_absent "refused publishes never delivered" "stolen" "$mon"

sub_stop test-mon
sub_stop test-obu
summary
