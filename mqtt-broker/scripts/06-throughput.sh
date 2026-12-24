#!/usr/bin/env bash
# Throughput and latency test with J2735 traffic: runs throughput.py in a Python
# container on the compose network, so nothing needs installing. Arguments go to
# throughput.py (see ./throughput.py --help), for example:
#
#   ./06-throughput.sh
#   ./06-throughput.sh --rate 20000 --duration 30 --qos 0
#   ./06-throughput.sh --mix BSM=80,SPAT=20 --sub-types SPAT,MAP,TIM
#   ./06-throughput.sh --wide-rate 50 --grid   # plus wide-area TIMs and 3x3 grids on the regional prefix
#
# throughput.py creates and removes its own users (bench-pub, bench-sub) and
# roles, so it doesn't need 01-setup.sh.
source "$(dirname "$0")/lib.sh"

section "Throughput (throughput.py)"
if [[ " $* " = *" --wide-rate"* || " $* " = *" --grid "* ]]; then
    need_regional || { fail "throughput.py $*" "wide-area options need a regional prefix"; summary; exit 1; }
fi
run_python throughput.py "$@"
summary
