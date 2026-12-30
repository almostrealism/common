#!/usr/bin/env bash
# ─── Build a QA-round prompt for the FlowTree agent ──────────────────
#
# The one prompt builder the reusable qa-round.yaml workflow runs. Every
# recurring QA round used to have its own build-<round>-prompt.sh that
# validated a fixed variable list and substituted it by hand; this builder
# replaces all of them with one that works from inputs.
#
# It renders either a framework built-in template chosen by a short selector,
# or a template the calling repository supplies by path — read as data from the
# caller's checkout and never executed, exactly as implement-plan.yaml reads a
# dispatched branch's plan. The round's variables are substituted and the
# builder fails if any ${...} placeholder survives, since nothing downstream
# inspects the prompt and a forgotten one would travel into the agent's
# instructions verbatim.
#
# Usage:
#   build-qa-round-prompt.sh <caller-root> <output-file>
#
# Required environment variables:
#   BRANCH          - branch name for the round's work
#   BASE_BRANCH     - base branch (the caller's default branch)
#   PROMPT          - a built-in selector (defect-hunt | doc-qa |
#                     consolidation | flaky-hunt | backlog-triage |
#                     post-merge-sweep | stalled-pr | retrospective), or the
#                     path, relative to <caller-root>, of a template the
#                     caller supplies
#
# Optional environment variables:
#   REPO_URL             - the round's repository, substituted as ${REPO_URL}
#   TEMPLATE_VARS        - JSON object of extra ${NAME} substitutions, e.g.
#                          {"REVIEW_SINCE":"14 days ago"}. Keys must be
#                          upper-case identifiers.
#   TEST_RUNNER_FRAGMENT - the published fragment a built-in template includes
#                          for test-runner / tooling guidance (default:
#                          test-runner-maven.txt). A non-Maven consumer passes
#                          test-runner-generic.txt (or another published one).
#
# The retrospective built-in reads four more, each with a default that
# reproduces this framework's own (public, framework-owned) round, so a
# consuming repository overrides only what differs through TEMPLATE_VARS:
#   REPORT_DIR              - where the report and ledger live (default:
#                             docs/qa/retrospectives).
#   VISIBILITY_FRAGMENT     - the @include fragment stating what the report may
#                             name: retrospective-public.txt (default) for a
#                             public repository, retrospective-private.txt for a
#                             private one.
#   FINDINGS_FRAGMENT       - the @include fragment stating where a finding's
#                             proposal lands: retrospective-findings-owner.txt
#                             (default) for the repository that owns the shared
#                             harness, retrospective-findings-consumer.txt for a
#                             consuming repository, which files harness findings
#                             as tracker tasks instead of editing files it does
#                             not own.
#   FRAMEWORK_TRACKER_PROJECT - the tracker project a consuming repository files
#                             its harness findings into; named only by the
#                             consumer findings fragment.
#   TRACKER_PROJECT      - the name of the tracker project the round acts on.
#                          For the backlog-triage template only, it defaults to
#                          the repository name from REPO_URL with its first
#                          letter capitalised, which is this framework's own
#                          project; a consuming repository whose project is
#                          named differently passes it through TEMPLATE_VARS.
#                          Other templates have no default (see below).
#   MIN_INTERVAL_DAYS    - the round's configured interval in days (qa-round.yaml
#                          passes its min-interval-days input). When set, the
#                          builder derives the round's look-back window from it
#                          at the time the round runs and substitutes:
#                            ${LOOKBACK_DAYS}  - 1.5 x the interval, rounded up,
#                                                and always at least one day more
#                                                than the interval, so a round
#                                                that runs late still overlaps
#                                                the previous one;
#                            ${LOOKBACK_SINCE} - the UTC start of that window,
#                                                e.g. 2026-12-11T18:00:00Z.
#                          Unset leaves both unsubstituted, so a template that
#                          names them fails the build rather than receiving a
#                          made-up window. Neither may be set through
#                          TEMPLATE_VARS: the window follows the interval.
#   LEADS_FILE           - path to a file whose contents the round's workflow
#                          computed before the prompt was built (e.g. the flaky
#                          round's observed-flake evidence). Its text replaces
#                          ${LEADS} in the template. A template that names
#                          ${LEADS} without this set — or with a missing or
#                          empty file — gets an empty section; a template that
#                          does not name it is unaffected.
#
# The post-merge-sweep and stalled-pr built-ins read TRACKER_PROJECT, the
# name of the caller's own tracker project, from TEMPLATE_VARS. It has no
# default: a caller that omits it fails the build on the surviving placeholder
# rather than having the round guess which project is its own.
#
# Exit codes:
#   0 - prompt written successfully
#   1 - invalid arguments, missing env vars, or an unsubstituted placeholder

set -euo pipefail

CALLER_ROOT="${1:-}"
OUTPUT_FILE="${2:-}"

if [ -z "$CALLER_ROOT" ] || [ -z "$OUTPUT_FILE" ]; then
    echo "Usage: $0 <caller-root> <output-file>" >&2
    exit 1
fi

for var in BRANCH BASE_BRANCH PROMPT; do
    if [ -z "${!var:-}" ]; then
        echo "ERROR: ${var} is not set." >&2
        exit 1
    fi
done

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=tools/ci/prompts/prompt-render.sh
source "${SCRIPT_DIR}/prompt-render.sh"

# Always available to every template; REPO_URL is substituted even when empty,
# so a template that does not name it is unaffected. REPORT_DIR joins NAMES
# below so it is substituted for every round; it is empty unless a round (the
# retrospective) gives it a value, so set -u stays satisfied when it is unused.
export REPO_URL="${REPO_URL:-}"
export REPORT_DIR="${REPORT_DIR:-}"
export TEST_RUNNER_FRAGMENT="${TEST_RUNNER_FRAGMENT:-test-runner-maven.txt}"

# The round-computed leads section (the flaky round's observed-flake evidence).
# It is a whole multi-line block, so it cannot travel as a TEMPLATE_VARS value
# (those are single-line); the workflow writes it to LEADS_FILE and it is
# substituted for ${LEADS} here. Absent, missing or empty leaves ${LEADS} empty,
# which a template that names it renders as a blank section and one that does
# not name it ignores.
LEADS=""
if [ -n "${LEADS_FILE:-}" ] && [ -s "${LEADS_FILE}" ]; then
    LEADS="$(quote_ci_output < "${LEADS_FILE}")"
fi
export LEADS

# A built-in selector names a framework template; anything else is a path,
# relative to the caller's checkout, read as data. Reject an absolute path or
# one that climbs out of the checkout.
case "$PROMPT" in
    defect-hunt|doc-qa|consolidation|flaky-hunt|backlog-triage|post-merge-sweep|stalled-pr)
        TEMPLATE="${SCRIPT_DIR}/${PROMPT}.txt"
        ;;
    retrospective)
        TEMPLATE="${SCRIPT_DIR}/retrospective.txt"
        # The retrospective's defaults reproduce this framework's own round — a
        # public, framework-owned repository writing into docs/qa/retrospectives.
        # A consuming repository overrides each through TEMPLATE_VARS (they are
        # not reserved). REPORT_DIR is substituted into the prompt body, so it is
        # already in NAMES; the two fragment names are resolved only in the
        # template's @include lines, so they are exported but never substituted.
        export REPORT_DIR="${REPORT_DIR:-docs/qa/retrospectives}"
        export VISIBILITY_FRAGMENT="${VISIBILITY_FRAGMENT:-retrospective-public.txt}"
        export FINDINGS_FRAGMENT="${FINDINGS_FRAGMENT:-retrospective-findings-owner.txt}"
        ;;
    /*|../*|*/../*|*/..)
        echo "ERROR: a caller template path must be relative and stay inside the checkout: ${PROMPT}" >&2
        exit 1
        ;;
    *)
        TEMPLATE="${CALLER_ROOT%/}/${PROMPT}"
        ;;
esac

if [ ! -f "$TEMPLATE" ]; then
    echo "ERROR: Template not found at ${TEMPLATE}" >&2
    exit 1
fi

# The names substituted into the template: the three the workflow always
# supplies, the report location (empty unless a round sets it), the
# round-computed leads section, plus every key the caller listed in
# TEMPLATE_VARS.
NAMES=(BRANCH BASE_BRANCH REPO_URL REPORT_DIR LEADS)

# The backlog triage alone has a default tracker project: the repository's name
# from REPO_URL, capitalised, which is this framework's own project for its own
# round (passed by path, so matched by file name rather than by selector). A
# caller names a differently named project through TEMPLATE_VARS, exported below,
# which overrides this default. Every other template that names
# ${TRACKER_PROJECT} (the post-merge sweep, the stalled-pull-request round) has
# no default, so a caller that omits it fails on the surviving placeholder rather
# than having the round guess which project is its own.
if [ "$(basename "$TEMPLATE")" = "backlog-triage.txt" ]; then
    REPO_NAME="${REPO_URL##*/}"
    REPO_NAME="${REPO_NAME%.git}"
    export TRACKER_PROJECT="${TRACKER_PROJECT:-$(printf '%s' "${REPO_NAME:0:1}" | tr '[:lower:]' '[:upper:]')${REPO_NAME:1}}"
    NAMES+=(TRACKER_PROJECT)
fi

# The look-back window, derived from the round's interval at the moment the round
# runs; see MIN_INTERVAL_DAYS in the header. Computed by python3, as TEMPLATE_VARS
# is, so it does not depend on a GNU or BSD date.
if [ -n "${MIN_INTERVAL_DAYS:-}" ]; then
    WINDOW="$(python3 -c '
import datetime, math, os, sys
raw = os.environ["MIN_INTERVAL_DAYS"].strip()
try:
    interval = float(raw)
except ValueError:
    interval = -1.0
if not math.isfinite(interval) or interval < 0:
    sys.stderr.write("MIN_INTERVAL_DAYS must be a non-negative number of days: %r\n" % raw)
    sys.exit(1)
days = max(math.ceil(interval * 1.5), math.ceil(interval + 1))
now = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0)
since = now - datetime.timedelta(days=days)
print("%d %s" % (days, since.strftime("%Y-%m-%dT%H:%M:%SZ")))
')"
    export LOOKBACK_DAYS="${WINDOW%% *}"
    export LOOKBACK_SINCE="${WINDOW#* }"
    NAMES+=(LOOKBACK_DAYS LOOKBACK_SINCE)
fi

if [ -n "${TEMPLATE_VARS:-}" ]; then
    # Captured by command substitution rather than read from a process
    # substitution, so that set -e fails the build when TEMPLATE_VARS is
    # rejected instead of rendering on without it.
    PAIRS="$(python3 -c '
import json, os, sys
# Keys the build itself relies on: PATH (every sed/grep/mktemp it runs), the
# three the workflow always supplies, the selector and the TEMPLATE_VARS name,
# the fragment default set just above, the interval and the look-back window
# derived from it, and the GITHUB_/RUNNER_ runner space. A
# caller supplying one of these as a template variable would override process
# state the build depends on rather than fill a ${NAME} in its template, so the
# builder refuses it instead of exporting it.
RESERVED = {
    "PATH", "HOME", "IFS",
    "BRANCH", "BASE_BRANCH", "REPO_URL", "LEADS",
    "PROMPT", "TEMPLATE_VARS", "TEST_RUNNER_FRAGMENT",
    "MIN_INTERVAL_DAYS", "LOOKBACK_DAYS", "LOOKBACK_SINCE",
}
raw = os.environ.get("TEMPLATE_VARS", "").strip()
if not raw:
    sys.exit(0)
try:
    data = json.loads(raw)
except ValueError as exc:
    sys.stderr.write("TEMPLATE_VARS is not valid JSON: %s\n" % exc)
    sys.exit(1)
if not isinstance(data, dict):
    sys.stderr.write("TEMPLATE_VARS must be a JSON object\n")
    sys.exit(1)
for key, value in data.items():
    if not (key.isidentifier() and key.isupper()):
        sys.stderr.write("TEMPLATE_VARS key is not an upper-case identifier: %r\n" % key)
        sys.exit(1)
    if key in RESERVED or key.startswith(("GITHUB_", "RUNNER_")):
        sys.stderr.write("TEMPLATE_VARS key is reserved and may not be overridden: %r\n" % key)
        sys.exit(1)
    if not isinstance(value, str):
        sys.stderr.write("TEMPLATE_VARS value for %s must be a string\n" % key)
        sys.exit(1)
    if "\n" in value:
        sys.stderr.write("TEMPLATE_VARS value for %s must be a single line\n" % key)
        sys.exit(1)
    print("%s=%s" % (key, value))
')"
    while IFS= read -r pair; do
        [ -z "$pair" ] && continue
        key="${pair%%=*}"
        value="${pair#*=}"
        export "${key}=${value}"
        NAMES+=("$key")
    done <<< "$PAIRS"
fi

# Render to a temporary file and move it into place only once it is whole, so a
# failed render (a bad @include, say) never leaves a partial prompt behind.
RENDERED="$(mktemp)"
if ! render_prompt "$TEMPLATE" "${NAMES[@]}" > "$RENDERED"; then
    rm -f "$RENDERED"
    exit 1
fi

if grep -q '\${' "$RENDERED"; then
    echo "ERROR: an unsubstituted \${...} placeholder survived into the rendered prompt:" >&2
    grep -n '\${' "$RENDERED" >&2
    rm -f "$RENDERED"
    exit 1
fi

mv "$RENDERED" "$OUTPUT_FILE"
echo "QA-round prompt written to ${OUTPUT_FILE} ($(wc -l < "$OUTPUT_FILE") lines)"
