#!/usr/bin/env bash
# Removes everything 01-setup.sh created and the retained test messages.
source "$(dirname "$0")/lib.sh"

section "Cleanup"
for u in "$OBU_USER" "$RSU_USER" "$MON_USER" "$CN_USER"; do
    api DELETE "/users/$u"
    [[ "$HTTP_STATUS" = 200 ]] || [[ "$HTTP_STATUS" = 404 ]] && pass "user $u removed" || fail "delete user $u" "HTTP $HTTP_STATUS"
done
for r in test-vehicle test-rsu test-monitor; do
    api DELETE "/roles/$r"
    [[ "$HTTP_STATUS" = 200 ]] || [[ "$HTTP_STATUS" = 404 ]] && pass "role $r removed" || fail "delete role $r" "HTTP $HTTP_STATUS"
done
# Left by regional.py --keep or throughput.py --keep
for u in reg-pub reg-sub reg-cell reg-other reg-cellpub bench-pub bench-sub; do
    api DELETE "/users/$u"
done
for r in reg-publisher reg-reader reg-cell-reader reg-other-reader reg-cell-publisher bench-publisher bench-subscriber; do
    api DELETE "/roles/$r"
done
pass "regional.py and throughput.py users and roles removed"
api DELETE /trusted-cas/test-ca
[[ "$HTTP_STATUS" = 200 ]] || [[ "$HTTP_STATUS" = 404 ]] && pass "trusted CA test-ca removed" || fail "delete test-ca" "HTTP $HTTP_STATUS"
for id in $(policy_ids 'test/[^"]*'); do
    api DELETE "/retained-policies/$id"
    expect_status "retained policy $id removed" 200
done
delete_retained 'test/#'
delete_retained 'vzimp/1/Regional/d/q/c/j/9/#'
pass "retained test messages removed"
summary
