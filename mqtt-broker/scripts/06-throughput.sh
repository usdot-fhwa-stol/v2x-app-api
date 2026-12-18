#!/usr/bin/env bash
# Throughput and latency test with J2735 traffic: runs throughput.py in a Python
# container on the compose network, so nothing needs installing. Arguments go to
# throughput.py (see ./throughput.py --help), for example:
#
#   ./06-throughput.sh
#   ./06-throughput.sh --rate 20000 --duration 30 --qos 0
#   ./06-throughput.sh --mix BSM=80,SPAT=20 --sub-types SPAT,MAP,TIM
#   ./06-throughput.sh --wide-rate 50 --grid   # plus wide-area TIMs and 3x3 grids on vzimp/1/Regional
#
# throughput.py creates and removes its own broker users (bench-pub, bench-sub),
# so it doesn't need 01-setup.sh.
source "$(dirname "$0")/lib.sh"

section "Throughput (throughput.py)"
run_python throughput.py "$@"
summary
