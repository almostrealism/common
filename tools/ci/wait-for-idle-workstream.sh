#!/usr/bin/env bash
# ─── Wait until a workstream has no job pending or running ─────────
#
# A CI round whose job must never run twice at once on its workstream (the
# goal-decomposition round) holds its workflow concurrency slot while it waits
# here, so a trigger that arrives while the previous round's agent job is
# still working is queued behind that job rather than submitted beside it.
# The concurrency group alone cannot do this: the workflow run only submits
# the job and finishes in seconds, while the agent job it submitted runs for
# many minutes after the slot is released.
#
# Each poll is tools/ci/workstream-idle.sh with FAIL_CLOSED=true, so an
# unreadable answer counts as busy and is waited on like a running job.
#
# Required environment variables (passed through to workstream-idle.sh):
#   WORKSTREAM_ID, or REPO_URL and BRANCH to look the workstream up
#   CONTROLLER_URL (or CONTROLLER_HOST/CONTROLLER_PORT)
#
# Optional environment variables:
#   CF_ACCESS_CLIENT_ID / CF_ACCESS_CLIENT_SECRET - controller service token
#   WAIT_TIMEOUT_SECONDS  - longest wait before giving up (default 5400)
#   WAIT_INTERVAL_SECONDS - seconds between polls       (default 60)
#
# Outputs (stdout, and $GITHUB_OUTPUT when set):
#   idle=true|false
#
# Exit codes:
#   0 - the workstream is idle (idle=true)
#   1 - it was still busy when the wait timed out (idle=false), or invalid
#       arguments. A timeout fails the run on purpose: the round did not
#       happen, and a person should know to dispatch it again.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

TIMEOUT="${WAIT_TIMEOUT_SECONDS:-5400}"
INTERVAL="${WAIT_INTERVAL_SECONDS:-60}"
for value in "$TIMEOUT" "$INTERVAL"; do
    case "$value" in
        ''|*[!0-9]*)
            echo "ERROR: WAIT_TIMEOUT_SECONDS and WAIT_INTERVAL_SECONDS must be non-negative integers" >&2
            exit 1
            ;;
    esac
done
# A zero interval would never advance the clock.
[ "$INTERVAL" -gt 0 ] || INTERVAL=1

emit() {
    echo "idle=$1"
    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "idle=$1" >> "$GITHUB_OUTPUT"
    fi
}

waited=0
while :; do
    verdict=$(FAIL_CLOSED=true GITHUB_OUTPUT="" bash "$SCRIPT_DIR/workstream-idle.sh" | sed -n 's/^inflight=//p')
    if [ "$verdict" = "false" ]; then
        [ "$waited" -gt 0 ] && echo "::notice::The workstream became idle after ${waited}s"
        emit true
        exit 0
    fi
    if [ "$waited" -ge "$TIMEOUT" ]; then
        echo "::error::A job was still in flight on the workstream after ${waited}s — not starting another beside it. Dispatch this workflow again once it has finished."
        emit false
        exit 1
    fi
    echo "A job is in flight on the workstream; waiting ${INTERVAL}s (${waited}s so far)"
    sleep "$INTERVAL"
    waited=$((waited + INTERVAL))
done
