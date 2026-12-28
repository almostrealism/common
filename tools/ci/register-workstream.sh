#!/usr/bin/env bash
# ─── Register a workstream with the FlowTree controller ─────────────
#
# Creates a new workstream for a branch, optionally with a planning
# document and auto-created Slack channel.  The controller derives the
# channel name automatically from the branch name (last path component,
# prepended with "w-", sanitized for Slack).  Pass CHANNEL_NAME to
# override the auto-generated name.
#
# Idempotent: if a workstream already exists for the branch, and
# PLAN_FILE is set, the existing workstream is updated with the
# planning document via the /api/workstreams/{id}/update endpoint.
#
# Usage:
#   register-workstream.sh
#
# Required environment variables:
#   BRANCH           - target branch for the workstream
#   BASE_BRANCH      - base branch (e.g., master)
#
# Optional environment variables:
#   CHANNEL_NAME      - explicit Slack channel name (controller auto-generates when absent)
#   PLAN_FILE         - path to the planning document (relative to repo root)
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
#   TRACKER_CAPABILITIES - comma-separated tracker roles granted to agents
#                       on the workstream (e.g. "planner"). Applied on
#                       registration, and to an existing workstream too.
#   REQUIRED_LABELS_JSON - JSON object of node labels every job on the
#                       workstream must match by default, e.g.
#                       {"platform":"macos"}. Applied on registration, and to
#                       an existing workstream too.
#   DEPENDENT_REPOS   - comma-separated clone URLs of repositories every job
#                       on the workstream checks out beside this one, e.g. the
#                       framework an application builds on. Applied on
#                       registration, and to an existing workstream too.
#   SETTLED_CI_TRIGGER - the CI action the controller starts when one of the
#                       workstream's jobs finishes with nothing to commit, i.e.
#                       when the review loop has settled: "deployment:<env>" or
#                       "workflow:<file>" (see flowtree/runtime/docs/
#                       ci-integration.md). Applied on registration, and to an
#                       existing workstream too, so a workstream created some
#                       other way picks it up on its branch's next run.
#   REPO_URL          - repository clone URL. Sent as repoUrl: it identifies
#                       the workstream alongside the branch, and a workstream
#                       is cloned from it — hence the SSH form, matching
#                       submit-agent-job.sh.
#
# A branch that a workstream of another repository carries as a dependent
# repository (a companion branch) is that workstream's: the controller answers
# with it (`matchedAsDependentRepo`) and registers nothing, and this script then
# applies none of the settings above to it — they describe this repository's
# work, not the owner's. When the owner cannot be determined (several live
# owners, or only archived ones) the controller refuses with a 400 naming them,
# and this script fails: nothing is registered beside an owner.
#
# Exit codes:
#   0 - registration succeeded
#   1 - registration failed
#
# Outputs (to stdout, and to $GITHUB_OUTPUT when set):
#   workstream_id=<id>   (on success; the owning workstream for a companion branch)
#   companion=true       (only for a companion branch)

set -euo pipefail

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

ENDPOINT="${CONTROLLER_BASE}/api/workstreams"

# Common curl arguments for every controller request. Seeded with the
# content type rather than declared empty: under `set -u`, bash 3.2 (the
# system bash on the macOS runners) treats the expansion of an empty array
# as an unbound variable and aborts.
#
# Cloudflare Access service-token headers are appended when provided, so the
# request is authorized through the tunnel in front of the controller.
CURL_ARGS=(-s -w "\n%{http_code}" -X POST -H "Content-Type: application/json")

if [ -n "${CF_ACCESS_CLIENT_ID:-}" ] && [ -n "${CF_ACCESS_CLIENT_SECRET:-}" ]; then
    CURL_ARGS+=(-H "CF-Access-Client-Id: ${CF_ACCESS_CLIENT_ID}")
    CURL_ARGS+=(-H "CF-Access-Client-Secret: ${CF_ACCESS_CLIENT_SECRET}")
fi

PAYLOAD=$(jq -n \
    --arg branch "$BRANCH" \
    --arg base "$BASE_BRANCH" \
    '{
        defaultBranch: $branch,
        baseBranch: $base
    }')

# Use an explicit channel name when provided; otherwise the controller
# auto-generates one from the branch name.
if [ -n "${CHANNEL_NAME:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg channel "$CHANNEL_NAME" '. + {channelName: $channel}')
fi

if [ -n "${PLAN_FILE:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg plan "$PLAN_FILE" '. + {planningDocument: $plan}')
fi

if [ -n "${REPO_URL:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg url "$REPO_URL" '. + {repoUrl: $url}')
fi

# Prints a comma-separated list as a compact JSON array of its trimmed,
# non-empty entries, e.g. "a, b," -> ["a","b"].
csv_to_json_array() {
    jq -cn --arg csv "$1" \
        '$csv | split(",") | map(gsub("^\\s+|\\s+$"; "")) | map(select(length > 0))'
}

# Tracker roles granted to the workstream's agents.
TRACKER_CAPABILITIES_JSON=""
if [ -n "${TRACKER_CAPABILITIES:-}" ]; then
    TRACKER_CAPABILITIES_JSON=$(csv_to_json_array "$TRACKER_CAPABILITIES")
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson caps "$TRACKER_CAPABILITIES_JSON" '. + {trackerCapabilities: $caps}')
fi

if [ -n "${REQUIRED_LABELS_JSON:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson labels "$REQUIRED_LABELS_JSON" '. + {requiredLabels: $labels}')
fi

# Repositories every job on the workstream checks out beside this one.
DEPENDENT_REPOS_JSON=""
if [ -n "${DEPENDENT_REPOS:-}" ]; then
    DEPENDENT_REPOS_JSON=$(csv_to_json_array "$DEPENDENT_REPOS")
    PAYLOAD=$(echo "$PAYLOAD" | jq --argjson repos "$DEPENDENT_REPOS_JSON" '. + {dependentRepos: $repos}')
fi

if [ -n "${SETTLED_CI_TRIGGER:-}" ]; then
    PAYLOAD=$(echo "$PAYLOAD" | jq --arg trigger "$SETTLED_CI_TRIGGER" '. + {settledCiTrigger: $trigger}')
fi

RESPONSE=$(curl "${CURL_ARGS[@]}" -d "$PAYLOAD" "$ENDPOINT") || CURL_EXIT=$?

if [ "${CURL_EXIT:-0}" -ne 0 ]; then
    echo "::error::curl failed (exit code $CURL_EXIT) — controller may be unreachable at ${CONTROLLER_BASE}"
    exit 1
fi

HTTP_CODE=$(echo "$RESPONSE" | tail -1)
BODY=$(echo "$RESPONSE" | sed '$d')

echo "Response ($HTTP_CODE): $BODY"

if [ "$HTTP_CODE" != "200" ]; then
    echo "::error::Workstream registration failed (HTTP $HTTP_CODE): $BODY"
    exit 1
fi

WORKSTREAM_ID=$(echo "$BODY" | jq -r '.workstreamId // empty')
EXISTING=$(echo "$BODY" | jq -r '.existing // false')

if [ "$(echo "$BODY" | jq -r '.matchedAsDependentRepo // false')" = "true" ]; then
    echo "::notice::Branch ${BRANCH} belongs to workstream ${WORKSTREAM_ID} of another repository, which carries this repository as a dependent; nothing was registered and its settings were left unchanged"
    echo "workstream_id=$WORKSTREAM_ID"
    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "workstream_id=$WORKSTREAM_ID" >> "$GITHUB_OUTPUT"
        echo "companion=true" >> "$GITHUB_OUTPUT"
    fi
    exit 0
fi

# If the workstream already existed, registration returned it unchanged, so
# the planning document and tracker roles are applied with an update.
UPDATE_PAYLOAD='{}'
if [ -n "${PLAN_FILE:-}" ]; then
    UPDATE_PAYLOAD=$(echo "$UPDATE_PAYLOAD" | jq --arg plan "$PLAN_FILE" '. + {planningDocument: $plan}')
fi
if [ -n "$TRACKER_CAPABILITIES_JSON" ]; then
    UPDATE_PAYLOAD=$(echo "$UPDATE_PAYLOAD" | jq --argjson caps "$TRACKER_CAPABILITIES_JSON" '. + {trackerCapabilities: $caps}')
fi
if [ -n "${REQUIRED_LABELS_JSON:-}" ]; then
    UPDATE_PAYLOAD=$(echo "$UPDATE_PAYLOAD" | jq --argjson labels "$REQUIRED_LABELS_JSON" '. + {requiredLabels: $labels}')
fi
if [ -n "$DEPENDENT_REPOS_JSON" ]; then
    UPDATE_PAYLOAD=$(echo "$UPDATE_PAYLOAD" | jq --argjson repos "$DEPENDENT_REPOS_JSON" '. + {dependentRepos: $repos}')
fi
if [ -n "${SETTLED_CI_TRIGGER:-}" ]; then
    UPDATE_PAYLOAD=$(echo "$UPDATE_PAYLOAD" | jq --arg trigger "$SETTLED_CI_TRIGGER" '. + {settledCiTrigger: $trigger}')
fi
if [ "$EXISTING" = "true" ] && [ "$UPDATE_PAYLOAD" != '{}' ] && [ -n "$WORKSTREAM_ID" ]; then
    echo "Workstream already exists ($WORKSTREAM_ID) — updating it"
    UPDATE_ENDPOINT="${ENDPOINT}/${WORKSTREAM_ID}/update"

    # An update that carries tracker capabilities, required labels or
    # dependent repositories must succeed. A goal-decomposition agent
    # submitted without its "planner" role cannot create ready tasks or
    # releases, an implementation submitted without the labels the plan
    # declared runs on the wrong machine — one without the Metal the plan
    # needs, for instance — and a goal-decomposition agent without the
    # framework checked out beside it cannot tell where a task belongs. Either way a
    # silently-dropped update would produce a round that cannot do its job,
    # so it fails the step rather than warning. The settled-CI trigger is
    # required for the same reason: without it the branch's test run, which
    # gates the merge, never starts when the review loop ends. A plan-only update stays
    # best-effort — the planning document is not load-bearing for the
    # agent's ability to work.
    REQUIRE_UPDATE=false
    if [ -n "$TRACKER_CAPABILITIES_JSON" ] || [ -n "${REQUIRED_LABELS_JSON:-}" ] \
        || [ -n "$DEPENDENT_REPOS_JSON" ] || [ -n "${SETTLED_CI_TRIGGER:-}" ]; then
        REQUIRE_UPDATE=true
    fi

    UPDATE_RESPONSE=$(curl "${CURL_ARGS[@]}" \
        -d "$UPDATE_PAYLOAD" "$UPDATE_ENDPOINT") || UPDATE_EXIT=$?

    UPDATE_OK=false
    if [ "${UPDATE_EXIT:-0}" -ne 0 ]; then
        UPDATE_MESSAGE="Failed to update workstream (curl exit $UPDATE_EXIT)"
    else
        UPDATE_CODE=$(echo "$UPDATE_RESPONSE" | tail -1)
        UPDATE_BODY=$(echo "$UPDATE_RESPONSE" | sed '$d')
        if [ "$UPDATE_CODE" != "200" ]; then
            UPDATE_MESSAGE="Failed to update workstream (HTTP $UPDATE_CODE): $UPDATE_BODY"
        else
            UPDATE_OK=true
        fi
    fi

    if [ "$UPDATE_OK" = "true" ]; then
        echo "Updated workstream $WORKSTREAM_ID: $UPDATE_PAYLOAD"
    elif [ "$REQUIRE_UPDATE" = "true" ]; then
        echo "::error::${UPDATE_MESSAGE} — required workstream settings could not be applied"
        exit 1
    else
        echo "::warning::${UPDATE_MESSAGE}"
    fi
fi

echo "workstream_id=$WORKSTREAM_ID"
if [ -n "${GITHUB_OUTPUT:-}" ]; then
    echo "workstream_id=$WORKSTREAM_ID" >> "$GITHUB_OUTPUT"
fi
echo "Workstream registered: $WORKSTREAM_ID"
