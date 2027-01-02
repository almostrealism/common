#!/usr/bin/env bash
#
# Reports whether every MCP server an agent session starts does start on this
# host, for the host Server's account (the one running this script) and for
# every account Node of its node list, and fails, naming the host, account and
# server, when one does not.
#
# The deploy workflow runs it on each host after install.sh, and the
# "Agent Host MCP Check" workflow runs it on every host on demand, so the
# state of the whole fleet can be read from one workflow run. It installs
# nothing into a venv: a server that does not start is reported, and the fix
# is a host install (install.sh), which provisions the venvs.
#
# What it does change, so that a host installed before MCP provisioning
# existed can still be checked: it stages the MCP sources of this checkout
# under FLOWTREE_AGENT_HOME/mcp and installs the current account worker to
# FLOWTREE_AGENT_HOME/bin (its run/kill interface is the one the running
# Server already uses), exactly as install.sh does before its swap.
#
# Usage:
#   flowtree/runtime/agent/host/check-mcp.sh
#
# Environment:
#   FLOWTREE_AGENT_HOME   install directory (default: ${HOME}/flowtree-agent)
#   FLOWTREE_AGENT_NODES  typed node list naming the account Nodes
#                         (default: ${FLOWTREE_AGENT_HOME}/nodes.properties)
#   GITHUB_STEP_SUMMARY   when set, the per-server results are appended to it
#
# Exit codes:
#   0 - every MCP server starts for every account
#   1 - at least one does not, or the check could not run

set -euo pipefail
umask 022

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/../../../.." && pwd)"
AGENT_HOME="${FLOWTREE_AGENT_HOME:-${HOME}/flowtree-agent}"
NODES_FILE="${FLOWTREE_AGENT_NODES:-${AGENT_HOME}/nodes.properties}"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"

# shellcheck source=install-lib.sh
. "${SCRIPT_DIR}/install-lib.sh"

if [ ! -d "${AGENT_HOME}" ]; then
    echo "ERROR: on host $(hostname), ${AGENT_HOME} does not exist; no host Server is installed for $(id -un)." >&2
    exit 1
fi

echo "Checking the MCP servers on host $(hostname) for $(id -un) and every account Node..."
stage_mcp_source
install_account_worker

status=0
check_own_mcp_environment "${SUMMARY}" || status=1
account_mcp_environments check "${SUMMARY}" || status=1

if [ "${status}" -ne 0 ]; then
    echo "ERROR: on host $(hostname), not every MCP server starts; sessions here cannot use the ones named above." >&2
    echo "  Re-run the host install (the deploy workflow, or flowtree/runtime/agent/<os>/install.sh)." >&2
    exit 1
fi
echo "Every MCP server starts on host $(hostname)."
