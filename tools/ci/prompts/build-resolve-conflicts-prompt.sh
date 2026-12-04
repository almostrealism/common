#!/usr/bin/env bash
# ─── Build the merge-conflict-resolution prompt for the FlowTree agent ──
#
# Reads the resolve-conflicts.txt template and substitutes environment variables
# to produce a concrete prompt for a coding agent dispatched to resolve a pull
# request's merge conflict with its base. Built like the other remediation
# prompts under tools/ci/prompts/, and it carries the same shared branch-feedback
# block so the session answers the pull request's review comments and files its
# new TODOs like every other route.
#
# Usage:
#   build-resolve-conflicts-prompt.sh <output-file>
#
# A second positional argument is optional: a file holding the rendered "new
# TODOs this branch adds" section. Omitted or empty, the prompt still carries the
# review-comment policy; the dispatcher does not compute a TODO list for this
# route (like the trusted plan routes), so it is normally omitted.
#
# Required environment variables:
#   BRANCH          - the conflicted branch
#   BASE_BRANCH     - the branch it conflicts with (e.g. master)
#
# Exit codes:
#   0 - prompt written successfully
#   1 - invalid arguments or missing env vars

set -euo pipefail

# TODO(review): resolve-conflicts.txt tells the agent to commit and push, but job sessions must not commit (the harness does).
OUTPUT_FILE="${1:-}"
TODOS_FILE="${2:-}"

if [ -z "$OUTPUT_FILE" ]; then
    echo "Usage: $0 <output-file> [todos-section-file]" >&2
    exit 1
fi

for var in BRANCH BASE_BRANCH; do
    if [ -z "${!var:-}" ]; then
        echo "ERROR: ${var} is not set." >&2
        exit 1
    fi
done

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TEMPLATE="${SCRIPT_DIR}/resolve-conflicts.txt"

# shellcheck source=prompt-render.sh
source "${SCRIPT_DIR}/prompt-render.sh"

render_prompt "$TEMPLATE" BRANCH BASE_BRANCH > "$OUTPUT_FILE"

# Append the shared branch-feedback block: the pull-request review-comment
# policy and the new-TODO findings rule, with CI's computed list when passed one.
append_branch_feedback "$OUTPUT_FILE" "$TODOS_FILE"
