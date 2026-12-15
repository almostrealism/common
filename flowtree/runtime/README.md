# FlowTree

FlowTree is a distributed processing framework built on a decentralized peer-to-peer network. Each node in the network can accept, execute, and relay jobs to other nodes, enabling work to be distributed across an arbitrary number of machines without a central coordinator.

## System Overview

A full FlowTree deployment has two parts — a **controller stack** running on a server and an **agent pool** running wherever compute is available. The controller coordinates job dispatch and integrates with external services; the agents do the actual work.

The agent pool itself has two kinds of members: a Docker Compose pool of Linux
containers (no GPU), and a native macOS agent running as a launchd service for
jobs that require `platform=macos` (see
[Native macOS agent](#native-macos-agent-launchd-with-metal) below). Both are
deployed by the same workflow and connect outbound to the same controller.
A Linux machine can also join as a native host Server installed by hand (see
[Native Linux host Server](#native-linux-host-server-systemd) below), which is
not part of the deploy workflow.

```
  External triggers
  (Slack, CI, API)
         │
         ▼
┌────────────────────────────────────────────────────────┐
│  Controller Stack  (flowtree/runtime/controller/docker-compose) │
│                                                        │
│  ┌─────────────────────┐    ┌──────────────────────┐  │
│  │  flowtree-controller │    │      ar-manager       │  │
│  │                     │◄───│   (MCP bridge)        │  │
│  │  :7766  peer port   │    │   :8010               │  │
│  │  :7780  HTTP API    │    │                       │  │
│  └──────────┬──────────┘    └──────────────────────┘  │
│             │                          │               │
│             │               ┌──────────▼─────────┐    │
│             │               │      ar-memory      │    │
│             │               │   (vector store)    │    │
│             │               │   :8020             │    │
│             │               └─────────────────────┘    │
└─────────────┼──────────────────────────────────────────┘
              │ outbound :7766
              ▼
┌────────────────────────────────────────────────────────┐
│  Agent Pool  (flowtree/runtime/agent/docker-compose)           │
│                                                        │
│  ┌───────────┐   ┌───────────┐   ┌───────────┐        │
│  │  agent-1  │   │  agent-2  │   │  agent-N  │        │
│  │  Claude   │   │  Claude   │   │  Claude   │        │
│  │  Code CLI │   │  Code CLI │   │  Code CLI │        │
│  └───────────┘   └───────────┘   └───────────┘        │
└────────────────────────────────────────────────────────┘
```

Not pictured above: a native macOS agent (launchd service, not Docker) that
runs alongside this pool and receives jobs labeled `platform=macos`.

### Component Roles

| Component | Location | Role |
|-----------|----------|------|
| `flowtree-controller` | `flowtree/runtime/controller/Dockerfile` | Java server that accepts agent connections (:7766), exposes a low-level job submission API (:7780), integrates with Slack, and dispatches `ClaudeCodeJob` instances to agents |
| **`ar-manager`** | `tools/mcp/manager/` | **Preferred entrypoint.** Python MCP server that exposes FlowTree to Claude Code agents, Claude mobile, CI pipelines, and any other HTTP client. Handles authentication, rate limiting, GitHub integration, and memory. |
| `ar-memory` | `tools/mcp/memory/` | Semantic vector store that persists agent memories and decisions across sessions |
| `fleet-db`, `fleet-grafana` | `tools/fleet/`, `flowtree/runtime/controller/grafana/` | Runner-fleet monitoring: the Postgres store every runner host's collector and the GitHub poller write to, and the Grafana capacity dashboard over it. Bound to the tailnet address only; see `tools/fleet/README.md`. |
| Agent containers | `flowtree/runtime/agent/` | Each agent connects outbound to the controller, receives `ClaudeCodeJob` instances, and executes Claude Code prompts inside a Docker container with its own git workspace |

### ar-manager is the preferred entrypoint

**Do not call the FlowTree controller API (port 7780) directly** except for
low-level diagnostics. Everything that submits jobs, registers workstreams, or
queries status should go through ar-manager:

- **Claude mobile / external AI** — configure ar-manager's public URL (the
  Cloudflare tunnel, or a Tailscale Funnel) as a remote MCP server. The same
  public URL is what the controller hands every agent job as
  `AR_MANAGER_URL`, because agents run where the tailnet is not visible.
- **Claude Code agents** — MCP tools (`workstream_submit_task`,
  `workstream_get_status`, etc.) are served by ar-manager.
- **CI pipelines** — `tools/ci/submit-agent-job.sh` calls ar-manager's HTTP
  API, not the controller directly.
- **Slack** — the controller listens to Slack for interactive use, but
  programmatic submission should still go through ar-manager.

The controller's port 7780 API exists for ar-manager and the Slack integration
to use internally. Bypassing ar-manager means losing authentication, rate
limiting, GitHub integration, and memory tooling.

See the [ar-manager README](../tools/mcp/manager/README.md) for setup
instructions, including how to expose it publicly via Tailscale Funnel.

Agents connect **out** to the controller — the controller never initiates
connections to agents. Agents can therefore run behind NAT or on ephemeral
machines with no inbound firewall rules required.

---

## Running the Controller Stack

### Prerequisites

- Docker with Compose v2
- Java 17 + Maven (for the build step)
- `/Users/Shared/flowtree/controller/workstreams.yaml` — workstream configuration
  (the controller also keeps its `stats` and `workstream-metadata` databases in
  this directory; back it up as a whole)
- `/Users/Shared/flowtree/secrets/` — token files (auto-generated on first run)

### Start everything

```bash
./flowtree/runtime/rebuild.sh
```

This script (run from the repo root):
1. Generates an `ar-manager` shared secret, and the `fleet-db`/`fleet-grafana` passwords, if they don't exist
2. Detects the host's tailnet address for the fleet services (or takes `FLEET_BIND_ADDR`)
3. Runs `mvn package` on the flowtree module
4. Builds and starts the controller stack — `flowtree-controller`, `ar-memory`, `ar-tracker`, `ar-manager`, `fleet-db`, `fleet-grafana` — via Docker Compose

### Rebuild a single service

```bash
./flowtree/runtime/rebuild.sh flowtree-controller   # just the controller
./flowtree/runtime/rebuild.sh ar-manager            # just the manager
```

### Rehearse a deploy

```bash
./flowtree/runtime/rebuild.sh --rehearse --agents
```

`--rehearse` does everything a deploy does up to and including the preflight of
the new images — the Maven build, every image build, the isolated preflight —
then stops: nothing running is stopped, replaced or pruned. Images are built
under a separate compose project (`REHEARSAL_PROJECT`, default
`flowtree-rehearsal`) so the live stack's image tags are never touched. Every
host path the script uses (secrets, data, configuration) derives from
`FLOWTREE_HOST_DIR` (default `/Users/Shared/flowtree`), so a rehearsal on a
machine that is not the deploy host points it at a scratch directory. CI runs
the rehearsal as the `deploy-rehearsal` job; see "What the `deploy-rehearsal` job covers" in [`docs/ci/deployment.md`](../../docs/ci/deployment.md).

### Start the agent pool too

```bash
./flowtree/runtime/rebuild.sh --agents        # controller stack + agent pool
./flowtree/runtime/rebuild.sh --agents-only   # agent pool only (controller already running)
```

The agent image bundles the flowtree JARs, so a change under `flowtree/agents`
reaches a running agent only through one of these two forms — rebuilding the
controller stack alone leaves `flowtree-agent-1`/`-2` on the JARs they were last
built with.

Agent configuration comes from `flowtree/runtime/agent/.env`, which is
gitignored. When rebuilding from a checkout that does not carry it (a CI runner
workspace), point the script at a copy kept outside the working tree:

```bash
FLOWTREE_AGENT_ENV=/Users/Shared/flowtree/secrets/agent.env \
  ./flowtree/runtime/rebuild.sh --agents
```

With no terminal attached, a missing `FLOWTREE_ROOT_HOST` or
`CLAUDE_CODE_OAUTH_TOKEN` fails with the name of the missing key instead of
waiting on a prompt.

### Controller operator settings

Operator settings for the controller stack — the consultant backend
(`AR_CONSULTANT_BACKEND`), its endpoint and model variables, image pins, port
overrides — reach the services through the compose project's env file
(`flowtree/runtime/controller/.env`), which compose interpolates on every
invocation. That file is **gitignored and derived**: a deploy runs from a fresh
checkout whose `actions/checkout` clean step (`git clean -ffdx`) deletes it, and
`rebuild.sh` regenerates it each run. A setting left only in it therefore resets
to its compose default on the next deploy — this is how `AR_CONSULTANT_BACKEND`
silently fell back to `llamacpp`.

Put operator settings in the **operator settings file** instead, which lives
outside the working tree so no checkout clean touches it:

```bash
# /Users/Shared/flowtree/secrets/controller.env
AR_CONSULTANT_BACKEND=openrouter
```

`rebuild.sh` reads it on every run and carries every line into the compose
`.env`. Its location defaults to `${SECRETS_DIR}/controller.env` (beside the
other deploy secrets) and is overridable with `FLOWTREE_CONTROLLER_ENV` — the
deploy workflow passes the `FLOWTREE_CONTROLLER_ENV` repository variable, exactly
as `FLOWTREE_AGENT_ENV` locates the agent pool's env file. One file carries every
setting, rather than a repository variable per setting.

For a value `rebuild.sh` computes itself (`FLEET_BIND_ADDR`), an operator value
wins over the computed default: an exported environment variable first, then the
operator settings file, then detection. After the stack is up the deploy
workflow prints the effective non-secret settings (the backend name, for
instance) in its job summary, so a reset is visible on the deploy that causes it.

### Manual compose commands

```bash
# Start
docker compose -f flowtree/runtime/controller/docker-compose.yml up -d

# View logs
docker compose -f flowtree/runtime/controller/docker-compose.yml logs -f flowtree-controller

# Stop
docker compose -f flowtree/runtime/controller/docker-compose.yml down
```

### Workstream configuration

Workstreams are defined in `/Users/Shared/flowtree/controller/workstreams.yaml`. Each workstream maps a Slack channel (or API endpoint) to a git repository and branch. See `flowtree/runtime/src/main/resources/workstreams-example.yaml` for the full reference.

---

## Running the Agent Pool

See [Agent Pool](docs/agent-pool.md) for full details.

```bash
# Docker (recommended)
./flowtree/runtime/rebuild.sh --agents-only

# Or directly
cd flowtree/agent && ./start.sh
```

Agents read `FLOWTREE_ROOT_HOST` to find the controller and connect outbound on port 7766.

### Start a single agent (bare metal)

```bash
./bin/start-agent.sh
```

Requires Java 17, Maven, Node.js, and the Claude Code CLI installed locally.
This runs in the foreground from the checkout; it is for trying things out.

### Native macOS agent (launchd, with Metal)

The Docker pool runs Linux containers and has no GPU. For jobs that require
`platform=macos`, a native agent runs as a launchd service on a Mac and is
deployed by the same workflow that rebuilds the pool:

```bash
# as the account the agent should run as
cp agent/macos/agent.env.example ~/flowtree-agent/agent.env   # then fill it in
./agent/macos/install.sh
# first time only: it stops and prints the one `sudo` command (register-daemon.sh,
# run from a checkout the administrator owns) that registers the service;
# run it as an administrator, then run install.sh again
```

`install.sh` builds the JARs, installs them under `~/flowtree-agent`, and
restarts `com.almostrealism.flowtree-agent` — a LaunchDaemon in the system
domain that runs as this account (`KeepAlive`, so it survives crashes and
reboots with nobody logged in) — then fails unless the new process connects to
the controller. Registering the daemon is a one-time administrator step; every
deploy after it is unprivileged, which is what lets CI do it. It is a daemon
rather than a LaunchAgent because a service account's own launchd domain is
not there after a reboot and, on a host where the account is only reached via
`su`, refuses bootstraps outright. `tools/ci/macos/README.md` ("Deploying the
native macOS agent") covers the runner and the registration.

### Native Linux host Server (systemd)

On a Linux host, one host Server runs every Node of the machine — native
Nodes that run jobs in-process and, with the Docker Node kind, Nodes that
launch a container per job — instead of one Server inside each agent
container. It is installed the same way as the macOS agent, with a systemd
system unit in place of the LaunchDaemon:

```bash
# as the account the Server should run as
install -D -m 600 agent/linux/agent.env.example ~/flowtree-agent/agent.env   # then fill it in
install -D -m 644 agent/linux/nodes.properties.example ~/flowtree-agent/nodes.properties   # optional typed node list
./agent/linux/install.sh
# first time only: it stops and prints the one `sudo` command (register-unit.sh,
# run from a checkout the administrator owns) that registers the unit;
# run it as an administrator, then run install.sh again
```

`install.sh` refuses to start when the env file, which holds the agent's
credential, can be read or written by any account but its owner, without
Maven 3.9 or later (jobs isolate their
Maven installs with a split local repository) and, when the node list
configures a Docker Node, without a Docker daemon the account can reach. It
builds and atomically swaps the JARs under `~/flowtree-agent`, appends the
node list to the installed `agent.properties`, renders
`almostrealism-flowtree-agent.service` and fails unless it is byte-for-byte the
unit systemd loaded, enabled at boot and not awaiting a daemon-reload. It then
restarts the process (`Restart=always` brings it back) and fails unless the new
process connects to the controller. `agent/linux/smoke.sh` is the operations
end-to-end check: it sends one job to the native Node and one to the Docker
Node through the controller and requires both to succeed.

---

## Core Architecture

A FlowTree network consists of **Servers** and **Nodes**:

- A **Server** listens for peer connections and manages a **NodeGroup** — a collection of Nodes that take jobs from the network and run them.
- Each **Node** maintains peer connections to Nodes on other Servers, forming a mesh network. Nodes relay jobs to peers based on activity ratings and queue depth, naturally load-balancing work across the network.
- Jobs are created by **JobFactory** instances and distributed through the network. When a Node finishes a job, it picks up the next one from its queue or receives relayed work from a peer.

A Node has a **kind** (`NodeKind`) that decides how it runs a job. A *native* Node
(today's `Node`) runs the job in the Server's own process, on the host the Server
runs on. A *Docker* Node (`DockerNode`) runs each job in a fresh container and
reports the result back, so one host Server can offer isolated container capacity
alongside native capacity rather than running a whole Server inside each container.
A *Colima* Node (`ColimaNode`) is a Docker Node whose containers run under Colima:
it passes `docker --context <name>` on every `run` and `rm`, using
`nodes.<i>.context` when set and Colima's default `colima` context otherwise, so a
host that also runs Docker Desktop never sends its containers to the wrong daemon.
A `docker` Node accepts `nodes.<i>.context` too; without it, it uses the ambient context.
A Node's kind, labels and resource limits come from an indexed `nodes.<i>.*`
configuration (`NodeConfig`); the legacy `nodes.initial` count still produces a
homogeneous group of native Nodes, so existing deployments behave identically.

```
Server A (port 7766)         Server B (port 7766)
  NodeGroup                    NodeGroup
    Node 0 <--- peer ----------> Node 0
    Node 1 <--- peer ----------> Node 1
    Node 2 <--- peer ----------> Node 2
```

Servers discover each other through explicit connection (host + port) or through peer-list exchange. The network self-organizes: Nodes adjust their sleep intervals based on activity, request new connections when under-connected, and relay excess jobs to less busy peers.

### Key Classes

| Class | Role |
|-------|------|
| `Server` | Accepts peer connections, manages a `NodeGroup`, routes jobs |
| `NodeGroup` | Collection of `Node` instances (possibly of mixed kinds); manages one or more `JobFactory` tasks, polling each for work per cycle |
| `Node` | Base class: runs one job at a time (in-process for a native Node), relays excess work to peers |
| `NodeKind` | A Node's kind (`native`, `docker` or `colima`); constructs the matching `Node` subtype |
| `NodeConfig` | Typed per-Node configuration (kind, labels, image, resource limits, docker context) read from `nodes.<i>.*` |
| `DockerNode` | A `Node` that runs each job in a fresh Docker container for isolation |
| `ColimaNode` | A `DockerNode` that always targets Colima's `docker` context (`colima` by default) |
| `FlowTreeController` | Entry point for the controller; integrates Slack and the HTTP API |
| `ClaudeCodeJob` | Executes a Claude Code prompt, commits results to git |
| `GitManagedJob` | Base class; handles branch setup, commit, push, and workspace locking |

---

## Capabilities

- **[Coding Agent Integration](docs/coding-agent.md)** — Execute Claude Code prompts as distributed jobs, with automatic git management for committing and pushing changes.
- **[Slack Integration](docs/slack-integration.md)** — Operate coding agents through Slack, with real-time status updates and bidirectional messaging via MCP tools. Includes dynamic workstream registration with auto-created private Slack channels.
- **[CI Integration](docs/ci-integration.md)** — Auto-resolve CI failures and implement plan goals via the verify-completion workflow, with workstream registration, prompt generation, and quality gates.
- **[Node Relay and Job Routing](docs/node-relay.md)** — How jobs move through the network: server vs. peer connections, the relay loop, label-based routing, and the controller's relay Node. **Read this before modifying Node, NodeGroup, or Connection.**
- **[Agent Pool](docs/agent-pool.md)** — Self-contained Docker setup for running a scalable pool of agent nodes, plus a native macOS agent (launchd) for jobs that require `platform=macos`.
- **[MCP Tools for Agent Jobs](../tools/mcp/README.md)** — Which MCP tools are available to coding agents, how they are delivered, and how to configure `workstreams.yaml`.

---

## Runner Monitoring and Build-Runner Selection

The controller monitors the organization's self-hosted GitHub Actions runners
and answers "which runner should a job use?" for CI. It uses the controller's
existing GitHub credentials and GitHub client (`GitHubProxyHandler`) — there is
no second HTTP client and no second token path.

- **`RunnerMonitor`** (`io.flowtree.github`) reads the runners from
  `GET /orgs/{org}/actions/runners` (paginated) through
  `GitHubProxyHandler.listOrganizationRunners` and caches the list for a few
  seconds, so a burst of pipeline runs does not hit GitHub's rate limit. Each
  `GitHubRunner` carries its name, status (online/offline), busy flag, and
  labels.
- **`GET /api/runners/select?required=<label>&fleets=<csv>&org=<org>`** answers
  which runner a job should use. It returns the `runs-on` label list of the
  first fleet, in preference order, that has an online, idle runner carrying the
  required label (e.g. `ar-build`) and the fleet's own labels — or
  `["ubuntu-latest"]` when none does. The response carries `fleet`, `hosted`,
  `listed` and a `reason`; when the controller's token cannot list the runners
  (it lacks the organization "Self-hosted runners" read permission), `listed` is
  `false` and the reason says so, so the caller is never silently answered
  hosted with no explanation.
- **`GET /api/runners?org=<org>`** returns the runner list itself, read-only, for
  diagnostics. The ar-manager MCP tool `github_list_runners` surfaces it.
- The default fleet preference is the CUDA fleet (`ar-ci-cuda`), then the
  OpenCL/ROCm fleet (`ar-ci-cl`), then the Linux CPU fleet (`ar-ci`), then macOS
  last (its runners are the scarcest). The owner reorders it with no commit by
  setting `AR_CI_RUNNER_FLEET_PREFERENCE` (a comma-separated list of fleet
  labels) on the controller; `AR_CI_RUNNER_ORG` changes the monitored
  organization.

Both endpoints are under the same auth as the other `/api/...` routes CI calls.
The `build` job's `select-build-runner` job in `.github/workflows/analysis.yaml`
is the consumer; see "Controller-driven build-runner selection" in
[`docs/ci/analysis-jobs.md`](../../docs/ci/analysis-jobs.md).

---

## Module Structure

```
flowtree/
  controller/               # Controller stack
    Dockerfile
    docker-compose.yml
  agent/                    # Agent pool Docker Compose + Dockerfile
    docker-compose.yml
    Dockerfile
    start.sh
    macos/                  # Native macOS agent (launchd service)
      install.sh
      run.sh
      register-daemon.sh    # root-only registration of the LaunchDaemon (agent or runner); run from an admin-owned checkout
      com.almostrealism.flowtree-agent.plist
      agent.env.example
    linux/                  # Native Linux host Server (systemd system unit)
      install.sh
      run.sh
      register-unit.sh      # root-only registration of the unit; run from an admin-owned checkout
      flowtree-agent.service
      agent.env.example
      nodes.properties.example
      smoke.sh              # ops end-to-end check: one native and one Docker job
    host/
      install-lib.sh        # steps shared by the macOS and Linux installers
  bin/                      # Bare-metal startup scripts
    start-agent.sh
    start-controller.sh
  conf/                     # Runtime properties
    agent.properties
  rebuild.sh                # One-command build + deploy script
  docs/                     # Architecture and integration guides
  src/main/java/io/flowtree/
    Server.java             # Core server with peer networking
    node/                   # Node, NodeKind, NodeConfig, DockerNode, ColimaNode, NodeGroup, Client, Proxy
    msg/                    # Message, Connection, NodeProxy
    jobs/                   # ClaudeCodeJob, GitManagedJob, ExternalProcessJob
    slack/                  # FlowTreeController, SlackListener, SlackNotifier
    job/                    # Job, JobFactory interfaces
    fs/                     # Distributed file system
    scheduler/              # Scheduled job support
```
