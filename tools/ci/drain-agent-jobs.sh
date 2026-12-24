#!/usr/bin/env bash
# Wait until the FlowTree controller reports no in-flight agent jobs.
#
# Restarting ar-manager drops the MCP connection of every running coding-agent
# job, and reinstalling a machine's host Server stops every agent job it is
# running; either loses whatever that job had not yet committed. The deploy
# workflow closes job intake, calls this to wait for the in-flight agent jobs
# (across every workstream, so on every host Server) to finish, and fails
# rather than forcing: a deploy that silently kills active work is worse than
# a deploy that does not happen.
#
# Usage:
#   drain-agent-jobs.sh            wait for the in-flight count to reach zero
#   drain-agent-jobs.sh --confirm  check once, strictly, after the wait
#
# The wait blocks while the count is above zero and also while the controller
# answers with a body it cannot read: only a readable zero ends it early.
#
# --confirm is the guard the workflow runs between the drain and the steps
# that restart anything. It fails when any job is in flight and also when the
# controller answers with a body it cannot read. It also fails when the
# controller is unreachable: the guard runs only after intake was closed on a
# reachable controller, so losing it now does not prove that the host Servers
# have finished their jobs.
#
# Environment:
#   CONTROLLER_URL          controller base URL (default http://localhost:7780)
#   DRAIN_TIMEOUT_SECONDS   give up after this long (default 1800)
#   DRAIN_POLL_SECONDS      seconds between polls (default 30)
#
# Exit 0 when drained, 1 on timeout (or, with --confirm, on any in-flight or
# unreadable count).
set -euo pipefail

CONTROLLER_URL="${CONTROLLER_URL:-http://localhost:7780}"
DRAIN_TIMEOUT_SECONDS="${DRAIN_TIMEOUT_SECONDS:-1800}"
DRAIN_POLL_SECONDS="${DRAIN_POLL_SECONDS:-30}"

# The controller's GET /api/jobs/in-flight reports {"active":N,"pending":N,
# "total":N}: STARTED plus SUBMITTED jobs across every workstream, read from the
# same job-state views the operator's listings use. Counting is the
# controller's job, so a new non-terminal status is counted there rather than
# dropped by a list of status strings kept here.
#
# Prints the in-flight count, "unreachable" when the controller cannot be
# asked, or "unreadable" when its answer carries no count.
read_in_flight() {
    local body
    if ! body=$(curl -fsS "${CONTROLLER_URL}/api/jobs/in-flight" 2>/dev/null); then
        echo unreachable
        return 0
    fi

    # The controller normally reports "total"; when it omits it but still
    # breaks out the in-flight counts, the running total is their sum, so a
    # missing "total" never reads as drained. A "total" that is present but
    # malformed is unreadable; the breakdown never stands in for it. The
    # breakdown fallback is trusted only when every one of its fields is a
    # readable count: a missing or malformed field makes the sum unreadable
    # too, so a partial answer fails closed rather than summing to a low total.
    printf '%s' "${body}" | python3 -c 'import json, sys
# The in-flight count fields the controller breaks out: active (STARTED) and
# pending (SUBMITTED) jobs. A new non-terminal status is folded into one of
# these by the controller, so this set tracks the response shape, not a status
# list that would go stale here.
ACTIVE_FIELDS = ("active", "pending")

# A count is only readable as a job tally when it is a non-negative integer.
# bool is a subclass of int, and a negative count is as malformed as a string,
# so both are rejected here rather than clamped: the strict --confirm guard
# must read a malformed answer as "unreadable" and fail closed, never as zero.
def count(value):
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0

try:
    data = json.load(sys.stdin)
    if "total" in data:
        total = data.get("total")
    else:
        counts = [data.get(field) for field in ACTIVE_FIELDS]
        total = sum(counts) if all(count(value) for value in counts) else None
except Exception:
    total = None
print(total if count(total) else "unreadable")'
}

# The wait loop's reading: the in-flight count, or "unreadable".
#
# Only an unreachable controller counts as zero. The workflow already skips
# the drain when the controller is down before it starts; when it goes away
# mid-wait, the wait ends and --confirm refuses to proceed. A controller that
# answers with a body carrying no count has not said that nothing is running,
# so the wait keeps waiting and, if the answer never becomes readable, fails
# at the timeout like any other drain that did not finish.
count_running() {
    local count
    count=$(read_in_flight)
    case "${count}" in
        unreachable) echo 0 ;;
        ''|*[!0-9]*) echo unreadable ;;
        *) echo "${count}" ;;
    esac
}

if [ "${1:-}" = "--confirm" ]; then
    count=$(read_in_flight)
    case "${count}" in
        unreachable)
            echo "::error::Controller unreachable. Not deploying: the host Servers may still" \
                 "be running agent jobs. Re-run the workflow with skip_drain=true to proceed deliberately."
            exit 1 ;;
        0)
            echo "::notice::Confirmed no in-flight agent jobs"
            exit 0 ;;
        ''|*[!0-9]*)
            echo "::error::The controller's in-flight count is unreadable. Not deploying:" \
                 "the drain cannot prove no agent job is running."
            exit 1 ;;
        *)
            echo "::error::${count} agent job(s) still in flight after the drain. Not deploying." \
                 "Re-run the workflow with skip_drain=true to interrupt them deliberately."
            exit 1 ;;
    esac
fi

deadline=$(( $(date +%s) + DRAIN_TIMEOUT_SECONDS ))

while :; do
    running=$(count_running)

    if [ "${running}" = 0 ]; then
        echo "::notice::No in-flight agent jobs — safe to restart the stack"
        exit 0
    fi

    now=$(date +%s)
    if [ "${now}" -ge "${deadline}" ]; then
        if [ "${running}" = unreadable ]; then
            echo "::error::The controller's in-flight count was still unreadable after" \
                 "${DRAIN_TIMEOUT_SECONDS}s. Not deploying: the drain cannot prove no agent job is running."
        else
            echo "::error::${running} agent job(s) still running after ${DRAIN_TIMEOUT_SECONDS}s." \
                 "Not deploying. Re-run the workflow with skip_drain=true to interrupt them deliberately."
        fi
        exit 1
    fi

    if [ "${running}" = unreadable ]; then
        echo "The controller's in-flight count is unreadable; waiting, $(( deadline - now ))s left before giving up"
    else
        echo "Waiting for ${running} in-flight job(s); $(( deadline - now ))s left before giving up"
    fi
    sleep "${DRAIN_POLL_SECONDS}"
done
