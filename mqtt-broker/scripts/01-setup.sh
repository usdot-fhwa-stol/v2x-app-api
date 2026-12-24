#!/usr/bin/env bash
# Creates the test roles and retained policy through the v2x-app-api admin endpoints, and
# the test users, with roles of the same names, in Keycloak. Safe to re-run: it updates
# what exists.
source "$(dirname "$0")/lib.sh"

section "Roles"
api POST /roles '{
  "name": "test-vehicle",
  "description": "Test: publish under the own username, read test/tim, never test/tim/internal",
  "rules": [
    { "topicFilter": "test/vehicles/${username}/#", "action": "PUBLISH" },
    { "topicFilter": "test/tim/#", "action": "SUBSCRIBE" },
    { "topicFilter": "test/tim/internal/#", "action": "ALL", "permission": "DENY" }
  ]
}'
expect_status "upsert role test-vehicle" 200
api POST /roles '{
  "name": "test-rsu",
  "description": "Test: publish and read test/tim",
  "rules": [ { "topicFilter": "test/tim/#", "action": "ALL" } ]
}'
expect_status "upsert role test-rsu" 200
api POST /roles '{
  "name": "test-monitor",
  "description": "Test: read everything under test/",
  "rules": [ { "topicFilter": "test/#", "action": "SUBSCRIBE" } ]
}'
expect_status "upsert role test-monitor" 200

api POST /roles '{"name": "bad role", "rules": []}'
expect_status "invalid role name rejected" 400
api POST /roles '{"name": "test-bad", "rules": [{"topicFilter": "a/#/b", "action": "PUBLISH"}]}'
expect_status "invalid topic filter rejected" 400

section "Keycloak users"
out=$(broker_users create "$OBU_USER=test-vehicle" "$RSU_USER=test-rsu" "$MON_USER=test-monitor" "$NO_ROLE_USER=")
[[ -z "$out" ]] && pass "users and v2x-mb client roles created" || fail "users and v2x-mb client roles created" "$out"

section "Denylist"
clear_denylist # an interrupted 05-runtime.sh can leave a user on it
api POST /denylist '{"subject": "test", "expiresAt": "2020-01-01T00:00:00Z"}'
expect_status "expiry in the past rejected" 400
api POST /denylist '{"expiresAt": "2100-01-01T00:00:00Z"}'
expect_status "missing subject rejected" 400

section "Retained message policies"
api POST /retained-policies '{"topicFilter": "test/tim/expiring/#", "ttlSeconds": 10, "description": "Test: expire after 10 s"}'
expect_status "upsert policy test/tim/expiring/# (10 s)" 200
api POST /retained-policies '{"topicFilter": "test/tim/#", "ttlSeconds": 0}'
expect_status "ttlSeconds 0 rejected" 400

section "Read back"
api GET /roles
expect_contains "roles listed" '"name":"test-vehicle"' "$HTTP_BODY"

wait_for_reload
summary
