# Operator Setup

How to bring up a FlowTree controller stack and the agent host Servers
that connect to it. This document is the operator's index — it points to the existing,
authoritative reference for each piece rather than restating it.

For background on what the stack is, see
[../../README.md](../../README.md) (top-level FlowTree overview) and
[../../runtime/README.md](../../runtime/README.md) (controller / agent
deployment details).

---

## One-command bring-up

```sh
./flowtree/runtime/rebuild.sh                # controller stack only
./flowtree/runtime/rebuild.sh --agents       # controller stack + agent worker image
./flowtree/runtime/rebuild.sh --agents-only  # agent worker image only
./flowtree/runtime/rebuild.sh --with-llm     # also start a local LLM server for opencode
```

The script is documented in detail in
[../../runtime/README.md](../../runtime/README.md). The `--with-llm` flag
is documented in [OPENCODE.md](OPENCODE.md).

`--agents` builds the per-job agent worker image on this daemon (and retires
any older Server-in-a-container agent pool still running here); it does not
start an agent. Each machine that offers agent capacity instead runs one host
FlowTree Server, installed separately — see
[runtime/README.md § Running Agents](../../runtime/README.md#running-agents-one-host-server-per-machine)
and the [first-time bring-up checklist](#first-time-bring-up-checklist) below.

---

## Where things live

| Concern | Where it is configured | Reference |
|---------|------------------------|-----------|
| Workstreams (Slack channel ↔ git repo / branch mapping) | `/Users/Shared/flowtree/controller/workstreams.yaml` (operator-managed; example at `flowtree/runtime/src/main/resources/workstreams-example.yaml`) | [runtime/README.md § Workstream configuration](../../runtime/README.md#workstream-configuration) |
| Slack tokens, GitHub orgs, ar-manager bearer secret | `/Users/Shared/flowtree/secrets/` (operator-managed; the shared secret is auto-generated on first `rebuild.sh` run) | [`tools/mcp/SECRETS.md`](../../../tools/mcp/SECRETS.md) |
| Tracker / project board integration | `tools/mcp/manager/server.py` (`tracker_*` MCP tools) | [`tools/mcp/CLAUDE.md`](../../../tools/mcp/CLAUDE.md) |
| Agent host Server env (`FLOWTREE_ROOT_HOST`, `CLAUDE_CODE_OAUTH_TOKEN`) and typed node list | `~/flowtree-agent/agent.env` and `~/flowtree-agent/nodes.properties` of the account the host Server runs as (from `flowtree/runtime/agent/{macos,linux}/*.example`) | [`runtime/README.md § Running Agents`](../../runtime/README.md#running-agents-one-host-server-per-machine) |
| MCP tool inventory pushed to agents (`AR_MANAGER_TOOL_NAMES`) | controller env / `WorkstreamConfig` | [`tools/mcp/CLAUDE.md`](../../../tools/mcp/CLAUDE.md) |
| Per-phase agent runner selection | per-job (`workstream_submit_task`), workstream defaults (`WorkstreamConfig.workstreams[]`), workspace defaults (`WorkstreamConfig.workspaces[]` — legacy `slackWorkspaces[]` is also accepted), or controller default | [../architecture/PHASES.md](../architecture/PHASES.md), [RECIPES.md](RECIPES.md) |

---

## First-time bring-up checklist

1. Clone the repo and `cd` into it.
2. Provision `/Users/Shared/flowtree/controller/workstreams.yaml`. See the
   example file in `flowtree/runtime/src/main/resources/`.
3. Run `./flowtree/runtime/rebuild.sh`. This generates the ar-manager shared
   secret if absent, builds the flowtree JARs, and starts the controller
   stack (`flowtree-controller`, `ar-manager`, `ar-memory`).
4. (Optional — for a local LLM for opencode) Run
   `./flowtree/runtime/rebuild.sh --with-llm`. See [OPENCODE.md](OPENCODE.md).
5. On each machine that will offer agent capacity, install a host FlowTree
   Server (not an agent container). Copy `agent/macos/agent.env.example` (or
   `agent/linux/agent.env.example`) to `~/flowtree-agent/agent.env` and fill in
   the controller host and agent token, optionally copy the matching
   `nodes.properties.example` to `~/flowtree-agent/nodes.properties` for a typed
   node list, and run `./flowtree/runtime/agent/macos/install.sh` (or the Linux
   installer). The first run stops and prints the one `sudo` command that
   registers the service; run it as an administrator, then run the installer
   again. See
   [runtime/README.md § Running Agents](../../runtime/README.md#running-agents-one-host-server-per-machine).
6. (Optional) Configure Tailscale Funnel for public access to ar-manager.
   The `rebuild.sh` Funnel check at the end of every run reports up/down
   status and prints the command to restore service. See
   [runtime/README.md](../../runtime/README.md) for context.

---

## Day-to-day operations

| Task | Command |
|------|---------|
| Restart the controller stack | `./flowtree/runtime/rebuild.sh` |
| Rebuild the agent worker image | `./flowtree/runtime/rebuild.sh --agents-only` |
| Restart a machine's host Server | rerun its installer: `./flowtree/runtime/agent/macos/install.sh` (or the Linux installer) — drain first, see [runtime/README.md § Draining and redeploying a machine](../../runtime/README.md#draining-and-redeploying-a-machine) |
| Restart a single controller service | `./flowtree/runtime/rebuild.sh flowtree-controller` (or `ar-manager`, etc.) |
| Tail controller logs | `docker compose -f flowtree/runtime/controller/docker-compose.yml logs -f flowtree-controller` |
| Tail a machine's host Server logs | `tail -f ~/flowtree-agent/logs/agent.log` on that machine (macOS and Linux) |
