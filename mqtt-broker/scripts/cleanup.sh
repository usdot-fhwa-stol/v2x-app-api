#!/usr/bin/env bash
# Removes everything 01-setup.sh created and the retained test messages.
source "$(dirname "$0")/lib.sh"

section "Cleanup"
for u in "$OBU_USER" "$RSU_USER" "$MON_USER" "$CN_USER"; do
    api DELETE "/users/$u"
    [ "$HTTP_STATUS" = 200 ] || [ "$HTTP_STATUS" = 404 ] && pass "user $u removed" || fail "delete user $u" "HTTP $HTTP_STATUS"
done
for r in test-vehicle test-rsu test-monitor; do
    api DELETE "/roles/$r"
    [ "$HTTP_STATUS" = 200 ] || [ "$HTTP_STATUS" = 404 ] && pass "role $r removed" || fail "delete role $r" "HTTP $HTTP_STATUS"
done
# Left by regional.py --keep or throughput.py --keep
for u in reg-pub reg-sub reg-cell reg-other reg-cellpub reg-tls-cn reg-tls-pin bench-pub bench-sub; do
    api DELETE "/users/$u"
done
for r in reg-publisher reg-reader reg-cell-reader reg-other-reader reg-cell-publisher bench-publisher bench-subscriber; do
    api DELETE "/roles/$r"
done
pass "regional.py and throughput.py users and roles removed"
api DELETE /trusted-cas/reg-ca
api DELETE /trusted-cas/test-ca
[ "$HTTP_STATUS" = 200 ] || [ "$HTTP_STATUS" = 404 ] && pass "trusted CA test-ca removed" || fail "delete test-ca" "HTTP $HTTP_STATUS"
api GET /retained-policies
for id in $(grep -o '"id":[0-9]*,"topicFilter":"test/[^"]*"' <<<"$HTTP_BODY" | sed 's/"id":\([0-9]*\).*/\1/'); do
    api DELETE "/retained-policies/$id"
    expect_status "retained policy $id removed" 200
done
api GET "/retained-messages?filter=test%2F%23&limit=10000"
for t in $(grep -o '"topic":"[^"]*"' <<<"$HTTP_BODY" | sed 's/"topic":"\(.*\)"/\1/'); do
    api DELETE "/retained-messages?topic=$(sed 's|/|%2F|g' <<<"$t")"
done
api GET "/retained-messages?filter=vzimp%2F1%2FRegional%2Fd%2Fq%2Fc%2Fj%2F9%2F%23&limit=10000"
for t in $(grep -o '"topic":"[^"]*"' <<<"$HTTP_BODY" | sed 's/"topic":"\(.*\)"/\1/'); do
    api DELETE "/retained-messages?topic=$(sed 's|/|%2F|g' <<<"$t")"
done
pass "retained test messages removed"
summary
