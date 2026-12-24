#!/usr/bin/env bash
# Runtime admin endpoints and live configuration changes: status, clients,
# disconnecting a client, rule changes without reconnecting, the denylist, and
# deleting a role. Needs 01-setup.sh first.
source "$(dirname "$0")/lib.sh"

broker_login "$OBU_USER" "$RSU_USER"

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
sub_start test-live "$OBU_USER" -i test-obu-live -t 'test/tim/#' -q 1 -c -V mqttv5
api GET "/clients?username=$OBU_USER"
expect_contains "client listed by username" '"clientId":"test-obu-live"' "$HTTP_BODY"
api GET /clients/test-obu-live
expect_contains "client details: auth method and subscriptions" '"authMethod":"jwt".*"subscriptions":\[{"filter":"test/tim/#","qos":1}\]' "$HTTP_BODY"
expect_contains "client details: token subject and expiry" "\"subject\":\"$(subject_of "$OBU_USER")\".*\"tokenExpiresAt\":\"20" "$HTTP_BODY"
api GET /clients/no-such-client
expect_status "unknown client is 404" 404

section "Rule changes apply without reconnecting"
mqtt "$RSU_USER" mosquitto_pub -t test/tim/blocked/1 -m before-deny -q 1 >/dev/null
api POST /roles "$(printf "$VEHICLE_ROLE" ',
    { "topicFilter": "test/tim/blocked/#", "action": "SUBSCRIBE", "permission": "DENY" }')"
expect_status "add a DENY rule to test-vehicle" 200
wait_for_reload
mqtt "$RSU_USER" mosquitto_pub -t test/tim/blocked/1 -m after-deny -q 1 >/dev/null
mqtt "$RSU_USER" mosquitto_pub -t test/tim/open/1 -m still-open -q 1 >/dev/null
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

REFUSED="Bad User Name or Password\|ot authori"
start_live() {
    sub_start test-live "$OBU_USER" -i test-obu-live -t 'test/tim/#' -V mqttv5
    sub_running test-live && pass "subscriber connected" || fail "subscriber connected" "$(sub_output test-live)"
}
# expect_disconnected NAME: mosquitto_sub stops once its first reconnect, a second later, is refused
expect_disconnected() {
    local label=$1
    for _ in {1..10}; do
        sub_running test-live || break
        sleep 0.5
    done
    sub_running test-live && fail "$label" "still running" || pass "$label"
    sub_stop test-live
}
# obu_login: publishes as the OBU; prints the client's error, if any
obu_login() { mqtt "$OBU_USER" mosquitto_pub -t "test/vehicles/$OBU_USER/x" -m x -V mqttv5; }

section "Denying a token subject disconnects it"
start_live
expires=$(date -u -d '+1 hour' +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -v+1H +%Y-%m-%dT%H:%M:%SZ) # GNU or BSD date
api POST /denylist "{\"subject\": \"$(subject_of "$OBU_USER")\", \"expiresAt\": \"$expires\", \"description\": \"Test: 05-runtime.sh\"}"
expect_status "add $OBU_USER to the denylist" 200
expect_disconnected "connected client of a denied subject is disconnected"
expect_contains "denied subject's token refused" "$REFUSED" "$(obu_login)"
clear_denylist
wait_for_reload
out=$(obu_login)
[[ -z "$out" ]] && pass "same token works again after leaving the denylist" || fail "login after leaving the denylist" "$out"

section "Deleting a role disconnects its clients"
start_live
api DELETE /roles/test-vehicle
expect_status "DELETE /roles/test-vehicle" 200
expect_disconnected "connected client with the deleted role is disconnected"
expect_contains "token that names an unknown role refused" "$REFUSED" "$(obu_login)"
api POST /roles "$(printf "$VEHICLE_ROLE" '')"
expect_status "restore test-vehicle" 200
wait_for_reload
out=$(obu_login)
[[ -z "$out" ]] && pass "same token works again with the role back" || fail "login with the role back" "$out"

section "Reload"
api POST /reload
expect_status "POST /reload" 200
expect_contains "reload returns the config version" '"configVersion"' "$HTTP_BODY"

summary
