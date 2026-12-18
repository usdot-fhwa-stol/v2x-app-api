#!/usr/bin/env bash
# Retained messages: delivery to new subscribers, MQTT 5 publish expiry and policy expiry
# (test/tim/expiring/# expires after 10 s), and listing and deleting them
# through the admin API. Needs 01-setup.sh first.
source "$(dirname "$0")/lib.sh"

section "Retained messages"
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/expiring/1 -m expires-soon -r -q 1 >/dev/null
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/publisher/1 -m publisher-only -r -q 1 -V mqttv5 -D publish message-expiry-interval 10 >/dev/null
published=$(date +%s)
mqtt mosquitto_pub -u "$RSU_USER" -P "$RSU_PASS" -t test/tim/kept/1 -m kept-forever -r -q 1 >/dev/null

section "Admin API: list"
api GET "/retained-messages?filter=test%2Ftim%2F%23"
expect_status "list retained messages under test/tim/#" 200
expect_contains "message with a policy shows expiresAt" '"topic":"test/tim/expiring/1"[^}]*"expiresAt"' "$HTTP_BODY"
expect_contains "MQTT 5 expiry shown without a policy" '"topic":"test/tim/publisher/1"[^}]*"expiresAt"' "$HTTP_BODY"
expect_absent "message without a deadline has no expiresAt" '"topic":"test/tim/kept/1"[^}]*"expiresAt"' "$HTTP_BODY"
api GET "/retained-messages?filter=test%2Ftim%2Fkept%2F%2B&includePayload=true"
expect_contains "payload included on request (base64)" "\"payloadBase64\":\"$(printf kept-forever | base64)\"" "$HTTP_BODY"
api GET "/retained-messages?filter=a%2F%23%2Fb"
expect_status "invalid filter rejected" 400

section "Delivery to new subscribers"
out=$(mqtt mosquitto_sub -u "$MON_USER" -P "$MON_PASS" -t 'test/tim/#' -v -W 2 -V mqttv5)
expect_contains "subscriber gets the MQTT 5 retained publish" "test/tim/publisher/1 publisher-only" "$out"
expect_contains "new subscriber gets the retained message with a policy" "test/tim/expiring/1 expires-soon" "$out"
expect_contains "new subscriber gets the retained message without a policy" "test/tim/kept/1 kept-forever" "$out"
out=$(mqtt mosquitto_sub -u "$MON_USER" -P "$MON_PASS" -t 'test/tim/#' -v -W 2 -V mqttv311)
expect_contains "MQTT 3.1.1 subscriber gets retained messages too" "test/tim/kept/1 kept-forever" "$out"

section "Expiry"
wait=$((published + 11 - $(date +%s)))
if [[ "$wait" -gt 0 ]]; then
    echo "  waiting $wait s for the 10 s policy..."
    sleep "$wait"
fi
out=$(mqtt mosquitto_sub -u "$MON_USER" -P "$MON_PASS" -t 'test/tim/#' -v -W 2 -V mqttv5)
expect_absent "MQTT 5 publish expired without a policy" "publisher-only" "$out"
expect_absent "retained message deleted after its TTL" "expires-soon" "$out"
expect_contains "retained message without a policy kept" "kept-forever" "$out"

section "Policy changes apply to stored messages"
api POST /retained-policies '{"topicFilter": "test/tim/kept/#", "ttlSeconds": 3600}'
expect_status "add a 1 h policy for test/tim/kept/#" 200
wait_for_reload
api GET "/retained-messages?filter=test%2Ftim%2Fkept%2F%23"
expect_contains "existing message now has an expiry" '"expiresAt"' "$HTTP_BODY"
id=$(policy_ids 'test/tim/kept/#')
api DELETE "/retained-policies/$id"
expect_status "delete that policy" 200

section "Admin API: delete"
api DELETE "/retained-messages?topic=test%2Ftim%2Fkept%2F1"
expect_status "delete a retained message" 200
out=$(mqtt mosquitto_sub -u "$MON_USER" -P "$MON_PASS" -t 'test/tim/kept/#' -v -W 2 -V mqttv5)
expect_absent "deleted message no longer delivered" "kept-forever" "$out"
api DELETE "/retained-messages?topic=test%2Ftim%2Fkept%2F1"
expect_status "deleting it again is not found" 404
api DELETE "/retained-messages?topic=test%2Ftim%2F%2B"
expect_status "topic with wildcards rejected" 400

summary
