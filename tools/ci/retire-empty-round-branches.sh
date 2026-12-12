#!/usr/bin/env bash
# ─── Delete earlier QA round branches that never carried a commit ─────
#
# Every QA round pushes a "<prefix><UTC timestamp>" branch before its agent
# starts. A round that finds nothing commits nothing, opens no PR, and leaves
# that branch behind at the default branch's tip of the day it started. A
# tracker-only round (backlog-triage) commits nothing by design, so without
# this every daily run would add one more such branch, indefinitely.
#
# This runs once the new round's branch is pushed, so the newest branch of the
# prefix — the record qa-cadence.sh reads the interval from — always survives.
# It deletes an earlier branch only when its tip is already contained in the
# default branch: such a branch holds no commit of its own, so deleting it loses
# nothing that the default branch does not still have. A branch with work on it
# (an unmerged commit, a PR closed without merging) is kept and reported.
#
# Like the archive step, it relies on the cadence gate having established that
# no earlier round is in progress, so the caller skips it on a forced run.
#
# Usage:
#   retire-empty-round-branches.sh
#
# Required environment variables:
#   BRANCH_PREFIX   - e.g. "qa/backlog-triage-"
#   KEEP_BRANCH     - the round just created; never deleted
#   BASE_BRANCH     - the default branch the rounds start from
#
# Optional environment variables:
#   REMOTE          - git remote (default: origin)
#   DRY_RUN         - "true" reports what it would delete and stops
#
# Outputs (to stdout):
#   deleted=<branch> / kept=<branch> per earlier branch examined
#
# Exit codes:
#   0 - finished (an individual failed lookup or deletion is a warning)
#   1 - invalid arguments

set -euo pipefail

for VAR in BRANCH_PREFIX KEEP_BRANCH BASE_BRANCH; do
    if [ -z "${!VAR:-}" ]; then
        echo "ERROR: $VAR is not set." >&2
        exit 1
    fi
done

REMOTE="${REMOTE:-origin}"

if ! git fetch -q --no-tags "$REMOTE" "refs/heads/${BASE_BRANCH}"; then
    echo "::warning::Could not fetch ${BASE_BRANCH} — leaving every earlier round branch in place."
    exit 0
fi
BASE_SHA=$(git rev-parse FETCH_HEAD)

if ! LISTING=$(git ls-remote --heads "$REMOTE" "${BRANCH_PREFIX}*"); then
    echo "::warning::Could not list the ${BRANCH_PREFIX} branches — leaving them in place."
    exit 0
fi

while read -r SHA REF; do
    [ -n "${REF:-}" ] || continue
    BRANCH="${REF#refs/heads/}"
    # ls-remote matches a pattern against the tail of a ref, so check the prefix itself.
    case "$BRANCH" in
        "$BRANCH_PREFIX"*) ;;
        *) continue ;;
    esac
    [ "$BRANCH" = "$KEEP_BRANCH" ] && continue

    if ! git fetch -q --no-tags "$REMOTE" "$REF"; then
        echo "::warning::Could not fetch ${BRANCH} — keeping it."
        echo "kept=$BRANCH"
        continue
    fi

    if ! git merge-base --is-ancestor "$SHA" "$BASE_SHA"; then
        echo "::notice::Keeping ${BRANCH}: it carries commits ${BASE_BRANCH} does not have."
        echo "kept=$BRANCH"
        continue
    fi

    if [ "${DRY_RUN:-false}" = "true" ]; then
        echo "deleted=$BRANCH"
        continue
    fi

    if git push -q "$REMOTE" --delete "$BRANCH"; then
        echo "::notice::Deleted ${BRANCH}: it carried no commit of its own."
        echo "deleted=$BRANCH"
    else
        echo "::warning::Could not delete ${BRANCH} — keeping it."
        echo "kept=$BRANCH"
    fi
done <<< "$LISTING"
