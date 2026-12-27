#!/usr/bin/env bash
#
# Launcher for a native (non-Docker) FlowTree host Server on Linux.
#
# systemd executes this script from the agent's install directory
# (install.sh copies it to ${FLOWTREE_AGENT_HOME}/bin/run.sh), as the
# service account named in the unit. It opens the agent log, loads the
# operator's env file, applies the same defaults the container entrypoint
# applies, and execs the Server. It does what the unit deliberately does
# not: systemd would read an EnvironmentFile and open a StandardOutput file
# as root, so both are done here, as the account the files belong to.
#
# Required (from the env file):
#   FLOWTREE_ROOT_HOST       - Controller hostname
#   CLAUDE_CODE_OAUTH_TOKEN  - OAuth token from `claude setup-token`
#                              (or ANTHROPIC_API_KEY)
#
# Optional (from the env file):
#   FLOWTREE_ROOT_PORT       - Controller port (default: 7766)
#   FLOWTREE_NODE_ID         - Human-readable node identifier
#   FLOWTREE_NODE_LABELS     - Extra key:value labels, comma-separated
#   FLOWTREE_WORKING_DIR     - Workspace parent for repo checkouts
#                              (default: ${FLOWTREE_AGENT_HOME}/workspace)
#   AGENT_JVM_OPTS           - JVM options (default: -Xmx2048m)
#   GIT_USER_NAME            - Git author name for commits
#   GIT_USER_EMAIL           - Git author email for commits
#   FLOWTREE_AGENT_PATH      - Directories to put ahead of PATH; replaces the
#                              built-in per-user tool list

set -euo pipefail

AGENT_HOME="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="${FLOWTREE_AGENT_ENV:-${AGENT_HOME}/agent.env}"

mkdir -p "${AGENT_HOME}/logs"
exec >> "${AGENT_HOME}/logs/agent.log" 2>&1

if [ ! -f "${ENV_FILE}" ]; then
    echo "ERROR: agent env file not found at ${ENV_FILE}" >&2
    echo "  Copy agent.env.example there and fill in the values." >&2
    exit 1
fi

set -a
# shellcheck source=/dev/null
. "${ENV_FILE}"
set +a

# ── PATH ────────────────────────────────────────────────────────────
#
# systemd starts a system service with a fixed PATH of the standard system
# directories, which covers distribution packages (git, java, docker) but
# not tools installed for the account itself. The default adds the usual
# per-user locations; an operator whose tools live elsewhere sets
# FLOWTREE_AGENT_PATH in the env file.
DEFAULT_TOOL_PATH="/usr/local/bin:${HOME}/.local/bin:${HOME}/.npm-global/bin"
export PATH="${FLOWTREE_AGENT_PATH:-${DEFAULT_TOOL_PATH}}:${PATH}"

# ── Defaults ────────────────────────────────────────────────────────

export FLOWTREE_ROOT_HOST="${FLOWTREE_ROOT_HOST:?FLOWTREE_ROOT_HOST is required}"
export FLOWTREE_ROOT_PORT="${FLOWTREE_ROOT_PORT:-7766}"
export FLOWTREE_WORKING_DIR="${FLOWTREE_WORKING_DIR:-${AGENT_HOME}/workspace}"
mkdir -p "${FLOWTREE_WORKING_DIR}"

# Account Nodes (nodes.<i>.kind=account) run each job as another account
# through the worker script install.sh puts beside lib/.
export FLOWTREE_ACCOUNT_WORKER="${FLOWTREE_ACCOUNT_WORKER:-${AGENT_HOME}/bin/account-worker.sh}"

# Podman Nodes (nodes.<i>.engine=podman) use the account's own podman service,
# whose socket is in its runtime directory. systemd names that directory to a
# login session but not to a system service.
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"

# ── Auth check ──────────────────────────────────────────────────────

if [ -z "${CLAUDE_CODE_OAUTH_TOKEN:-}" ] && [ -z "${ANTHROPIC_API_KEY:-}" ]; then
    echo "ERROR: Neither CLAUDE_CODE_OAUTH_TOKEN nor ANTHROPIC_API_KEY is set in ${ENV_FILE}." >&2
    echo "  For Max plan: run 'claude setup-token' and set CLAUDE_CODE_OAUTH_TOKEN" >&2
    echo "  For API key:  set ANTHROPIC_API_KEY" >&2
    exit 1
fi

# ── Git identity (optional, but needed for push) ───────────────────

if [ -n "${GIT_USER_NAME:-}" ]; then
    git config --global user.name "${GIT_USER_NAME}"
fi
if [ -n "${GIT_USER_EMAIL:-}" ]; then
    git config --global user.email "${GIT_USER_EMAIL}"
fi

# ── JVM args ────────────────────────────────────────────────────────

# AGENT_JVM_OPTS is a space-separated option list, intentionally word-split
# into array elements; the workingDirectory grant is appended as one element so
# a workspace path containing spaces reaches the JVM as a single argument.
read -r -a JVM_OPTS <<< "${AGENT_JVM_OPTS:--Xmx2048m}"
JVM_OPTS+=("-Dflowtree.workingDirectory=${FLOWTREE_WORKING_DIR}")

# ── Node labels ─────────────────────────────────────────────────────
#
# platform:linux is detected by the Server itself (AutomaticLabel) for the
# native Node; only the per-host identity is added here, exactly as the
# container entrypoint does. Per-Node labels come from the typed node list
# install.sh appends to agent.properties.

if [ -n "${FLOWTREE_NODE_ID:-}" ]; then
    export FLOWTREE_NODE_LABELS="${FLOWTREE_NODE_LABELS:-}${FLOWTREE_NODE_LABELS:+,}node-id:${FLOWTREE_NODE_ID}"
fi

# ── Launch ──────────────────────────────────────────────────────────

echo "FlowTree Agent starting (native Linux)"
echo "  Controller: ${FLOWTREE_ROOT_HOST}:${FLOWTREE_ROOT_PORT}"
echo "  Node ID:    ${FLOWTREE_NODE_ID:-<auto>}"
echo "  Workspace:  ${FLOWTREE_WORKING_DIR}"
echo "  Install:    ${AGENT_HOME}"
echo "  Java:       $(command -v java || echo 'NOT FOUND on PATH')"
echo "  Claude:     $(command -v claude || echo 'NOT FOUND on PATH')"
echo "  Docker:     $(command -v docker || echo 'not on PATH')"
echo "  Podman:     $(command -v podman || echo 'not on PATH')"

# --enable-native-access sits outside AGENT_JVM_OPTS so an override cannot drop it.
exec java --enable-native-access=ALL-UNNAMED "${JVM_OPTS[@]}" \
    -cp "${AGENT_HOME}/lib/*" \
    io.flowtree.Server \
    "${AGENT_HOME}/conf/agent.properties"
