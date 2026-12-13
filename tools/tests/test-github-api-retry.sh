#!/usr/bin/env bash
# ─── Standalone test for the GitHub API retry helper ─────────────────────
#
# Checks tools/ci/github-api.sh's ci_gh_api: a transient 5xx/429/connection
# failure is retried with backoff and bounded by the attempt cap, while a 4xx
# other than 429 fails immediately. `gh` is replaced on PATH by a fake that
# counts its invocations and fails a configured number of times first, so the
# retry behaviour is exercised without touching the network. The python-tests
# job runs it; run it directly too:
#
#   bash tools/tests/test-github-api-retry.sh

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HELPER="$REPO_ROOT/tools/ci/github-api.sh"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# A fake `gh` that counts its calls and fails FAKE_GH_FAIL_TIMES times before
# succeeding. It emits FAKE_GH_FAIL_STDERR on a failing call and prints
# FAKE_GH_SUCCESS_OUT on the first successful one.
cat > "$WORK/gh" <<'FAKE'
#!/usr/bin/env bash
count=$(cat "$FAKE_GH_COUNT_FILE" 2>/dev/null || echo 0)
count=$(( count + 1 ))
echo "$count" > "$FAKE_GH_COUNT_FILE"
if [ "$count" -le "${FAKE_GH_FAIL_TIMES:-0}" ]; then
    printf '%s\n' "${FAKE_GH_FAIL_STDERR:-gh: failed}" >&2
    exit 1
fi
printf '%s' "${FAKE_GH_SUCCESS_OUT:-}"
exit 0
FAKE
chmod +x "$WORK/gh"
export PATH="$WORK:$PATH"

# shellcheck source=tools/ci/github-api.sh
. "$HELPER"

export CI_GH_API_RETRY_DELAY=0
export CI_GH_API_ATTEMPTS=5

failures=0
scenario=0

# run_case <fail-times> <fail-stderr> <success-out>
# Resets the counter, then runs ci_gh_api once. Sets CASE_RC, CASE_OUT and
# CASE_CALLS (the number of times the fake gh was invoked).
run_case() {
    scenario=$(( scenario + 1 ))
    export FAKE_GH_COUNT_FILE="$WORK/count.$scenario"
    export FAKE_GH_FAIL_TIMES="$1"
    export FAKE_GH_FAIL_STDERR="$2"
    export FAKE_GH_SUCCESS_OUT="$3"
    : > "$FAKE_GH_COUNT_FILE"
    CASE_RC=0
    CASE_OUT=$(ci_gh_api "/repos/o/r/actions/runs/1/jobs" 2>/dev/null) || CASE_RC=$?
    CASE_CALLS=$(cat "$FAKE_GH_COUNT_FILE")
}

check() {
    local desc="$1" ok="$2"
    if [ "$ok" = "yes" ]; then
        echo "ok: $desc"
    else
        echo "FAIL: $desc"
        failures=$(( failures + 1 ))
    fi
}

# A transient 5xx is retried until it clears, and the body is returned intact.
run_case 2 "gh: Server Error (HTTP 502)" '{"jobs":[]}'
check "a 502 is retried then succeeds (rc 0)" \
    "$([ "$CASE_RC" = 0 ] && echo yes || echo no)"
check "a 502 retry makes exactly 3 calls" \
    "$([ "$CASE_CALLS" = 3 ] && echo yes || echo no)"
check "the successful body is returned through the retries" \
    "$([ "$CASE_OUT" = '{"jobs":[]}' ] && echo yes || echo no)"

# A 429 rate limit is transient and retried.
run_case 1 "gh: Too Many Requests (HTTP 429)" 'ok'
check "a 429 is retried then succeeds" \
    "$([ "$CASE_RC" = 0 ] && [ "$CASE_CALLS" = 2 ] && echo yes || echo no)"

# A connection error carries no HTTP status and is retried.
run_case 1 "error connecting to api.github.com: dial tcp: connection refused" 'ok'
check "a connection error is retried then succeeds" \
    "$([ "$CASE_RC" = 0 ] && [ "$CASE_CALLS" = 2 ] && echo yes || echo no)"

# A 404 is a wrong request, not transient: it fails on the first call with no
# retry.
run_case 99 "gh: Not Found (HTTP 404)" 'unreached'
check "a 404 fails immediately (non-zero rc)" \
    "$([ "$CASE_RC" != 0 ] && echo yes || echo no)"
check "a 404 is not retried (exactly 1 call)" \
    "$([ "$CASE_CALLS" = 1 ] && echo yes || echo no)"

# A 403 is likewise non-transient.
run_case 99 "gh: Forbidden (HTTP 403)" 'unreached'
check "a 403 is not retried (exactly 1 call)" \
    "$([ "$CASE_CALLS" = 1 ] && echo yes || echo no)"

# A persistent 503 is bounded by the attempt cap, not retried forever.
run_case 99 "gh: Service Unavailable (HTTP 503)" 'unreached'
check "a persistent 503 fails after the attempt cap (non-zero rc)" \
    "$([ "$CASE_RC" != 0 ] && echo yes || echo no)"
check "a persistent 503 is bounded to CI_GH_API_ATTEMPTS calls" \
    "$([ "$CASE_CALLS" = "$CI_GH_API_ATTEMPTS" ] && echo yes || echo no)"

# A call that succeeds first time is not retried and its body is returned.
run_case 0 "unreached" 'first-try'
check "a first-try success makes exactly 1 call and returns its body" \
    "$([ "$CASE_RC" = 0 ] && [ "$CASE_CALLS" = 1 ] && [ "$CASE_OUT" = 'first-try' ] && echo yes || echo no)"

if [ "$failures" -ne 0 ]; then
    echo "FAILED: $failures case(s)"
    exit 1
fi
echo "All ci_gh_api retry cases passed."
