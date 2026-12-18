#!/usr/bin/env bash
# Runtime admin endpoints and live configuration changes: status, clients,
# disconnecting a client, rule changes without reconnecting, and disabling a
# user. Needs 01-setup.sh first.
source "$(dirname "$0")/lib.sh"

VEHICLE_ROLE='{
  "name": "test-vehicle",
  "rules": [
    { "topicFilter": "test/vehicles/${username}/#", "action": "PUBLISH" },
    { "topicFilter": "test/tim/#", "action": "SUBSCRIBE" },
    { "topicFilter": "test/tim/internal/#", "action": "ALL", "permission": "DENY" }%s
  ]
}'

section "Status"
api GET /status
expect_status "GET /status" 200
expect_contains "status has counters and config version" '"clientsConnected".*"configVersion"' "$HTTP_BODY"
echo "  $HTTP_BODY"

section "Clients"
sub_start test-live -i test-obu-live -u "$OBU_USER" -P "$OBU_PASS" -t 'test/tim/#' -q 1 -c -V mqttv5
api GET "/clients?username=$OBU_USER"
expect_contains "client listed by username" '"clientId":"test-obu-live"' "$HTTP_BODY"
api GET /clients/test-obu-live
expect_contains "client details: auth method and subscriptions" '"authMethod":"password".*"subscriptions":\[{"filter":"test/tim/#","qos":1}\]' "$HTTP_BODY"
api GET /clients/no-such-client
expect_status "unknown client is 404" 404

section "Rule changes apply without reconnecting"
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/blocked/1 -m before-deny -q 1 >/dev/null
api POST /roles "$(printf "$VEHICLE_ROLE" ',
    { "topicFilter": "test/tim/blocked/#", "action": "SUBSCRIBE", "permission": "DENY" }')"
expect_status "add a DENY rule to test-vehicle" 200
wait_for_reload
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/blocked/1 -m after-deny -q 1 >/dev/null
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/open/1 -m still-open -q 1 >/dev/null
sleep 1
out=$(sub_output test-live)
expect_contains "delivered before the rule change" "test/tim/blocked/1 before-deny" "$out"
expect_absent "blocked after the rule change, same connection" "after-deny" "$out"
expect_contains "other topics still delivered" "test/tim/open/1 still-open" "$out"
api POST /roles "$(printf "$VEHICLE_ROLE" '')"
expect_status "restore test-vehicle" 200

section "Disconnect a client"
api GET /clients/test-obu-live
before=$(grep -o '"remoteAddress":"[^"]*"' <<<"$HTTP_BODY")
api DELETE /clients/test-obu-live
expect_status "DELETE /clients/test-obu-live" 200
sleep 2
# mosquitto_sub reconnects by itself, so look for a new connection (new source port)
api GET /clients/test-obu-live
after=$(grep -o '"remoteAddress":"[^"]*"' <<<"$HTTP_BODY")
if [[ -n "$before" ]] && [[ -n "$after" ]] && [[ "$before" != "$after" ]]; then
    pass "client was disconnected (and mosquitto_sub reconnected: $before -> $after)"
else
    fail "client was disconnected" "remote address before: $before, after: $after"
fi
sub_stop test-live

section "Disabling a user disconnects it"
sub_start test-live -i test-obu-live -u "$OBU_USER" -P "$OBU_PASS" -t 'test/tim/#' -V mqttv5
sub_running test-live && pass "subscriber connected" || fail "subscriber connected" "$(sub_output test-live)"
api POST /users "{\"username\": \"$OBU_USER\", \"enabled\": false, \"roles\": [\"test-vehicle\"]}"
expect_status "disable $OBU_USER" 200
wait_for_reload
sub_running test-live && fail "connected client of a disabled user is disconnected" "still running" ||
    pass "connected client of a disabled user is disconnected"
out=$(mqtt mosquitto_pub -u "$OBU_USER" -P "$OBU_PASS" -t "test/vehicles/$OBU_USER/x" -m x -V mqttv5)
expect_contains "disabled user can't reconnect" "Bad User Name or Password\|ot authori" "$out"
api POST /users "{\"username\": \"$OBU_USER\", \"enabled\": true, \"roles\": [\"test-vehicle\"]}"
expect_status "re-enable $OBU_USER (password kept)" 200
wait_for_reload
out=$(mqtt mosquitto_pub -u "$OBU_USER" -P "$OBU_PASS" -t "test/vehicles/$OBU_USER/x" -m x -V mqttv5)
[[ -z "$out" ]] && pass "re-enabled user logs in with the same password" || fail "re-enabled user login" "$out"
sub_stop test-live

section "Reload"
api POST /reload
expect_status "POST /reload" 200
expect_contains "reload returns the config version" '"configVersion"' "$HTTP_BODY"

summary
