#!/usr/bin/env bash
# Removes what the test scripts created, by exact name: the test users and roles in
# Keycloak, and the roles, denylist entries, retained policies and retained messages in
# the broker.
source "$(dirname "$0")/lib.sh"

section "Cleanup"
# bench-* and reg-*: from throughput.py --keep and regional.py --keep
roles=(test-vehicle test-rsu test-monitor bench-publisher bench-subscriber
    reg-publisher reg-reader reg-cell-reader reg-denied reg-cell-publisher)
out=$(broker_users remove --roles "${roles[@]}" \
    --users "$OBU_USER" "$RSU_USER" "$MON_USER" "$NO_ROLE_USER" bench-pub bench-sub \
    reg-pub reg-sub reg-cell reg-denied reg-cellpub)
[[ -z "$out" ]] && pass "Keycloak users and v2x-mb client roles removed" || fail "remove Keycloak users and roles" "$out"
clear_denylist
for r in "${roles[@]}"; do
    api DELETE "/roles/$r"
    expect_deleted "role $r"
done
api GET /retained-policies
expect_status "list retained policies" 200
for id in $(policy_ids 'test/tim/\(expiring\|kept\)/#'); do
    api DELETE "/retained-policies/$id"
    expect_deleted "retained policy $id"
done
topics=(test/tim/expiring/1 test/tim/publisher/1 test/tim/kept/1)
if need_regional; then
    regional=$REGIONAL_PREFIX/d/q/c/j/9/p
    tim=Software/Application/v2x/j2735/TIM
    topics+=("$regional/$tim/1001" "$regional/x/$tim/1002" "$regional/$tim/restart")
fi
for t in "${topics[@]}"; do
    api DELETE "/retained-messages?topic=$(urlencode "$t")"
    expect_deleted "retained message $t"
done
summary
