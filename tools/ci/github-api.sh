#!/usr/bin/env bash
# ─── Bounded retry for GitHub API calls a pipeline step depends on ───────
#
# A GitHub API call from a CI script fails for one of two reasons: the request
# was wrong (a 4xx naming a repository, run or token that does not exist), or
# the service was briefly unavailable (a 5xx, a 429 rate limit, or a dropped
# connection). The first is the commit's or the script's fault and must fail at
# once; the second says nothing and should be retried before the step gives up.
# Without this distinction a single `gh: Server Error (HTTP 502)` from the jobs
# API failed a remediation submit step whose request was already staged, and the
# pull request sat waiting on an agent that was never sent.
#
# ci_gh_api runs `gh api` and, when it fails, retries with exponential backoff
# only when the failure is transient — a 5xx, a 429, or a connection error with
# no HTTP status at all. Any other 4xx (401/403/404 and the rest) is not
# transient and fails immediately, so a genuinely wrong request is not masked by
# a wall of retries. The same classification is used everywhere a `gh` GitHub
# API call sits on a pipeline step's critical path, so every such call retries a
# blip the same way.
#
# This is the GitHub (`gh`) counterpart of the controller-call retry the other
# CI scripts already carry; it is independent of tools/ci/infra-failure.sh,
# which classifies a *completed job's log* rather than the exit of a single API
# call made here.
#
# Usage — source it and call ci_gh_api with the arguments `gh api` takes:
#
#   SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
#   . "$SCRIPT_DIR/github-api.sh"
#   jobs=$(ci_gh_api --paginate "/repos/$REPO/actions/runs/$RUN_ID/jobs" --jq '...')
#
# ci_gh_api writes `gh`'s stdout to its own stdout, so a `--jq` filter or a raw
# body is captured exactly as `gh api` would return it; its retry/warning notices
# go to stderr so they never contaminate a captured value.
#
# Optional environment (tuned by the retry tests):
#   CI_GH_API_ATTEMPTS     - total tries, including the first (default 5).
#   CI_GH_API_RETRY_DELAY  - seconds to wait after the first failed try, doubling
#                            up to a 30s cap (default 2; tests set 0).

# Connection/transport failures `gh` (and the Go HTTP client under it) print
# when there is no HTTP response to carry a status code. Matched
# case-insensitively against the command's stderr.
CI_GH_CONN_SIGNATURES='connection reset|connection refused|connection timed out|(connect|read|i/o) timeout|timed out|temporary failure in name resolution|could not resolve host|no such host|TLS handshake|network is unreachable|server misbehaving|unexpected EOF|broken pipe|dial tcp|EOF$'

# _ci_gh_error_is_transient <stderr-text>
#   Exit 0 when the failure is worth retrying (a 5xx, a 429, or a connection
#   error with no HTTP status), 1 otherwise. A 4xx other than 429 is a wrong
#   request and is never retried. `gh` reports an HTTP error response as
#   "(HTTP NNN)" in its message; the absence of any such status, together with a
#   known connection signature, is a transport failure.
_ci_gh_error_is_transient() {
    local text="$1" status
    if [[ "$text" =~ \(HTTP\ ([0-9][0-9][0-9])\) ]]; then
        status="${BASH_REMATCH[1]}"
        [ "$status" = "429" ] && return 0
        { [ "$status" -ge 500 ] && [ "$status" -le 599 ]; } && return 0
        return 1
    fi
    local lowered
    lowered=$(printf '%s' "$text" | tr '[:upper:]' '[:lower:]')
    local sig
    sig=$(printf '%s' "$CI_GH_CONN_SIGNATURES" | tr '[:upper:]' '[:lower:]')
    [[ "$lowered" =~ $sig ]] && return 0
    return 1
}

# ci_gh_api <gh api args...>
#   Run `gh api` with the given arguments, retrying a transient failure with
#   exponential backoff. Prints `gh`'s stdout on success; returns its exit code
#   on a non-transient failure or once the attempts are spent, with the last
#   error echoed to stderr so the step log still shows what went wrong.
ci_gh_api() {
    local attempts="${CI_GH_API_ATTEMPTS:-5}"
    local delay="${CI_GH_API_RETRY_DELAY:-2}"
    local try out rc err err_file
    err_file="$(mktemp)"

    for (( try = 1; try <= attempts; try++ )); do
        rc=0
        out=$(command gh api "$@" 2>"$err_file") || rc=$?
        if [ "$rc" -eq 0 ]; then
            rm -f "$err_file"
            printf '%s' "$out"
            return 0
        fi

        err=$(cat "$err_file")
        if ! _ci_gh_error_is_transient "$err"; then
            printf '%s\n' "$err" >&2
            rm -f "$err_file"
            return "$rc"
        fi

        if [ "$try" -lt "$attempts" ]; then
            echo "::warning::GitHub API call failed transiently (try ${try}/${attempts}): $(printf '%s' "$err" | tr '\n' ' ')" >&2
            if [ "$delay" -gt 0 ] 2>/dev/null; then
                sleep "$delay"
                delay=$(( delay * 2 ))
                [ "$delay" -gt 30 ] && delay=30
            fi
        fi
    done

    echo "::warning::GitHub API call still failing after ${attempts} attempt(s): $(printf '%s' "$err" | tr '\n' ' ')" >&2
    printf '%s\n' "$err" >&2
    rm -f "$err_file"
    return "${rc:-1}"
}
