#!/usr/bin/env bash
# ─── Decide which Node an auto-resolve agent must run on ─────────────
#
# A test failure on a GPU lane can only be reproduced where that GPU is. An
# agent placed on a Node without it cannot run the failing tests, so it can
# only guess at a fix. When such a lane failed in the attempt being resolved,
# this pins the submission to a Node that has the GPU:
#
#   - a Metal lane (test-mac, test-media-mac, and their matrix entries) to a
#     macOS Node, {"platform":"macos"};
#   - a CUDA lane (test-cuda, test-media-cuda, and their matrix entries) to a
#     Node the host Server labels gpu=cuda (a host Node on a machine with the
#     NVIDIA driver loaded), {"gpu":"cuda"}.
#
# One agent runs on one Node, so when lanes of both kinds failed the Metal
# lanes win, as before CUDA lanes were pinned, and a warning says the CUDA
# failures cannot be reproduced there.
#
# The decision is read from the GitHub API for the completed run, never from
# the staged request: that request was written by the pull request's own
# code, and where a job runs is not something it gets to choose (see
# submit-staged-request.sh).
#
# Failing to list the jobs is an error rather than "no labels". An unpinned
# submission for a Metal failure is the outcome this script exists to
# prevent, and it would look exactly like a correct one.
#
# Usage:
#   remediation-required-labels.sh
#
# Required environment variables:
#   GH_TOKEN      - token for the jobs query
#   REPO          - owner/repo of the run
#   RUN_ID        - the completed "Build and Test" run
#   RUN_ATTEMPT   - the attempt whose failures are being resolved
#
# Outputs (to stdout, and to $GITHUB_OUTPUT when set):
#   required_labels=<JSON object, or empty when any Node will do>
#
# Exit codes:
#   0 - decision made
#   1 - missing arguments, or the jobs could not be listed

set -euo pipefail

: "${REPO:?REPO is required}"
: "${RUN_ID:?RUN_ID is required}"
: "${RUN_ATTEMPT:?RUN_ATTEMPT is required}"

# A transient 5xx/429 while listing the jobs is retried rather than failing the
# step: a single `gh: Server Error (HTTP 502)` here failed a submit whose
# request was already staged and left the pull request waiting on an agent that
# was never sent. A wrong request (a 4xx) still fails at once.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=tools/ci/github-api.sh
. "$SCRIPT_DIR/github-api.sh"

MACOS_LABELS='{"platform":"macos"}'
CUDA_LABELS='{"gpu":"cuda"}'

emit() {
    echo "required_labels=$1"
    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "required_labels=$1" >> "$GITHUB_OUTPUT"
    fi
}

FAILED_JOBS=$(ci_gh_api --paginate \
    "/repos/$REPO/actions/runs/$RUN_ID/attempts/$RUN_ATTEMPT/jobs" \
    --jq '.jobs[] | select(.conclusion == "failure" or .conclusion == "timed_out") | .name') || {
    echo "::error::Could not list the jobs of run $RUN_ID attempt $RUN_ATTEMPT — cannot tell whether a GPU lane failed"
    exit 1
}

# The lanes are named exactly, so a new GPU lane is added deliberately; the
# wiring tests in test_remediation_required_labels.py keep each list equal to
# the jobs analysis.yaml runs on that GPU, so a rename fails CI.
METAL_FAILED=""
CUDA_FAILED=""
while IFS= read -r name; do
    case "$name" in
        test-mac|test-media-mac|"test-mac "*|"test-media-mac "*)
            METAL_FAILED="${METAL_FAILED:-$name}"
            ;;
        test-cuda|test-media-cuda|"test-cuda "*|"test-media-cuda "*)
            CUDA_FAILED="${CUDA_FAILED:-$name}"
            ;;
    esac
done <<< "$FAILED_JOBS"

if [ -n "$METAL_FAILED" ]; then
    echo "::notice::Metal lane failed ($METAL_FAILED) — the agent must run on a macOS Node"
    if [ -n "$CUDA_FAILED" ]; then
        echo "::warning::CUDA lane failed too ($CUDA_FAILED); the agent runs on macOS and cannot reproduce it there"
    fi
    emit "$MACOS_LABELS"
elif [ -n "$CUDA_FAILED" ]; then
    echo "::notice::CUDA lane failed ($CUDA_FAILED) — the agent must run on a Node labelled gpu=cuda"
    emit "$CUDA_LABELS"
else
    echo "::notice::No GPU lane failed — any Node may take the job"
    emit ""
fi
