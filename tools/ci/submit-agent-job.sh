#!/usr/bin/env bash
# ─── Submit a job to the FlowTree coding-agent controller ────────────
#
# Reads a prompt from a file and POSTs it to the FlowTree controller's
# submission endpoint. The workstream is resolved server-side from the
# repository and target branch; when no workstream is registered for that
# combination the controller creates one (see CREATE_WORKSTREAM below), so a
# project gets auto-resolve runs on a branch nobody registered by hand.
#
# ─── What this step confirms, and what it does not ──────────────────
#
# This step confirms ACCEPTANCE — the controller took responsibility for the
# job and issued a jobId (the no-agents / skip / reject cases below all fail or
# report submitted=false instead). It deliberately does NOT wait for the job to
# START on a worker. Confirming start from here would mean polling the
# controller until the job transitions out of SUBMITTED, which is the wrong
# place for that check: a job may legitimately sit queued for minutes waiting
# for a worker whose labels match, far longer than a CI step should block; the
# QA cadence fires several jobs within seconds, so polling each would serialise
# the dispatch; and the runner is ephemeral and cannot babysit a job for its
# whole life. A job that is accepted but never starts is caught on the
# controller instead, which outlives any single run: LostJobRecovery escalates
# it (a workstream message plus an alert naming the job) once it has waited past
# the lost threshold, and recoverPendingJobs re-dispatches still-SUBMITTED jobs
# on the next controller restart. So start-confirmation is left to controller
# recovery by design; this step's job is to make acceptance unambiguous.
#
# Usage:
#   submit-agent-job.sh <prompt-file>
#
# Required environment variables:
#   BRANCH           - target branch for the agent to work on
#   BASE_BRANCH      - base branch for comparison
#
# Optional environment variables:
#   CONTROLLER_URL    - FlowTree controller base URL. Takes precedence over
#                       CONTROLLER_HOST/CONTROLLER_PORT when set. Use this to
#                       reach the controller through the public Cloudflare
#                       Access tunnel (e.g. https://flowtree.almostrealism.ai)
#                       from a cloud runner.
#   CONTROLLER_HOST   - FlowTree controller hostname (default: localhost).
#                       Used only when CONTROLLER_URL is unset; reaches the
#                       controller directly on the closed network.
#   CONTROLLER_PORT   - FlowTree controller port     (default: 7780)
#   CF_ACCESS_CLIENT_ID     - Cloudflare Access service token client ID;
#                             sent as CF-Access-Client-Id header when set
#   CF_ACCESS_CLIENT_SECRET - Cloudflare Access service token client secret;
#                             sent as CF-Access-Client-Secret header when set
#   REPO_URL          - repository the branch belongs to. Defaults to
#                       "git@github.com:$GITHUB_REPOSITORY.git" when running in
#                       GitHub Actions, so no project needs to set it; set it
#                       explicitly for a host other than github.com. Sent as
#                       repoUrl: it disambiguates the workstream lookup, and a
#                       workstream created on demand is both identified by it
#                       and cloned from it — hence the SSH form, matching
#                       register-workstream.sh, so the agent clones with the
#                       same credentials it uses everywhere else. Lookup itself
#                       is insensitive to the URL form.
#   CREATE_WORKSTREAM - create a workstream when none is registered for this
#                       repository and branch (default: true). Set to false to
#                       have the controller reject such a submission instead.
#   SETTLED_CI_TRIGGER - the settled-CI trigger ("deployment:<env>" or
#                       "workflow:<file>") of a workstream this submission
#                       creates. It describes the workstream, not the job, and
#                       is not applied to a workstream that already exists;
#                       register-workstream.sh does that.
#   MAX_TURNS         - agent turn budget             (omitted → workstream default)
#   MAX_BUDGET_USD    - agent dollar budget           (omitted → workstream default)
#   PROTECT_TEST_FILES - have the harness keep every test method that exists
#                       on the base branch exactly as it is for this job
#                       (default: false). It is method-level, not whole-file:
#                       the agent may still add test methods and edit ones it
#                       introduced (see flowtree/runtime/docs/file-staging.md).
#                       Turn it on only for a job whose premise is that the
#                       existing tests are the reference — one sent to make
#                       failing tests pass, or to change code without
#                       changing what its tests assert. Every other job is
#                       held to test-integrity-check, which every branch
#                       meets anyway.
#   ENFORCE_CHANGES   - the job must produce a change (default: false). A run
#                       that leaves none is re-run, up to the cap below; once
#                       the cap is spent with nothing committed the job ends
#                       DEGRADED rather than SUCCESS.
#   MAX_ENFORCE_CHANGES_RETRIES - the cap on those re-runs, over the whole job
#                       (a non-negative integer). 0 means never re-run: an
#                       empty result is reported DEGRADED at once. Omitted →
#                       the field is not sent and the controller's default
#                       applies.
#   OBJECT_ORIENTED_REVIEW_ENABLED - run the object-oriented design review
#                       after the job (true/false). Omitted → the field is not
#                       sent and the controller's default applies (on). The CI
#                       follow-up submitters (auto-review, auto-resolve,
#                       auto-resolve-python) set this to false so the review
#                       runs once on a branch's initial work, not on each pass
#                       of the remediation loop.
#   REMEDIATION_PASS  - mark this submission as an auto-review/auto-resolve
#                       remediation pass (default: false). Only the remediation
#                       submitters set it to true; the controller counts only a
#                       remediation pass against the per-PR cap and records only
#                       a remediation pass's commit as the loop's own (so the cap
#                       resets on a commit no pass produced). Every CI submission
#                       sets `automated`, so the controller must not infer this
#                       from it — a QA, planning or implementation job is
#                       automated but is the primary work a review reviews, not a
#                       pass.
#   SETTLE_WITHOUT_REVIEW - "true" on a remediation pass whose validate run's
#                       gates passed (auto-review-submit sets it from the
#                       auto-review job's gates_passed output). Sent as
#                       settleWithoutReview. When the controller then dispatches
#                       no review — it refuses the pass because automated jobs
#                       are off, or skips it because the same pass already ran on
#                       this commit with no review thread opened since — no
#                       review is coming, so it starts the branch's test run
#                       itself (on every repository of a pull request pair) and
#                       reports the outcome as `settledCi`. A started run is
#                       recorded as a successful `settled-ci` status on
#                       CAP_STATUS_SHA, which the labeller shows as
#                       `ci: full tests`. The controller starts it only while
#                       TRIGGER_COMMIT is still the branch head; a `SUPERSEDED`
#                       outcome (a newer commit was pushed) records nothing on
#                       this commit. Omitted → nothing is sent. Trusted
#                       callers only: a staged request cannot set it.
#   SETTLE_AFTER_JOB  - the name of a job of this workflow run (e.g. "Deploy
#                       rehearsal") that must succeed before the test run is
#                       started on SETTLE_WITHOUT_REVIEW. The submission is then
#                       sent with gatesPassed instead of settleWithoutReview: it
#                       says the pass is a review of a clean commit, so the
#                       controller still skips a companion's review its owner
#                       covers, and asks for no test run, so a review the
#                       controller dispatches goes ahead at once. Only when no
#                       review is coming (a skip the controller marks `settled`,
#                       or a refusal because automated jobs are off, and never
#                       for a companion's `matchedAsDependentRepo`) does the
#                       script wait for that job (GitHub's jobs API; needs
#                       `actions: read`, GITHUB_RUN_ID and GITHUB_REPOSITORY)
#                       and submit again with settleWithoutReview, only when the
#                       job concluded `success`. Any other conclusion, a job it
#                       cannot find or read, or a wait longer than
#                       SETTLE_AFTER_TIMEOUT_SECONDS (default 6000) records the
#                       submission as stopped, never `settled-ci`. Polled every
#                       SETTLE_AFTER_POLL_SECONDS (default 60). Trusted callers
#                       only, like SETTLE_WITHOUT_REVIEW.
#   REVIEW_ENABLED    - run the review phase after the job (true/false).
#                       Omitted → the field is not sent and the controller's
#                       default applies (on). The post-deploy canary sets it
#                       to false: its task is a two-line file write, and a
#                       review pass only adds time and failure modes that are
#                       not the ones it measures.
#   AUTO_CREATE_PR    - auto-create a GitHub PR on success (default: false)
#   PR_DRAFT          - open the auto-created PR as a draft, the convention for
#                       a PR carrying only a plan awaiting approval (default:
#                       false). No effect unless AUTO_CREATE_PR is true.
#   REFUSE_IF_IN_FLIGHT - "true" for a job that must never run beside another on
#                       its workstream, the goal-decomposition round for one
#                       (default: false). Needs WORKSTREAM_ID. Before submitting,
#                       this asks the controller (tools/ci/workstream-idle.sh with
#                       FAIL_CLOSED=true) and, when a job is pending or running on
#                       the workstream or the answer cannot be read, submits
#                       nothing, says so, and exits 0 with submitted=false. It
#                       also sends refuseIfInFlight, so the controller repeats the
#                       check atomically with recording the job and skips it if
#                       another submission got there first. There is no option to
#                       bypass either check.
#   WORKSTREAM_ID     - the workstream REFUSE_IF_IN_FLIGHT checks
#   STARTED_AFTER     - epoch millis; skip if a newer job exists (default: unset)
#   DELAY_SECONDS     - delay execution by this many seconds (default: unset → run immediately)
#   TRIGGER_COMMIT    - commit that triggered this run; the controller uses it
#                       to tell a commit a remediation pass produced from one it
#                       did not, resetting the per-PR cap when the branch gains a
#                       commit no pass produced (default: unset → no reset)
#   DESCRIPTION       - short label for notifications (e.g., "Resolve test failures")
#   FAILING_GATES     - comma-separated gate (CI job) names a remediation pass
#                       is sent for, when its route covers several gates (the
#                       quality-gates route). Sent as the failingGates array.
#                       The controller holds a gate whose last pass ended with
#                       an owner-action verdict (see "Owner action" below) and
#                       still dispatches when another listed gate failed.
#                       Omitted → nothing is sent and the pass's description
#                       identifies what it is for.
#   DEFAULT_PHASE_CONFIG - JSON object applied to every phase that has no
#                       dedicated entry, e.g. '{"model":"opus"}'. Omitted →
#                       the workstream/workspace default applies.
#   PHASE_CONFIGS     - JSON object mapping phase wire names to per-phase
#                       config, e.g. '{"primary":{"model":"opus"}}'. Each named
#                       phase overrides DEFAULT_PHASE_CONFIG field-by-field.
#                       Use this to pin one phase without disturbing the rest.
#   FALLBACK_PHASE_CONFIG - JSON object applied ONLY to phases the target
#                       workstream leaves unset, e.g. '{"runner":"opencode",
#                       "model":"z-ai/glm-4.6","provider":"openrouter"}'. Unlike
#                       DEFAULT_PHASE_CONFIG (which overrides the workstream),
#                       this never overrides a workstream an owner configured on
#                       purpose: a phase the workstream sets keeps its choice.
#                       Sent as fallbackPhaseConfig. The CI remediation
#                       submitters set it from the AR_CI_FALLBACK_PHASE_CONFIG
#                       repository variable so the owner can switch models while
#                       experimenting without a code change. Omitted → nothing is
#                       sent and resolution is byte-for-byte unchanged.
#   FALLBACK_PHASE_CONFIGS - JSON object mapping phase wire names to per-phase
#                       fallback config, e.g. '{"review":{"runner":"opencode"}}'.
#                       Mirrors PHASE_CONFIGS at the fallback level. Sent as
#                       fallbackPhaseConfigs. Omitted → nothing is sent.
#   REQUIRED_LABELS   - JSON object of capability labels the executing Node
#                       must carry, e.g. '{"platform":"macos"}'. Omitted →
#                       the workstream's own requiredLabels apply, and when
#                       it has none any Node may take the job. Use this when
#                       the work only makes sense on a particular machine
#                       (a GPU-backed performance measurement, a toolchain
#                       that exists on one platform).
#   CAP_STATUS_SHA    - the pull request's head commit. A remediation pass
#                       sends it to the controller as `reportedCommit`, the
#                       head the pass's outcome may be reported on
#                       (RemediationOutcomeReporter); it never feeds the per-PR
#                       gate the way TRIGGER_COMMIT does. When the controller
#                       skips a remediation pass because the per-PR cap is
#                       reached, a failing `remediation-cap` commit status is
#                       set on this commit, which tools/ci/pr-status-labels.py
#                       turns into the `ci: review limit` label: the skip
#                       leaves the step green, so nothing else on the pull
#                       request records that the loop stopped. Needs GH_TOKEN
#                       (statuses: write) and GITHUB_REPOSITORY; a failed post
#                       is a warning. A commit nobody's pass produced resets the
#                       controller's count and has no such status, so the label
#                       clears by itself.
#                       The same commit is marked with a successful
#                       `dependent-repo` status when the controller skips the
#                       job because this branch belongs to a workstream another
#                       repository owns and that repository's open pull request
#                       covers it (`matchedAsDependentRepo` on a skip): this
#                       pull request is the companion of that pull request,
#                       whose review and tests cover both, and the labeller
#                       shows `ci: companion` for it rather than
#                       `ci: auto-review` (no review agent was sent from here).
#                       Any other companion submission (a failed check, a
#                       conflict, a review nothing else covers) is dispatched
#                       by the controller on the owning workstream and reported
#                       like any other created job. A skip because work is in
#                       flight on the branch (`refusal: collision`, on the
#                       owning or any other workstream that commits to it), or
#                       because the controller cannot read which jobs are
#                       (`refusal: jobStateUnknown`), sent nobody and is
#                       recorded as a failing `remediation-submitted` status.
#                       When the owner's pull request could not be looked up,
#                       the controller decided nothing and answers 503, which
#                       fails the step like any other controller error.
#                       The rest of the outcome is recorded on the same commit
#                       as the `remediation-submitted` status: `success` when
#                       the controller created a job, `failure` with the reason
#                       when it refused the submission because automated jobs
#                       are off or created no job. A submit step that succeeded
#                       does not by itself prove an agent was sent, so the
#                       labeller reads this status before it shows
#                       `ci: auto-review` or `ci: auto-fix`. A skip because a
#                       newer job is already in flight on the workstream
#                       records nothing: an agent is working. Any other skip
#                       that is neither the cap nor a companion (the pass
#                       already ran on this commit, the remediation state could
#                       not be read) sent nobody and records a failing
#                       `remediation-submitted` status with the reason — unless
#                       the controller started the test run instead (see
#                       SETTLE_WITHOUT_REVIEW), which records `settled-ci`.
#                       Owner action: when the controller skips a pass because
#                       the last pass for the same gate ended with a verdict
#                       only the repository owner can clear (an owner-action
#                       hold; the response carries ownerAction=true and the
#                       gate), CAP_STATUS_SHA is marked with a failing
#                       `owner-action` status naming the gate, which the
#                       labeller shows as `ci: owner action`. It is set on each
#                       new head the hold covers, so the label follows the pull
#                       request until the hold is released.
#   SENSITIVE_FILE_PROTECTION_ENABLED - operator grant, "true"/"false". Sent as
#                       sensitiveFileProtectionEnabled only when "false", which
#                       asks the controller to turn off the harness's
#                       sensitive-file staging locks (CI and test files) for this
#                       job and sign the Sensitive-File-Bypass commit trailer.
#                       Omitted → the controller keeps its default (protection
#                       on). Only a trusted caller sets it (see
#                       tools/ci/detect-protected-file-changes.sh); a staged
#                       request cannot, so never forward it from one.
#   BYPASS_AGENT_PERMISSION_PROMPTS - operator grant, "true"/"false". Sent as
#                       bypassAgentPermissionPrompts only when "true", which
#                       launches this job's agent with its runtime permission
#                       prompts bypassed so it can write under .claude/ (hooks,
#                       settings.json) that the runtime otherwise refuses.
#                       Omitted → the controller keeps its default (prompts
#                       enforced). Trusted callers only, as above.
#
# Exit codes:
#   0 - submission succeeded, OR the controller skipped/rejected it (both leave
#       the step green; a caller tells them apart via the `submitted` output)
#   1 - submission failed (unreachable host, non-200 response, or a 200 that
#       created no job — e.g. "No agents connected")
#
# Outputs (to stdout):
#   job_id=<id>          (on success)
#   workstream_id=<id>   (on success, when the controller reports one)
#
# Outputs (to $GITHUB_OUTPUT, when set):
#   submitted=true       a job was created
#   submitted=false      the controller skipped or rejected the submission
#                        (both exit 0). A caller that registered a workstream
#                        just before this step reads it to retire a workstream
#                        that never got a job; absent output (an exit-1 failure)
#                        reads the same as false.

set -euo pipefail

# ci_gh_api: retry a transient 5xx/429 when marking the head commit with the
# remediation-cap status, so a blip does not lose the only on-PR record that the
# per-PR cap stopped the loop. A 4xx still fails at once.
SUBMIT_SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=tools/ci/github-api.sh
. "$SUBMIT_SCRIPT_DIR/github-api.sh"

PROMPT_FILE="${1:-}"

# Record whether a job was actually created, for a GitHub Actions caller that
# retires a round's workstream when its submission produced none. A skip and a
# rejection both exit 0, so `failure()` alone cannot see them. No-op outside
# Actions, where GITHUB_OUTPUT is unset.
emit_submitted() {
    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "submitted=$1" >> "$GITHUB_OUTPUT"
    fi
}

# Record a skip on the pull request's head commit (CAP_STATUS_SHA) as a commit
# status: $1 names the status for the log, $2 is its description, and the rest
# are the `-f state=... -f context=...` fields. A missing head commit or token
# marks nothing; a failed post is a warning, never a failure.
mark_head_commit() {
    local name="$1" description="$2"
    shift 2
    if [ -z "${CAP_STATUS_SHA:-}" ] || [ -z "${GH_TOKEN:-}" ] || [ -z "${GITHUB_REPOSITORY:-}" ]; then
        return 0
    fi
    if ci_gh_api -X POST "/repos/${GITHUB_REPOSITORY}/statuses/${CAP_STATUS_SHA}" \
            "$@" -f description="${description:0:140}" > /dev/null; then
        echo "::notice::Marked ${CAP_STATUS_SHA} with the ${name} status"
    else
        echo "::warning::Could not set the ${name} status on ${CAP_STATUS_SHA}"
    fi
}

# Mark this pull request as the companion of the one whose workstream owns the
# branch (the `dependent-repo` status); $1 is the controller's response body.
mark_dependent() {
    local owner
    owner=$(echo "$1" | jq -r '.workstreamId // empty')
    mark_head_commit dependent-repo \
        "Companion: the owning repository's pull request runs the review and tests${owner:+ (workstream ${owner})}" \
        -f state=success -f context=dependent-repo
}

# Record that the controller started the branch's test run because no review
# is coming (see SETTLE_WITHOUT_REVIEW): $1 is the controller's response body,
# $2 why no review was dispatched. Returns non-zero when no run was started, so
# the caller records the submission as stopped instead.
mark_settled_ci() {
    local outcome
    outcome=$(echo "$1" | jq -r '.settledCi // empty')
    case "$outcome" in
        STARTED|ALREADY_STARTED)
            echo "::notice::No review was dispatched ($2); the controller started the full test run ($outcome)"
            # The target names the validate run that settled, so the labeller
            # can tell this run's settlement from an overlapping run's.
            local target=()
            if [ -n "${GITHUB_RUN_ID:-}" ] && [ -n "${GITHUB_REPOSITORY:-}" ]; then
                target=(-f "target_url=${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}")
            fi
            mark_head_commit settled-ci "No review dispatched ($2); the full test run was started" \
                -f state=success -f context=settled-ci ${target[@]+"${target[@]}"}
            ;;
        SUPERSEDED)
            # A newer commit replaced this one; its own pipeline decides whether
            # its tests start, so nothing is recorded on this commit.
            echo "::notice::No review was dispatched ($2); the branch head has moved past this commit, so no test run was started for it"
            ;;
        "") return 1 ;;
        *)
            echo "::warning::No review was dispatched ($2) and the controller could not start the full test run ($outcome)"
            return 1
            ;;
    esac
}

# Record how a remediation submission ended as the `remediation-submitted`
# status on CAP_STATUS_SHA: $1 is the state, $2 the description.
mark_submission() {
    mark_head_commit remediation-submitted "$2" -f state="$1" -f context=remediation-submitted
}

if [ -z "$PROMPT_FILE" ]; then
    echo "Usage: $0 <prompt-file>" >&2
    exit 1
fi

for var in BRANCH BASE_BRANCH; do
    if [ -z "${!var:-}" ]; then
        echo "ERROR: ${var} is not set." >&2
        exit 1
    fi
done

# Resolve the controller endpoint. CONTROLLER_URL (the Cloudflare-tunnelled
# public URL) takes precedence; otherwise fall back to building the URL from
# CONTROLLER_HOST/CONTROLLER_PORT for callers that reach the controller
# directly on the closed network.
if [ -n "${CONTROLLER_URL:-}" ]; then
    CONTROLLER_BASE="${CONTROLLER_URL%/}"
else
    CONTROLLER_HOST="${CONTROLLER_HOST:-localhost}"
    CONTROLLER_PORT="${CONTROLLER_PORT:-7780}"
    CONTROLLER_BASE="http://${CONTROLLER_HOST}:${CONTROLLER_PORT}"
fi

PROMPT=$(cat "$PROMPT_FILE")

# The repository is half of the (repository, branch) pair that identifies a
# workstream. GITHUB_REPOSITORY is always exported inside a workflow, so this
# default covers every caller running in GitHub Actions with no per-project
# setup at all.
if [ -z "${REPO_URL:-}" ] && [ -n "${GITHUB_REPOSITORY:-}" ]; then
    REPO_URL="git@github.com:${GITHUB_REPOSITORY}.git"
fi

CREATE_WORKSTREAM="${CREATE_WORKSTREAM:-true}"
case "$CREATE_WORKSTREAM" in
    true|false) ;;
    *)
        echo "ERROR: CREATE_WORKSTREAM must be true or false (got: $CREATE_WORKSTREAM)" >&2
        exit 1
        ;;
esac

REFUSE_IF_IN_FLIGHT="${REFUSE_IF_IN_FLIGHT:-false}"
case "$REFUSE_IF_IN_FLIGHT" in
    true|false) ;;
    *)
        echo "ERROR: REFUSE_IF_IN_FLIGHT must be true or false (got: $REFUSE_IF_IN_FLIGHT)" >&2
        exit 1
        ;;
esac
if [ "$REFUSE_IF_IN_FLIGHT" = "true" ]; then
    if [ -z "${WORKSTREAM_ID:-}" ]; then
        echo "ERROR: REFUSE_IF_IN_FLIGHT=true needs WORKSTREAM_ID." >&2
        exit 1
    fi
    IN_FLIGHT=$(FAIL_CLOSED=true GITHUB_OUTPUT="" bash "$SUBMIT_SCRIPT_DIR/workstream-idle.sh" \
        | sed -n 's/^inflight=//p')
    if [ "$IN_FLIGHT" != "false" ]; then
        echo "::notice::Not submitted: a job is already pending or running on workstream ${WORKSTREAM_ID} (or its jobs could not be read), and this job must not run beside it."
        if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
            echo "Agent job for \`$BRANCH\` was not submitted — a job is already in flight on workstream ${WORKSTREAM_ID}." >> "$GITHUB_STEP_SUMMARY"
        fi
        emit_submitted false
        exit 0
    fi
fi

ENDPOINT="${CONTROLLER_BASE}/api/submit"

# Build the JSON payload; maxTurns and maxBudgetUsd are omitted by default
# so the workstream's own defaults are used. Include them only when
# explicitly provided via environment variables.
PAYLOAD=$(jq -n \
    --arg prompt "$PROMPT" \
    --arg branch "$BRANCH" \
    --arg base "$BASE_BRANCH" \
    --argjson protect "${PROTECT_TEST_FILES:-false}" \
    --argjson enforce "${ENFORCE_CHANGES:-false}" \
    --argjson autopr "${AUTO_CREATE_PR:-false}" \
    --argjson prdraft "${PR_DRAFT:-false}" \
    --argjson automated true \
    --argjson remediation "${REMEDIATION_PASS:-false}" \
    --argjson createws "$CREATE_WORKSTREAM" \
    '{
        prompt: $prompt,
        targetBranch: $branch,
        baseBranch: $base,
        protectTestFiles: $protect,
        enforceChanges: $enforce,
        autoCreatePr: $autopr,
        createPrAsDraft: $prdraft,
        automated: $automated,
        remediationPass: $remediation,
        createWorkstreamIfMissing: $createws
    }')

if [ -n "${REPO_URL:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg r "$REPO_URL" '. + {repoUrl: $r}')
fi

if [ -n "${SETTLED_CI_TRIGGER:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg t "$SETTLED_CI_TRIGGER" '. + {settledCiTrigger: $t}')
fi

if [ -n "${DESCRIPTION:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg d "$DESCRIPTION" '. + {description: $d}')
fi

if [ -n "${MAX_TURNS:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson t "$MAX_TURNS" '. + {maxTurns: $t}')
fi

if [ -n "${MAX_BUDGET_USD:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson b "$MAX_BUDGET_USD" '. + {maxBudgetUsd: $b}')
fi

# Phase configuration is passed through as parsed JSON rather than a string:
# the controller reads `defaultPhaseConfig` / `phaseConfigs` as objects. jq
# fails loudly on malformed input here, which is the right moment to find out
# — a job that silently ran on the wrong model would look like a successful
# run whose results are not what was asked for.
if [ -n "${DEFAULT_PHASE_CONFIG:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson c "$DEFAULT_PHASE_CONFIG" \
        '. + {defaultPhaseConfig: $c}')
fi

if [ -n "${PHASE_CONFIGS:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson c "$PHASE_CONFIGS" \
        '. + {phaseConfigs: $c}')
fi

# Fallback phase config, applied by the controller only to phases the target
# workstream leaves unset. Parsed as JSON for the same reason as the fields
# above: a malformed value should fail loudly here, not run on the wrong model.
# When the variable is unset nothing is added, so the payload is byte-for-byte
# what it is today.
if [ -n "${FALLBACK_PHASE_CONFIG:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson c "$FALLBACK_PHASE_CONFIG" \
        '. + {fallbackPhaseConfig: $c}')
fi

if [ -n "${FALLBACK_PHASE_CONFIGS:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson c "$FALLBACK_PHASE_CONFIGS" \
        '. + {fallbackPhaseConfigs: $c}')
fi

# Node routing labels, parsed the same way and for the same reason: a job
# that was meant for the GPU fleet but ran on whatever Node was free would
# report measurements from the wrong machine as though they were the ones
# asked for.
if [ -n "${REQUIRED_LABELS:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson l "$REQUIRED_LABELS" \
        '. + {requiredLabels: $l}')
fi

# The object-oriented design review defaults to on at the controller, so the
# field is sent only when a caller explicitly chooses a value. The CI
# remediation submitters pass false to keep the review off the follow-up jobs
# they run in a loop; everything else omits it and gets the default.
if [ -n "${OBJECT_ORIENTED_REVIEW_ENABLED:-}" ]; then
    case "$OBJECT_ORIENTED_REVIEW_ENABLED" in
        true|false) ;;
        *)
            echo "ERROR: OBJECT_ORIENTED_REVIEW_ENABLED must be true or false (got: $OBJECT_ORIENTED_REVIEW_ENABLED)" >&2
            exit 1
            ;;
    esac
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson o "$OBJECT_ORIENTED_REVIEW_ENABLED" \
        '. + {objectOrientedReviewEnabled: $o}')
fi

# The review phase defaults to on at the controller, so, like the
# object-oriented review above, the field is sent only when a caller chooses.
if [ -n "${REVIEW_ENABLED:-}" ]; then
    case "$REVIEW_ENABLED" in
        true|false) ;;
        *)
            echo "ERROR: REVIEW_ENABLED must be true or false (got: $REVIEW_ENABLED)" >&2
            exit 1
            ;;
    esac
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson r "$REVIEW_ENABLED" \
        '. + {reviewEnabled: $r}')
fi

if [ -n "${SETTLE_WITHOUT_REVIEW:-}" ]; then
    case "$SETTLE_WITHOUT_REVIEW" in
        true|false) ;;
        *)
            echo "ERROR: SETTLE_WITHOUT_REVIEW must be true or false (got: $SETTLE_WITHOUT_REVIEW)" >&2
            exit 1
            ;;
    esac
    if [ "$SETTLE_WITHOUT_REVIEW" = "true" ]; then
        if [ -z "${SETTLE_AFTER_JOB:-}" ]; then
            PAYLOAD=$(echo "$PAYLOAD" | jq '. + {settleWithoutReview: true}')
        else
            PAYLOAD=$(echo "$PAYLOAD" | jq '. + {gatesPassed: true}')
        fi
    fi
fi

if [ -n "${MAX_ENFORCE_CHANGES_RETRIES:-}" ]; then
    case "$MAX_ENFORCE_CHANGES_RETRIES" in
        *[!0-9]*)
            echo "ERROR: MAX_ENFORCE_CHANGES_RETRIES must be a non-negative integer (got: $MAX_ENFORCE_CHANGES_RETRIES)" >&2
            exit 1
            ;;
    esac
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson m "$MAX_ENFORCE_CHANGES_RETRIES" \
        '. + {maxEnforceChangesRetries: $m}')
fi

# Operator grants that let this job edit protected files, sent only in the
# direction that lifts a protection so the default (fully protected) applies
# whenever the knob is unset. The controller signs the Sensitive-File-Bypass
# trailer itself; this script never sends a signature.
if [ -n "${SENSITIVE_FILE_PROTECTION_ENABLED:-}" ]; then
    case "$SENSITIVE_FILE_PROTECTION_ENABLED" in
        true|false) ;;
        *)
            echo "ERROR: SENSITIVE_FILE_PROTECTION_ENABLED must be true or false (got: $SENSITIVE_FILE_PROTECTION_ENABLED)" >&2
            exit 1
            ;;
    esac
    if [ "$SENSITIVE_FILE_PROTECTION_ENABLED" = "false" ]; then
        PAYLOAD=$(echo "$PAYLOAD" | jq '. + {sensitiveFileProtectionEnabled: false}')
    fi
fi

if [ -n "${BYPASS_AGENT_PERMISSION_PROMPTS:-}" ]; then
    case "$BYPASS_AGENT_PERMISSION_PROMPTS" in
        true|false) ;;
        *)
            echo "ERROR: BYPASS_AGENT_PERMISSION_PROMPTS must be true or false (got: $BYPASS_AGENT_PERMISSION_PROMPTS)" >&2
            exit 1
            ;;
    esac
    if [ "$BYPASS_AGENT_PERMISSION_PROMPTS" = "true" ]; then
        PAYLOAD=$(echo "$PAYLOAD" | jq '. + {bypassAgentPermissionPrompts: true}')
    fi
fi

if [ "$REFUSE_IF_IN_FLIGHT" = "true" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq '. + {refuseIfInFlight: true}')
fi

if [ -n "${STARTED_AFTER:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg t "$STARTED_AFTER" '. + {startedAfter: $t}')
fi

if [ -n "${DELAY_SECONDS:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson d "$DELAY_SECONDS" '. + {delaySeconds: $d}')
fi

if [ -n "${TRIGGER_COMMIT:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg c "$TRIGGER_COMMIT" '. + {triggerCommit: $c}')
fi

if [ -n "${FAILING_GATES:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg g "$FAILING_GATES" \
        '. + {failingGates: ($g | split(",") | map(select(length > 0)))}')
fi

# The head a remediation pass is sent for, so the controller reports the pass's
# outcome only on that commit. Unlike triggerCommit it does not feed the per-PR
# gate; a conflict-resolution pass names its head only this way.
if [ "${REMEDIATION_PASS:-false}" = "true" ] && [ -n "${CAP_STATUS_SHA:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg c "$CAP_STATUS_SHA" '. + {reportedCommit: $c}')
fi

# Send Cloudflare Access service-token headers when provided so the request
# is authorized through the tunnel in front of the controller.
CURL_ARGS=(-s -w "\n%{http_code}" -X POST -H "Content-Type: application/json")

if [ -n "${CF_ACCESS_CLIENT_ID:-}" ] && [ -n "${CF_ACCESS_CLIENT_SECRET:-}" ]; then
    CURL_ARGS+=(-H "CF-Access-Client-Id: ${CF_ACCESS_CLIENT_ID}")
    CURL_ARGS+=(-H "CF-Access-Client-Secret: ${CF_ACCESS_CLIENT_SECRET}")
fi

# POST $PAYLOAD to the controller and set BODY to its answer; an unreachable
# controller or a non-200 answer fails the step.
post_payload() {
    local response curl_exit=0 http_code
    response=$(curl "${CURL_ARGS[@]}" -d "$PAYLOAD" "$ENDPOINT") || curl_exit=$?
    if [ "$curl_exit" -ne 0 ]; then
        echo "::error::curl failed (exit code $curl_exit) — controller may be unreachable at ${CONTROLLER_BASE}"
        exit 1
    fi
    http_code=$(echo "$response" | tail -1)
    BODY=$(echo "$response" | sed '$d')
    echo "Response ($http_code): $BODY"
    if [ "$http_code" != "200" ]; then
        echo "::error::Agent job submission failed (HTTP $http_code): $BODY"
        exit 1
    fi
}

# Whether the controller's answer in BODY means no review is coming: a skip
# that settled the loop, or a refusal because automated jobs are off. A
# companion answer (matchedAsDependentRepo) is never one: no run starts for it.
no_review_coming() {
    [ "$(echo "$BODY" | jq -r '.matchedAsDependentRepo == true')" != "true" ] || return 1
    [ "$(echo "$BODY" | jq -r '.skipped == true and .settled == true')" = "true" ] \
        || [ "$(echo "$BODY" | jq -r '.automated == true and .ok == false')" = "true" ]
}

# Print the conclusion of the job named $1 in this workflow run once it has
# completed: GitHub's conclusion, or missing/unreadable/timed-out when it cannot
# be known. Polls while the job is queued or running.
await_job_conclusion() {
    local name="$1" deadline listing state
    deadline=$(( $(date +%s) + ${SETTLE_AFTER_TIMEOUT_SECONDS:-6000} ))
    if [ -z "${GITHUB_RUN_ID:-}" ] || [ -z "${GITHUB_REPOSITORY:-}" ]; then
        echo "unreadable"
        return
    fi
    while :; do
        state="unreadable"
        if listing=$(ci_gh_api --paginate \
                "/repos/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}/jobs?filter=latest&per_page=100"); then
            state=$(printf '%s' "$listing" | jq -rs --arg n "$name" \
                '[.[].jobs[]? | select(.name == $n)] | if length == 0 then "missing"
                 elif .[0].status != "completed" then "pending"
                 else (.[0].conclusion // "unknown") end' 2>/dev/null) || state="unreadable"
            [ -n "$state" ] || state="unreadable"
        fi
        if [ "$state" != "pending" ]; then
            echo "$state"
            return
        fi
        if [ "$(date +%s)" -ge "$deadline" ]; then
            echo "timed-out"
            return
        fi
        sleep "${SETTLE_AFTER_POLL_SECONDS:-60}"
    done
}

post_payload

# The settlement held back for SETTLE_AFTER_JOB: no review is coming, so wait
# for that job, and ask again with settleWithoutReview only when it succeeded.
if [ "${SETTLE_WITHOUT_REVIEW:-false}" = "true" ] && [ -n "${SETTLE_AFTER_JOB:-}" ] && no_review_coming; then
    echo "::notice::No review is coming; waiting for '${SETTLE_AFTER_JOB}' before the full test run is started"
    SETTLE_AFTER_CONCLUSION=$(await_job_conclusion "$SETTLE_AFTER_JOB")
    if [ "$SETTLE_AFTER_CONCLUSION" != "success" ]; then
        echo "::warning::'${SETTLE_AFTER_JOB}' ended ${SETTLE_AFTER_CONCLUSION}; the full test run is not started for this commit"
        mark_submission failure "No review dispatched, and ${SETTLE_AFTER_JOB} ended ${SETTLE_AFTER_CONCLUSION}: the full test run was not started"
        emit_submitted false
        exit 0
    fi
    PAYLOAD=$(echo "$PAYLOAD" | jq '. + {settleWithoutReview: true}')
    post_payload
fi

# A skip is a successful response, so the step stays green; a warning and a
# summary line keep a request the controller dropped from passing unnoticed.
SKIPPED=$(echo "$BODY" | jq -r '.skipped // empty')
if [ "$SKIPPED" = "true" ]; then
    REASON=$(echo "$BODY" | jq -r '.reason // "unknown"')
    echo "::warning::Agent job skipped by the controller: $REASON"
    if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
        echo "Agent job for \`$BRANCH\` was not submitted — the controller skipped it: $REASON" >> "$GITHUB_STEP_SUMMARY"
    fi
    DEPENDENT=$(echo "$BODY" | jq -r '.matchedAsDependentRepo // empty')
    # The controller's collision reason is longer than a status description may
    # be, so the status below names the blocking jobs instead.
    if [ "$(echo "$BODY" | jq -r '.refusal // empty')" = "collision" ]; then
        REASON="in flight on the branch: $(echo "$BODY" | jq -r '[.blockingJobs[]?.jobId] | join(", ")')"
    fi
    # RemediationBudgetGuard's cap reason; see CAP_STATUS_SHA above. A newer
    # job, or any job in flight (REFUSE_IF_IN_FLIGHT), means an agent is working;
    # an owner-action hold sent nobody and waits on the owner; every other skip
    # (the pass already ran on this commit, remediation state unreadable) sent nobody.
    if [ "$(echo "$BODY" | jq -r '.ownerAction // empty')" = "true" ]; then
        OWNER_GATE=$(echo "$BODY" | jq -r '.gate // empty')
        mark_head_commit owner-action "Owner action required for ${OWNER_GATE:-a gate}: $REASON" \
            -f state=failure -f context=owner-action
    else
        case "$REASON" in
            *"remediation cap"*)
                mark_head_commit remediation-cap "$REASON" -f state=failure -f context=remediation-cap ;;
            *[Nn]"ewer job exists"*|*"already in flight"*) ;;
            *)
                [ "$DEPENDENT" = "true" ] \
                    || mark_settled_ci "$BODY" "the pass already ran on this commit" \
                    || mark_submission failure "The controller skipped the submission: $REASON" ;;
        esac
    fi
    # The branch belongs to a workstream another repository owns: that
    # repository's pull request runs the review and tests for both, so this one
    # is its companion, not a pull request a review agent was sent for.
    if [ "$DEPENDENT" = "true" ]; then
        mark_dependent "$BODY"
    fi
    emit_submitted false
    exit 0
fi

# Check if automated jobs are disabled
AUTOMATED_REJECTED=$(echo "$BODY" | jq -r 'if .automated == true and .ok == false then "true" else "false" end')
if [ "$AUTOMATED_REJECTED" = "true" ]; then
    echo "::notice::Automated job submission rejected — automated jobs are currently disabled on the controller"
    # With automated jobs off a companion is still its owner's to test, and a
    # pass whose gates passed has its test run started by the controller.
    if [ "$(echo "$BODY" | jq -r '.matchedAsDependentRepo // empty')" = "true" ]; then
        mark_dependent "$BODY"
    elif ! mark_settled_ci "$BODY" "automated jobs are off"; then
        mark_submission failure "Automated jobs are off on the controller; no agent was sent"
    fi
    emit_submitted false
    exit 0
fi

# A 200 response is not proof a job was created. The controller answers
# {"ok":false,"error":"No agents connected"} with HTTP 200 when no worker is
# connected (FlowTreeApiEndpoint.handleSubmit), and that path is neither a skip
# nor an automated rejection — so without this guard the final emit_submitted
# below would mark a job as created when none exists, and the caller's retire
# step would leave the newly registered workstream orphaned. The controller
# issues a jobId only when it creates a job, so a response without one is a
# failed submission, reported as submitted=false and a non-zero exit so the
# dropped request is visible.
JOB_ID=$(echo "$BODY" | jq -r '.jobId // empty')
if [ -z "$JOB_ID" ]; then
    ERROR=$(echo "$BODY" | jq -r '.error // "controller returned no jobId"')
    echo "::error::Agent job was not created: $ERROR"
    mark_submission failure "No agent job was created: $ERROR"
    emit_submitted false
    exit 1
fi
echo "job_id=$JOB_ID"
echo "workstream_id=$(echo "$BODY" | jq -r '.workstreamId // empty')"
echo "Agent job submitted: $JOB_ID"
emit_submitted true
mark_submission success "An agent job was submitted"

if [ "$(echo "$BODY" | jq -r '.companionDispatch // empty')" = "true" ]; then
    echo "::notice::This branch belongs to workstream $(echo "$BODY" | jq -r '.workstreamId // "unknown"') of another repository; the job was dispatched there, working in this repository's checkout"
fi

if [ "$(echo "$BODY" | jq -r '.workstreamCreated // empty')" = "true" ]; then
    WS_ID=$(echo "$BODY" | jq -r '.workstreamId // "unknown"')
    echo "::notice::Created workstream $WS_ID for ${REPO_URL:-this repository} on branch $BRANCH"
fi
