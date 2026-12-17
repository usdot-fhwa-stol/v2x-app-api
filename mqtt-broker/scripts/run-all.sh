#!/usr/bin/env bash
# Runs every broker test script in order against the running compose stack.
#   ./mqtt-broker/scripts/run-all.sh             # keeps the test configuration
#   ./mqtt-broker/scripts/run-all.sh --cleanup   # removes it at the end
cd "$(dirname "$0")" || exit 1
failed=()
for s in 01-setup.sh 02-auth-acl.sh 03-certificates.sh 04-retained.sh 05-runtime.sh 06-throughput.sh 07-regional.sh 08-regional-restart.sh; do
    printf '\n\033[1;34m### %s\033[0m\n' "$s"
    bash "$s" || failed+=("$s")
done
if [[ "${1:-}" = "--cleanup" ]]; then
    printf '\n\033[1;34m### cleanup.sh\033[0m\n'
    bash cleanup.sh || failed+=(cleanup.sh)
fi
echo
if [[ ${#failed[@]} -eq 0 ]]; then
    printf '\033[32mAll scripts passed.\033[0m\n'
else
    printf '\033[31mFailed: %s\033[0m\n' "${failed[*]}"
    exit 1
fi
