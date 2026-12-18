#!/usr/bin/env bash
# Creates the test roles, users, certificates and retained policy through the
# v2x-app-api admin endpoints. Safe to re-run: every POST is an upsert.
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

section "Users"
api POST /users "{\"username\": \"$OBU_USER\", \"password\": \"$OBU_PASS\", \"roles\": [\"test-vehicle\"], \"description\": \"Test OBU\"}"
expect_status "upsert user $OBU_USER" 200
expect_absent "password hash never returned" "passwordHash\|\\\$2a\\\$" "$HTTP_BODY"
api POST /users "{\"username\": \"$RSU_USER\", \"password\": \"$RSU_PASS\", \"roles\": [\"test-rsu\"]}"
expect_status "upsert user $RSU_USER" 200
api POST /users "{\"username\": \"$MON_USER\", \"password\": \"$MON_PASS\", \"roles\": [\"test-monitor\"]}"
expect_status "upsert user $MON_USER" 200
api POST /users "{\"username\": \"$CN_USER\", \"roles\": [\"test-vehicle\"], \"description\": \"Certificate-only (common name)\"}"
expect_status "upsert certificate-only user $CN_USER" 200

api POST /users '{"username": "test-short", "password": "short"}'
expect_status "short password rejected" 400
api POST /users '{"username": "test-x", "roles": ["no-such-role"]}'
expect_status "unknown role rejected" 400

section "Certificates"
api GET "/users/$OBU_USER/certificates"
if grep -q fingerprintSha256 <<<"$HTTP_BODY"; then
    pass "client certificate already pinned to $OBU_USER"
else
    api POST "/users/$OBU_USER/certificates" "{\"certificatePem\": \"$(json_pem "$CERTS_DIR/client.pem")\", \"description\": \"Test client certificate\"}"
    expect_status "pin certs/client.pem to $OBU_USER" 200
fi
api POST "/users/$RSU_USER/certificates" "{\"certificatePem\": \"$(json_pem "$CERTS_DIR/client.pem")\"}"
expect_status "same certificate can't be pinned twice" 409
api POST "/users/$OBU_USER/certificates" "{\"certificatePem\": \"$(json_pem "$CERTS_DIR/client.pem")$(json_pem "$CERTS_DIR/client.key")\"}"
expect_status "certificate with a private key rejected" 400

api POST /trusted-cas "{\"name\": \"test-ca\", \"certificatePem\": \"$(json_pem "$CERTS_DIR/ca.pem")\", \"description\": \"Dev CA (common-name login)\"}"
expect_status "trust certs/ca.pem as test-ca" 200
api POST /trusted-cas "{\"name\": \"test-not-a-ca\", \"certificatePem\": \"$(json_pem "$CERTS_DIR/client.pem")\"}"
expect_status "leaf certificate rejected as a CA" 400

section "Retained message policies"
api POST /retained-policies '{"topicFilter": "test/tim/expiring/#", "ttlSeconds": 10, "description": "Test: expire after 10 s"}'
expect_status "upsert policy test/tim/expiring/# (10 s)" 200
api POST /retained-policies '{"topicFilter": "test/tim/#", "ttlSeconds": 0}'
expect_status "ttlSeconds 0 rejected" 400

section "Read back"
api GET /roles
expect_contains "roles listed" '"name":"test-vehicle"' "$HTTP_BODY"
api GET "/users/$OBU_USER"
expect_contains "user has role and certificate" '"roles":\["test-vehicle"\].*"certificateCount":1' "$HTTP_BODY"

wait_for_reload
summary
