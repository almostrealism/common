#!/bin/bash
#
# Runs, stops or checks one FlowTree job worker as the account invoking it.
#
# A host Server's account Nodes (nodes.<i>.kind=account) start every job
# as another account of the host, through sudo:
#
#   sudo -n -H -u <account> --preserve-env=<names> -- <this script> run <name>
#
# The installer copies this script to ${FLOWTREE_AGENT_HOME}/bin, beside
# the lib/ directory of the Server's JARs, and the Server finds it through
# FLOWTREE_ACCOUNT_WORKER (set by run.sh). Each configured account must be
# able to read the script and the JARs, and the Server's account needs one
# sudoers rule letting it run exactly this script, keeping the forwarded
# environment, as each of those accounts — see nodes.properties.example.
#
# Modes:
#   run <name>   Start one io.flowtree.jobs.CodingAgentJobWorker, which
#                reads the encoded job from standard input and writes its
#                framed result to standard output. Standard output is the
#                worker's only channel back to the Server, so nothing here
#                writes to it. The JVM carries -Dflowtree.launch=<name> so
#                `kill <name>` can find it.
#   kill <name>  Stop the worker started under <name> and every process it
#                started (the coding agent, its tools): TERM, then KILL
#                whatever is left after a grace period. A name with no
#                running worker is not an error — the job may have ended.
#   check [<lib>]
#                Report whether this account can run a worker: java and
#                the JARs under <lib> (default: the lib/ beside bin/)
#                readable, the workspace creatable. Exits non-zero if not.
#                The installer runs it for every account Node against the
#                staged JARs, before swapping them in.
#   mcp install-and-check | mcp check
#                Install the MCP servers' Python requirements into this
#                account's ~/.flowtree/venv (install-and-check only), then
#                start each declared MCP server with it and exit non-zero,
#                naming the host, account and server, if one does not start.
#                Reads the MCP sources the installer staged in ../mcp.
#
# Environment (kept by sudo from the Server's environment):
#   CLAUDE_CODE_OAUTH_TOKEN / ANTHROPIC_API_KEY, FLOWTREE_ROOT_HOST/PORT,
#   GIT_USER_NAME/EMAIL, OPENCODE_*, AR_CONSULTANT_LLAMACPP_URL
#   MAVEN_OPTS   JVM options for the worker (the host's AGENT_JVM_OPTS)
#
# The workspace is the account's own, ${HOME}/flowtree-agent/workspace, so
# the jobs of one account never touch another's checkouts.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
AGENT_LIB="$(cd "${SCRIPT_DIR}/.." && pwd)/lib"
KILL_GRACE_SECONDS=10

# launchd and sudo hand the worker almost no PATH; the agent shells out to
# claude, node, git, mvn and java, so the usual install locations go first.
export PATH="/opt/homebrew/bin:/opt/homebrew/opt/openjdk@17/bin:/usr/local/bin:${HOME}/.local/bin:${HOME}/.npm-global/bin:/usr/bin:/bin:/usr/sbin:/sbin"

usage() {
    echo "Usage: $0 run <name> | kill <name> | check [<lib>] | mcp <install-and-check|check>" >&2
    exit 2
}

# A worker name is what WorkerProcessNode generates: letters, digits, '.',
# '_' and '-'. Anything else is refused, since it lands in a pgrep pattern.
require_name() {
    case "${1:-}" in
        ""|*[!A-Za-z0-9._-]*)
            echo "ERROR: invalid worker name '${1:-}'" >&2
            exit 2
            ;;
    esac
}

workspace() {
    printf '%s' "${HOME}/flowtree-agent/workspace"
}

run_worker() {
    local name="$1"
    export FLOWTREE_WORKING_DIR
    FLOWTREE_WORKING_DIR="$(workspace)"
    mkdir -p "${FLOWTREE_WORKING_DIR}"
    cd "${HOME}"

    if [ -n "${GIT_USER_NAME:-}" ]; then
        git config --global user.name "${GIT_USER_NAME}" >&2
    fi
    if [ -n "${GIT_USER_EMAIL:-}" ]; then
        git config --global user.email "${GIT_USER_EMAIL}" >&2
    fi

    local java_opts="${MAVEN_OPTS:--Xmx2048m}"
    # shellcheck disable=SC2086 # java_opts is a list of JVM options
    exec java --enable-native-access=ALL-UNNAMED ${java_opts} \
        "-Dflowtree.launch=${name}" \
        -cp "${AGENT_LIB}/*" \
        io.flowtree.jobs.CodingAgentJobWorker
}

# Prints the given pids and all of their descendants, one per line.
with_descendants() {
    local pid child
    for pid in "$@"; do
        echo "${pid}"
        for child in $(pgrep -P "${pid}" 2>/dev/null || true); do
            with_descendants "${child}"
        done
    done
}

kill_worker() {
    local name="$1" pattern roots pids remaining
    # require_name admits '.', the one character in a name that a regular
    # expression reads as a metacharacter; escaped, the pattern matches only
    # this worker's own launch argument.
    pattern="${name//./\\.}"
    roots="$(pgrep -u "$(id -u)" -f -- "-Dflowtree\.launch=${pattern}( |$)" 2>/dev/null || true)"
    if [ -z "${roots}" ]; then
        return 0
    fi
    # shellcheck disable=SC2086 # roots is a list of pids
    pids="$(with_descendants ${roots} | sort -u)"
    # shellcheck disable=SC2086 # pids is a list of pids
    kill -TERM ${pids} 2>/dev/null || true
    for _ in $(seq 1 "${KILL_GRACE_SECONDS}"); do
        remaining=""
        for pid in ${pids}; do
            if kill -0 "${pid}" 2>/dev/null; then
                remaining="${remaining} ${pid}"
            fi
        done
        [ -z "${remaining}" ] && return 0
        sleep 1
    done
    # shellcheck disable=SC2086 # remaining is a list of pids
    kill -KILL ${remaining} 2>/dev/null || true
}

check_account() {
    local lib="${1:-${AGENT_LIB}}" ok=true jars
    if ! command -v java >/dev/null 2>&1; then
        echo "ERROR: java is not on PATH for $(id -un)." >&2
        ok=false
    fi
    # A missing lib/ makes find fail; under pipefail that would end the script here silently.
    jars="$(find "${lib}" -maxdepth 1 -name '*.jar' 2>/dev/null | head -n 1 || true)"
    if [ -z "${jars}" ] || [ ! -r "${jars}" ]; then
        echo "ERROR: $(id -un) cannot read the JARs under ${lib}." >&2
        ok=false
    fi
    if ! mkdir -p "$(workspace)" 2>/dev/null; then
        echo "ERROR: $(id -un) cannot create $(workspace)." >&2
        ok=false
    fi
    if ! command -v claude >/dev/null 2>&1; then
        echo "WARNING: claude is not on PATH for $(id -un); coding jobs will fail." >&2
    fi
    if [ "${ok}" != true ]; then
        exit 1
    fi
    echo "$(id -un): ready (java $(command -v java), workspace $(workspace))"
}

# Provisions (install-and-check) or only checks (check) this account's MCP
# server environment, ~/.flowtree/venv, from the MCP sources the installer
# staged beside bin/; see tools/mcp/host_environment.py. Jobs of this account
# start their MCP servers with that venv's interpreter.
mcp_environment() {
    local mode="$1" mcp_dir script
    mcp_dir="$(cd "${SCRIPT_DIR}/.." && pwd)/mcp"
    script="${mcp_dir}/tools/mcp/host_environment.py"
    if [ ! -r "${script}" ]; then
        echo "ERROR: $(id -un) cannot read ${script}; the installer stages it." >&2
        exit 1
    fi
    case "${mode}" in
        install-and-check)
            python3 "${script}" install --source "${mcp_dir}"
            python3 "${script}" check --source "${mcp_dir}"
            ;;
        check)
            python3 "${script}" check --source "${mcp_dir}"
            ;;
        *)
            usage
            ;;
    esac
}

case "${1:-}" in
    run)
        require_name "${2:-}"
        run_worker "$2"
        ;;
    kill)
        require_name "${2:-}"
        kill_worker "$2"
        ;;
    check)
        check_account "${2:-}"
        ;;
    mcp)
        mcp_environment "${2:-}"
        ;;
    *)
        usage
        ;;
esac
