#!/usr/bin/env bash
set -euo pipefail

# ─── Self-Hosted GitHub Actions Runner (macOS and Linux hosts) ───────
#
# Single script that installs (if needed) and runs a GitHub Actions
# runner in ephemeral mode. If the runner dies or its registration is
# deleted server-side, the script removes the local config and
# re-registers automatically.
#
# Prerequisites:
#   - macOS (Intel or Apple Silicon), or Linux (x86_64 or aarch64)
#   - JDK EXPECTED_JDK_MAJOR (default 17, exact major) installed and on PATH
#   - Maven installed and on PATH
#   - curl, jq available
#
# Usage:
#   chmod +x runner.sh
#   ./runner.sh [env-file] [runner-dir]
#
# Examples:
#   ./runner.sh                          # uses tools/ci/macos/.env
#   ./runner.sh ~/.runner-2.env          # uses a custom env file
#   ./runner.sh ~/.runner-2.env ~/r2     # custom env + custom runner dir

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# ---------- Load configuration ----------

ENV_FILE="${1:-${SCRIPT_DIR}/.env}"
if [ ! -f "${ENV_FILE}" ]; then
    if [ -z "${1:-}" ] && [ -f "${SCRIPT_DIR}/.env.example" ]; then
        cp "${SCRIPT_DIR}/.env.example" "${SCRIPT_DIR}/.env"
        echo "Created .env from template. Edit it before running:"
        echo "  ${ENV_FILE}"
        exit 1
    fi
    echo "ERROR: ${ENV_FILE} not found."
    echo "  Copy .env.example to .env and fill in the values."
    exit 1
fi

# shellcheck source=/dev/null
source "${ENV_FILE}"

# The same wrapper runs the host runners of the Linux fleet (tools/ci/linux),
# which stages this file; only the runner download and the default name differ.
# Derived after the env file is sourced, so no setting there can override them.
UNAME=""
for candidate in /usr/bin/uname /bin/uname; do
    if [ -x "${candidate}" ]; then
        UNAME="${candidate}"
        break
    fi
done
# uname picks the runner build to download and run, so it is a system one, not
# whichever RUNNER_PATH holds first (the macOS fleet screens only the job tools).
HOST_OS=""
[ -z "${UNAME}" ] || HOST_OS="$("${UNAME}" -s 2>/dev/null || true)"
case "${HOST_OS}" in
    Darwin) RUNNER_OS="osx";   HOST_LABEL="macos" ;;
    Linux)  RUNNER_OS="linux"; HOST_LABEL="linux" ;;
    *)
        echo "ERROR: unsupported operating system: ${HOST_OS:-no uname in /usr/bin or /bin}"
        exit 1
        ;;
esac

# Track the origin of each setting. A value that silently falls back to a
# default is indistinguishable from one that was set — and because the shipped
# example used `~`, a RUNNER_DIR "set" in .env expanded to the *invoking user's*
# home, landing somewhere the operator never named. The summary below reports
# the origin so that is visible instead of inferred.
if [ -n "${2:-}" ]; then
    RUNNER_DIR_SOURCE="command line"
elif [ -n "${RUNNER_DIR:-}" ]; then
    RUNNER_DIR_SOURCE="${ENV_FILE}"
else
    RUNNER_DIR_SOURCE="built-in default"
fi
RUNNER_DIR="${2:-${RUNNER_DIR:-${HOME}/actions-runner}}"

for var in GITHUB_PAT GITHUB_OWNER; do
    if [ -z "${!var:-}" ]; then
        echo "ERROR: ${var} is not set in ${ENV_FILE}."
        exit 1
    fi
done

# Registration scope: "repo" (default) registers the runner against a single
# repository; "org" registers it at the organization level so every repository
# in the org (subject to the runner group's access policy) can share it.
RUNNER_SCOPE="${RUNNER_SCOPE:-repo}"

case "${RUNNER_SCOPE}" in
    repo)
        if [ -z "${GITHUB_REPO:-}" ]; then
            echo "ERROR: GITHUB_REPO is required when RUNNER_SCOPE=repo."
            exit 1
        fi
        API_BASE="https://api.github.com/repos/${GITHUB_OWNER}/${GITHUB_REPO}"
        CONFIG_URL="https://github.com/${GITHUB_OWNER}/${GITHUB_REPO}"
        SCOPE_LABEL="${GITHUB_OWNER}/${GITHUB_REPO}"
        ;;
    org)
        # Org-level registration needs a PAT with the admin:org scope (classic)
        # or the organization "Self-hosted runners" administration permission
        # (fine-grained). The runner group's repository-access policy (Org
        # Settings -> Actions -> Runner groups) decides which repos may use it.
        API_BASE="https://api.github.com/orgs/${GITHUB_OWNER}"
        CONFIG_URL="https://github.com/${GITHUB_OWNER}"
        SCOPE_LABEL="${GITHUB_OWNER} (org)"
        ;;
    *)
        echo "ERROR: RUNNER_SCOPE must be 'repo' or 'org' (got '${RUNNER_SCOPE}')."
        exit 1
        ;;
esac

# ---------- Verify prerequisites ----------

MISSING=""
for cmd in java mvn curl jq; do
    if ! command -v "$cmd" > /dev/null 2>&1; then
        MISSING="${MISSING} ${cmd}"
    fi
done

if [ -n "${MISSING}" ]; then
    echo "ERROR: Missing required commands:${MISSING}"
    echo "  Install with Homebrew:"
    echo "    brew install jq maven"
    echo "    brew install --cask temurin@17"
    exit 1
fi

# The macOS fleet runs the JDK already on the host (the CI jobs no longer install
# one with actions/setup-java), so this runner must carry the exact major version
# the pipeline expects. Keep EXPECTED_JDK_MAJOR in sync with the workflow-level
# EXPECTED_JDK_MAJOR in .github/workflows/analysis.yaml and the JDK_MAJOR build arg
# in the Linux runner images; override it in the env file only to run a fleet on a
# different major on purpose.
EXPECTED_JDK_MAJOR="${EXPECTED_JDK_MAJOR:-17}"

# Reads the major from the ` version "..."` line, not the first line, which is the
# `Picked up _JAVA_OPTIONS:` notice on runners that set that variable.
java_version_line() {
    { "$1" -version 2>&1 || true; } | awk '/ version "/ && !found { print; found = 1 }'
}
java_major() {
    java_version_line "$1" | sed -n 's/.* version "\([0-9][0-9]*\).*/\1/p'
}

JAVA_VERSION_RAW="$(java_version_line java)"
JAVA_MAJOR="$(java_major java)"

if [ -z "${JAVA_MAJOR}" ] || [ "${JAVA_MAJOR}" != "${EXPECTED_JDK_MAJOR}" ]; then
    echo "ERROR: JDK ${EXPECTED_JDK_MAJOR} required (exact major version). Found: ${JAVA_VERSION_RAW}"
    echo "  Install it and put it on PATH, e.g.:"
    echo "    brew install --cask temurin@${EXPECTED_JDK_MAJOR}"
    exit 1
fi

# Maven runs on the JDK JAVA_HOME names, and Homebrew's mvn falls back to the
# newest Homebrew openjdk when it is unset, so pin it to the JDK checked above.
JAVA_HOME="${JAVA_HOME:-$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p')}"
JAVA_HOME_MAJOR="$(java_major "${JAVA_HOME}/bin/java")"
if [ -z "${JAVA_HOME}" ] || [ "${JAVA_HOME_MAJOR}" != "${EXPECTED_JDK_MAJOR}" ]; then
    echo "ERROR: JAVA_HOME (${JAVA_HOME:-unset}) is not a JDK ${EXPECTED_JDK_MAJOR}; Maven would build with it."
    echo "  Remove JAVA_HOME from the env file, or point it at a JDK ${EXPECTED_JDK_MAJOR}."
    exit 1
fi
export JAVA_HOME

# ---------- Runner configuration ----------

RUNNER_LABELS_SOURCE="${RUNNER_LABELS:+${ENV_FILE}}"
RUNNER_NAME="${RUNNER_NAME:-$(hostname)-${HOST_LABEL}}"
RUNNER_GROUP="${RUNNER_GROUP:-Default}"

# Labels decide which jobs this runner may pick up. GitHub schedules a job on a
# runner whose label set is a SUPERSET of the job's `runs-on` list, so a runner
# picks up every job whose labels it fully covers — including ones it was never
# meant for. A single-purpose runner must therefore OMIT the labels of the jobs
# it should ignore, not merely add its own. See "Dedicating a Runner to One Job"
# in the README.
#
# The OS label follows the host (macos or linux), so a Linux host runner never
# advertises macos and picks up a job meant for the Mac fleet.
#
# ar-build lets the controller send the bounded `build` job to this CI
# runner when it is idle, so it stays busy between Metal test jobs. (A deploy
# runner overrides RUNNER_LABELS to self-hosted,macos,ar-deploy and so carries
# neither ar-ci nor ar-build — builds never land on it.) Runners are ephemeral
# and re-register on every job, so this committed default is the only durable
# place for the labels.
RUNNER_LABELS="${RUNNER_LABELS:-self-hosted,${HOST_LABEL},ar-ci,ar-build}"
RUNNER_WORKDIR="${RUNNER_WORKDIR:-${RUNNER_DIR}/_work}"

# ---------- Resolved configuration ----------
#
# Printed before anything acts on it. This used to appear only once the runner
# loop started — after the installer had already reported a directory nobody
# had asked for.

echo "Configuration"
echo "  Config file:  ${ENV_FILE}"
echo "  Scope:        ${RUNNER_SCOPE} (${SCOPE_LABEL})"
echo "  Runner name:  ${RUNNER_NAME}"
echo "  Runner dir:   ${RUNNER_DIR}   [from ${RUNNER_DIR_SOURCE}]"
echo "  Work dir:     ${RUNNER_WORKDIR}"
echo "  Labels:       ${RUNNER_LABELS}   [from ${RUNNER_LABELS_SOURCE:-built-in default}]"
if [ -n "${RUNNER_CPU_LIMIT:-}" ]; then
    echo "  CPU limit:    ${RUNNER_CPU_LIMIT} CPUs"
fi
echo ""

# Created only after the summary, so a path the operator cannot write to is
# reported against a directory they can see rather than failing blind.
mkdir -p "${RUNNER_WORKDIR}"

# ---------- Ownership preflight ----------
#
# The runner's own config.sh chmods files inside RUNNER_DIR (svc.sh among
# them). chmod fails with EPERM — "Operation not permitted" — for any file the
# caller does not OWN, whatever its mode bits are: only the owner or root may
# change a file's mode. So a runner directory populated by a different account
# breaks registration in a way no amount of chmod can repair, and the failure
# arrives late, after "Settings Saved", where it reads as a registration
# problem rather than an ownership one.
#
# Worse, it is unrecoverable by retrying: config.sh has already written
# .runner by then, so the next attempt clears that, re-registers, and fails at
# the same chmod, forever. Check up front instead.

if [ -d "${RUNNER_DIR}" ]; then
    CURRENT_USER="$(id -un)"
    # No pipe to `head`: closing it early sends SIGPIPE to find, and under
    # `set -o pipefail` that aborts this script with status 141 before it can
    # report anything — which is guaranteed on a real runner directory, since
    # it holds thousands of files. Collect, then take the first line in shell.
    FOREIGN_FILES="$(find "${RUNNER_DIR}" ! -user "${CURRENT_USER}" -print 2>/dev/null || true)"
    FOREIGN_FILE="${FOREIGN_FILES%%$'\n'*}"
    if [ -n "${FOREIGN_FILE}" ]; then
        # ls is used rather than stat because `stat -f` means "owner" on BSD
        # and "filesystem status" on GNU, so the usual try-one-then-the-other
        # fallback silently yields a filesystem dump on the wrong platform.
        FOREIGN_OWNER="$(ls -ld "${FOREIGN_FILE}" 2>/dev/null | awk '{print $3}')"
        echo "ERROR: ${RUNNER_DIR} contains files owned by '${FOREIGN_OWNER:-another user}', not '${CURRENT_USER}'."
        echo "  First offender: ${FOREIGN_FILE}"
        echo ""
        echo "  Registration will fail partway through with"
        echo "    chmod: Unable to change file mode on .../svc.sh: Operation not permitted"
        echo "  because only a file's owner may change its mode. Permissions (the"
        echo "  mode bits) are not the issue here — ownership is — so chmod cannot"
        echo "  fix it and the runner would retry the same failure indefinitely."
        echo ""
        echo "  The runner directory must be owned by whoever runs this script."
        echo "  Pick whichever matches the account the jobs should run as:"
        echo ""
        echo "    # run the runner as '${FOREIGN_OWNER:-the owning user}' (keeps the directory as-is)"
        echo "    sudo -iu ${FOREIGN_OWNER:-<owner>} $(cd "$(dirname "$0")" && pwd)/runner.sh"
        echo ""
        echo "    # or take the directory over for '${CURRENT_USER}'"
        echo "    sudo chown -R ${CURRENT_USER} ${RUNNER_DIR}"
        echo ""
        echo "  Prefer the first if this runner is meant to execute jobs as"
        echo "  '${FOREIGN_OWNER:-that account}' — chowning to '${CURRENT_USER}' would make jobs run"
        echo "  as '${CURRENT_USER}' instead, which is usually the opposite of the intent."
        echo ""
        echo "  Note the runner directory owner also determines which account"
        echo "  executes job steps; it is not merely a file-permission detail."
        exit 1
    fi
fi

# ---------- Install runner if missing ----------

if [ ! -f "${RUNNER_DIR}/config.sh" ]; then
    echo "Runner not found at ${RUNNER_DIR}. Installing..."

    ARCH="$("${UNAME}" -m)"
    if [ "${RUNNER_OS}" = "osx" ] && [ "${ARCH}" = "arm64" ] && ! /usr/bin/pgrep -q oahd; then
        echo "Installing Rosetta 2..."
        softwareupdate --install-rosetta --agree-to-license
    fi

    case "${ARCH}" in
        x86_64)        RUNNER_ARCH="x64" ;;
        arm64|aarch64) RUNNER_ARCH="arm64" ;;
        *)
            echo "ERROR: Unsupported architecture: ${ARCH}"
            exit 1
            ;;
    esac

    RUNNER_VERSION="$(curl -sS https://api.github.com/repos/actions/runner/releases/latest \
        | jq -r '.tag_name // empty' | sed 's/^v//')"

    if [ -z "${RUNNER_VERSION}" ]; then
        echo "ERROR: Could not determine latest runner version."
        exit 1
    fi

    mkdir -p "${RUNNER_DIR}"
    RUNNER_TAR="actions-runner-${RUNNER_OS}-${RUNNER_ARCH}-${RUNNER_VERSION}.tar.gz"
    RUNNER_URL="https://github.com/actions/runner/releases/download/v${RUNNER_VERSION}/${RUNNER_TAR}"

    echo "Downloading runner ${RUNNER_VERSION} (${RUNNER_ARCH})..."
    curl -fSL -o "${RUNNER_DIR}/${RUNNER_TAR}" "${RUNNER_URL}"
    tar xzf "${RUNNER_DIR}/${RUNNER_TAR}" -C "${RUNNER_DIR}"
    rm "${RUNNER_DIR}/${RUNNER_TAR}"

    echo "Runner installed at ${RUNNER_DIR}"
fi

# ---------- Set AR environment variables ----------

# AR_HARDWARE_LIBS is intentionally NOT set — the system auto-detects a suitable directory.
# Setting it to /tmp/ar_libs/ causes permission errors on shared or sandboxed systems.
# AR_HARDWARE_DRIVER is intentionally left unset to auto-detect the best available backend.

# Retry a Maven Central download that fails transiently (HTTP 429 rate-limit, a
# dropped connection, a 5xx) with backoff instead of failing the job. MAVEN_ARGS
# is read by the Maven 3.9+ launcher and prepended to every `mvn` invocation, so
# every CI step inherits it. The macOS fleet keeps a persistent $HOME/.m2-ci/<runner>
# repository and so already makes few Central requests; this matches the Linux
# runner images (tools/ci/docker/Dockerfile) so the backstop is the same fleet-wide.
# Set it only if a fleet has not pinned its own.
export MAVEN_ARGS="${MAVEN_ARGS:--Daether.connector.http.retryHandler.count=10 -Daether.connector.http.retryHandler.interval=5000 -Daether.connector.http.retryHandler.intervalMax=60000}"

# ---------- Helper: request a runner token from the GitHub API ----------

# Requests a runner token (e.g. runners/registration-token or
# runners/remove-token) for the configured scope. Echoes the token on stdout on
# success; on failure logs the HTTP status and the API error message to stderr
# and returns non-zero. This surfaces permission/scope problems instead of
# failing silently with an empty token. GITHUB_PAT reaches curl through a
# config file on stdin, never its arguments, which `ps` shows to every process
# on the host, the jobs this runner executes included.
request_runner_token() {
    local endpoint="$1"
    local response http_status body token message

    response=$(printf 'header = "Authorization: token %s"\n' "${GITHUB_PAT}" \
        | curl -sS -w $'\n%{http_code}' --config - -X POST \
        -H "Accept: application/vnd.github+json" \
        "${API_BASE}/actions/${endpoint}" || true)

    http_status=$(printf '%s\n' "${response}" | tail -n1)
    body=$(printf '%s\n' "${response}" | sed '$d')
    token=$(printf '%s' "${body}" | jq -r '.token // empty')

    if [ -n "${token}" ]; then
        printf '%s' "${token}"
        return 0
    fi

    message=$(printf '%s' "${body}" | jq -r '.message // empty')
    echo "  GitHub API request to ${endpoint} failed (HTTP ${http_status:-no response})." >&2
    if [ -n "${message}" ]; then
        echo "  GitHub says: ${message}" >&2
    elif [ -n "${body}" ]; then
        echo "  Response body: ${body}" >&2
    fi
    if [ "${RUNNER_SCOPE}" = "org" ]; then
        echo "  Org scope needs a PAT with admin:org (classic) or the organization" >&2
        echo "  'Self-hosted runners' read/write permission (fine-grained), with" >&2
        echo "  ${GITHUB_OWNER} as the token's resource owner." >&2
    else
        echo "  Repo scope needs a PAT with the repo scope (classic) or the" >&2
        echo "  repository 'Administration' read/write permission (fine-grained)." >&2
    fi
    return 1
}

# ---------- Helper: remove runner config ----------

remove_runner() {
    if [ ! -f "${RUNNER_DIR}/.runner" ]; then
        return 0
    fi

    echo "Removing existing runner configuration..."

    REMOVE_TOKEN=$(request_runner_token "runners/remove-token") || REMOVE_TOKEN=""

    if [ -n "${REMOVE_TOKEN}" ]; then
        # Do not silence this. Hiding the reason turned a recoverable state
        # into an unexplained "Cannot configure the runner because it is
        # already configured" loop on the next line.
        ( cd "${RUNNER_DIR}" && ./config.sh remove --token "${REMOVE_TOKEN}" ) \
            || echo "  Graceful deregistration failed (reason above)."
    else
        echo "  No remove token, so deregistering with GitHub is not possible."
    fi

    # Whatever happened above, the local files must be gone before the next
    # config.sh, which refuses outright if .runner is present. The graceful
    # path deletes them itself, but it fails whenever the local config outlives
    # the registration it names — and that is the normal end state here, since
    # an ephemeral runner deregisters itself after every job, so a wrapper
    # killed mid-cycle leaves a .runner naming a runner GitHub no longer has.
    #
    # Deleting them is safe: they are local state only, and configure_runner
    # passes --replace, so a registration that genuinely still exists is taken
    # over rather than duplicated.
    if [ -f "${RUNNER_DIR}/.runner" ]; then
        echo "  Clearing stale local runner state in ${RUNNER_DIR}."
        rm -f "${RUNNER_DIR}/.runner" \
              "${RUNNER_DIR}/.credentials" \
              "${RUNNER_DIR}/.credentials_rsaparams"
    fi
}

# ---------- Helper: configure runner ----------

configure_runner() {
    echo "Requesting registration token..."
    if ! REG_TOKEN=$(request_runner_token "runners/registration-token"); then
        echo "ERROR: Failed to obtain registration token."
        return 1
    fi

    echo "Configuring runner (ephemeral)..."
    cd "${RUNNER_DIR}"
    ./config.sh \
        --url "${CONFIG_URL}" \
        --token "${REG_TOKEN}" \
        --name "${RUNNER_NAME}" \
        --labels "${RUNNER_LABELS}" \
        --runnergroup "${RUNNER_GROUP}" \
        --work "${RUNNER_WORKDIR}" \
        --replace \
        --unattended \
        --ephemeral
}

# ---------- Graceful shutdown ----------
#
# The agent runs in the background and the loop waits for it, because bash
# defers a trap until the foreground command returns: with the agent in the
# foreground, a SIGTERM from `launchctl bootout` would sit pending until the
# job finished (or launchd gave up and killed everything), and the runner
# would never deregister. `wait` returns as soon as a trapped signal arrives.
#
# RUNNER_MANUALLY_TRAP_SIG makes the agent's run.sh trap SIGTERM and forward
# it to the listener as the SIGINT it shuts down on. start_agent turns job
# control on just for the launch: without it, a non-interactive shell starts
# background commands with SIGINT ignored, the listener inherits that, and
# the forwarded SIGINT does nothing.

export RUNNER_MANUALLY_TRAP_SIG=1
RUNNING=true
RUN_PID=""
WATCHER_PID=""

start_agent() {
    set -m
    ./run.sh &
    RUN_PID=$!
    set +m
}

cleanup() {
    echo ""
    echo "Caught signal, stopping runner..."
    RUNNING=false
    if [ -n "${RUN_PID}" ] && kill -0 "${RUN_PID}" 2>/dev/null; then
        kill -TERM "${RUN_PID}" 2>/dev/null || true
        wait "${RUN_PID}" 2>/dev/null || true
    fi
    # The loop stops the CPU watcher after the agent returns, but this trap
    # exits before the loop gets there; left running, the watcher would go on
    # throttling, and could act on an unrelated process once this PID is reused.
    if [ -n "${WATCHER_PID}" ]; then
        kill "${WATCHER_PID}" 2>/dev/null || true
        wait "${WATCHER_PID}" 2>/dev/null || true
    fi
    remove_runner
    echo "Runner removed. Exiting."
    exit 0
}
trap cleanup SIGTERM SIGINT

# ---------- Runner loop ----------

echo "Starting ${HOST_LABEL} runner loop for ${SCOPE_LABEL}"
echo ""

while ${RUNNING}; do
    # Always remove old config before registering to avoid
    # "Cannot configure the runner because it is already configured"
    remove_runner

    if ! configure_runner; then
        echo "Registration failed. Retrying in 30s..."
        echo "  If this repeats with \"already configured\", clear the local"
        echo "  state by hand:  rm -f ${RUNNER_DIR}/.runner ${RUNNER_DIR}/.credentials*"
        echo "  (config.sh lives in ${RUNNER_DIR}, not in this script's directory.)"
        sleep 30
        continue
    fi

    # Run one job
    echo "Waiting for job..."
    cd "${RUNNER_DIR}"
    if [ -n "${RUNNER_CPU_LIMIT:-}" ]; then
        LIMIT_PCT=$(( RUNNER_CPU_LIMIT * 100 ))
        echo "Throttling job to ${RUNNER_CPU_LIMIT} CPUs (${LIMIT_PCT}%)"
        # /bin/bash by absolute path, not through cpu-watcher.sh's own
        # `/usr/bin/env bash` shebang: the daemon runs this under RUNNER_PATH,
        # which install screens for the job's tools but need not contain the
        # directory bash lives in, so resolving the interpreter through it could
        # leave the watcher unstarted and the CPU limit silently unenforced. The
        # LaunchDaemon plist launches runner.sh the same way, by absolute path.
        /bin/bash "${SCRIPT_DIR}/cpu-watcher.sh" $$ "${LIMIT_PCT}" &
        WATCHER_PID=$!
        start_agent
        wait "${RUN_PID}" || true
        kill "${WATCHER_PID}" 2>/dev/null || true
        wait "${WATCHER_PID}" 2>/dev/null || true
        WATCHER_PID=""
    else
        start_agent
        wait "${RUN_PID}" || true
    fi
    RUN_PID=""

    echo ""
    echo "Job completed. Re-registering for next job..."
    echo ""

    sleep 2
done
