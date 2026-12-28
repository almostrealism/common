# FlowTree

FlowTree is a distributed processing framework built on a decentralized peer-to-peer network. Each node in the network can accept, execute, and relay jobs to other nodes, enabling work to be distributed across an arbitrary number of machines without a central coordinator.

## System Overview

A full FlowTree deployment has two parts — a **controller stack** running on a server and **agent capacity** running wherever compute is available. The controller coordinates job dispatch and integrates with external services; the agents do the actual work.

Agent capacity is one **host Server** per machine, installed on the host (a
launchd daemon on macOS, a systemd unit on Linux) and configured with a typed
list of Nodes: `native` Nodes run jobs in-process on the host (with Metal on
macOS), and `docker`/`colima` Nodes run each job in a fresh container (see
[Running Agents](#running-agents-one-host-server-per-machine) below). Every host
Server connects outbound to the same controller.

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
│  Agent machine: one host Server (launchd / systemd)    │
│                                                        │
│  ┌───────────┐   ┌───────────┐   ┌───────────┐        │
│  │  Node 0   │   │  Node 1   │   │  Node N   │        │
│  │  native   │   │  colima   │   │  docker   │        │
│  │ in-process│   │ container │   │ container │        │
│  │           │   │  per job  │   │  per job  │        │
│  └───────────┘   └───────────┘   └───────────┘        │
└────────────────────────────────────────────────────────┘
```

### Component Roles

| Component | Location | Role |
|-----------|----------|------|
| `flowtree-controller` | `flowtree/runtime/controller/Dockerfile` | Java server that accepts agent connections (:7766), exposes a low-level job submission API (:7780), integrates with Slack, and dispatches `ClaudeCodeJob` instances to agents |
| **`ar-manager`** | `tools/mcp/manager/` | **Preferred entrypoint.** Python MCP server that exposes FlowTree to Claude Code agents, Claude mobile, CI pipelines, and any other HTTP client. Handles authentication, rate limiting, GitHub integration, and memory. |
| `ar-memory` | `tools/mcp/memory/` | Semantic vector store that persists agent memories and decisions across sessions |
| `fleet-db`, `fleet-grafana` | `tools/fleet/`, `flowtree/runtime/controller/grafana/` | Runner-fleet monitoring: the Postgres store every runner host's collector and the GitHub poller write to, and the Grafana capacity dashboard over it. Bound to the tailnet address only; see `tools/fleet/README.md`. |
| Agent host Server | `flowtree/runtime/agent/macos/`, `flowtree/runtime/agent/linux/` | One per machine; connects outbound to the controller and runs `ClaudeCodeJob` instances on its Nodes — in-process, or in a fresh container per job from the agent worker image (`flowtree/runtime/agent/Dockerfile`) with its own git workspace |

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

### Deploy the rehearsed images

```bash
./flowtree/runtime/rebuild.sh --images=<manifest>
./flowtree/runtime/rebuild.sh --images=/Users/Shared/flowtree/deploy/previous.manifest   # roll back
```

The deploy workflow builds nothing. Master's rehearsal publishes the
controller-stack images it tested (`--publish=PREFIX`) and records their
content digests in an image manifest; `--images` pulls exactly those digests,
refuses an image that does not carry its recorded digest, and only then runs
the preflight and the swap. A successful `--images` deploy keeps its manifest
as `deploy/current.manifest` under `FLOWTREE_HOST_DIR`, and the one it replaced
as `previous.manifest`, so a rollback to the digests deployed before is the
second command above.

### The agent worker image

```bash
./flowtree/runtime/rebuild.sh --agents        # controller stack + agent worker image
./flowtree/runtime/rebuild.sh --agents-only   # agent worker image only
```

Agents no longer run as containers that each hold a FlowTree Server (see
[Running Agents](#running-agents-one-host-server-per-machine)). `--agents` builds
the agent worker image on this daemon, which proves it builds, and removes the
`flowtree-agent-N` Server containers an older deploy left behind; it starts no
container and needs no agent credentials. The host Server's installer builds the
image into the daemon of every container Node it runs and restarts that Server,
which is what reaches a running agent.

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
as `FLOWTREE_AGENT_ENV` locates the host Server's agent env file. One file carries every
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

## Running Agents: one host Server per machine

See [Agent Pool](docs/agent-pool.md) for full details.

Each machine that offers agent capacity runs **one FlowTree host Server**,
installed on the host (a launchd daemon on macOS, a systemd unit on Linux) and
configured with a typed list of **Nodes**. A native Node runs jobs in the
Server's own process on the host; a `docker` or `colima` Node starts one
container per job from the agent worker image, whose entrypoint runs a single
`JobWorker` and exits. There is no Server inside a container. Every
Node takes part in routing and relay exactly as before, each with its own
labels, and the Server connects outbound to the controller on port 7766
(`FLOWTREE_ROOT_HOST`).

### The typed node list

The installers append `~/flowtree-agent/nodes.properties` (or the file
`FLOWTREE_AGENT_NODES` names) to the installed `agent.properties`. A macOS host
with one native Node (Metal available) and two Colima Nodes, plus a plain
Docker Node on a second daemon context:

```properties
# conf/agent.properties as installed: the module defaults, then the node list
server.port=-1
nodes.peers.max=4
nodes.jobs.max=1

nodes.0.kind=native

nodes.1.kind=colima
nodes.1.labels.platform=linux
nodes.1.image=flowtree/agent:latest
nodes.1.cpus=4
nodes.1.memory=4g

nodes.2.kind=colima
nodes.2.labels.platform=linux
nodes.2.image=flowtree/agent:latest
nodes.2.cpus=4
nodes.2.memory=4g

nodes.3.kind=docker
nodes.3.context=desktop-linux
nodes.3.labels.platform=linux
nodes.3.image=flowtree/agent:latest
```

- Indices are the node ids and must be contiguous from 0. Without any
  `nodes.<i>.kind` entry the Server builds the legacy homogeneous group of
  native Nodes from `nodes.initial`.
- Labels are per Node and never broadcast to siblings. The native Node takes the
  host's `platform` and `hostname` automatically; a container Node takes its
  `platform` from the file, because that is a property of its image. There is
  no default platform label and no platform defaulting at submission: a job
  with no required labels may run on any non-relay Node, and a job that must run
  on a particular platform carries that required label itself.
- A `colima` Node drives `docker --context <nodes.<i>.context>`, or Colima's own
  `colima` context when none is set — never the ambient context. A `docker` Node
  uses `nodes.<i>.context` when set and the ambient context otherwise.
- `nodes.<i>.cpus` and `nodes.<i>.memory` become `docker run --cpus/--memory`.
- `nodes.<i>.engine=podman` runs a `docker` Node's containers with rootless
  podman, and refuses to start unless those limits are enforced
  (`nodes.<i>.limits=optional` accepts a Node without them).
- `nodes.<i>.devices` and `nodes.<i>.mounts` list the devices and read-only host
  directories a podman Node's jobs may use. See
  [Container Nodes on a podman host](../docs/operations/PODMAN_HOST.md).

Credentials are unchanged: they ride the serialized job as they always have.
The values a job does not carry — the agent token (`CLAUDE_CODE_OAUTH_TOKEN` or
`ANTHROPIC_API_KEY`), the controller address, the fallback git identity and the
`OPENCODE_*`/`AR_CONSULTANT_LLAMACPP_URL` endpoints — are read from the host
Server's `agent.env` and passed to each job's container as environment
variables (by name; the values never appear in the `docker` argument list).
Each container gets its own transcript directory under `TRANSCRIPT_DIR_HOST`
(default `~/.flowtree/agent-transcripts`) mounted at `/agent-transcripts`, and
no other writable mount.

### Start a single agent (bare metal)

```bash
./bin/start-agent.sh
```

Requires Java 17, Maven, Node.js, and the Claude Code CLI installed locally.
This runs in the foreground from the checkout; it is for trying things out.

### macOS host Server (launchd)

```bash
# as the account the Server should run as
cp agent/macos/agent.env.example ~/flowtree-agent/agent.env   # then fill it in
cp agent/macos/nodes.properties.example ~/flowtree-agent/nodes.properties   # optional typed node list
./agent/macos/install.sh
# first time only: it stops and prints the one `sudo` command (register-daemon.sh,
# run from a checkout the administrator owns) that registers the service;
# run it as an administrator, then run install.sh again
```

`install.sh` checks that every container Node's daemon is reachable by this
account (`docker [--context <name>] info`), builds the JARs and installs them
under `~/flowtree-agent`, builds the agent worker image into each container
Node's daemon (a Colima VM does not see images built by Docker Desktop, nor by
another account's Colima), installs `agent.properties` with the node list, and
restarts `com.almostrealism.flowtree-agent` — a LaunchDaemon in the system
domain that runs as this account (`KeepAlive`, so it survives crashes and
reboots with nobody logged in) — then fails unless the new process connects to
the controller. Registering the daemon is a one-time administrator step; every
deploy after it is unprivileged, which is what lets CI do it. It is a daemon
rather than a LaunchAgent because a service account's own launchd domain is
not there after a reboot and, on a host where the account is only reached via
`su`, refuses bootstraps outright. `tools/ci/macos/README.md` ("Deploying the
native macOS agent") covers the runner and the registration.

### Linux host Server (systemd)

The Linux host Server is installed the same way, with a systemd system unit in
place of the LaunchDaemon:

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
configures a container Node, without a daemon the account can reach in that
Node's context. It builds and atomically swaps the JARs under `~/flowtree-agent`,
builds the worker image into each container Node's daemon, appends the
node list to the installed `agent.properties`, renders
`almostrealism-flowtree-agent.service` and fails unless it is byte-for-byte the
unit systemd loaded, enabled at boot and not awaiting a daemon-reload. It then
restarts the process (`Restart=always` brings it back) and fails unless the new
process connects to the controller. `agent/linux/smoke.sh` is the operations
end-to-end check: it sends one job to the native Node and one to the Docker
Node through the controller and requires both to succeed.

### Draining and redeploying a machine

Draining a machine drains its one host Server: close job intake on the
controller (`POST /api/config/accept-automated-jobs {"accept":false}`), wait
for in-flight jobs to finish (`GET /api/jobs/in-flight`), rerun the installer,
and reopen intake. Restarting the host Server restarts every Node on the
machine at once; a running container Node's job ends with it, which is why the
drain comes first. There are no per-agent containers to replace.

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
| `NodeKind` | A Node's kind (`native`, `docker`, `colima` or `account`); constructs the matching `Node` subtype |
| `NodeConfig` | Typed per-Node configuration (kind, labels, image, resource limits, docker context, account) read from `nodes.<i>.*` |
| `WorkerProcessNode` | A `Node` that runs each job in a separate `JobWorker` process: launch, output, cancellation and silence guard |
| `DockerNode` | A `WorkerProcessNode` that runs each job in a fresh Docker container for isolation |
| `ContainerEngine` | The engine a `DockerNode` uses (`docker` by default, or `podman`); supplies the matching launcher |
| `AccountNode` | A `WorkerProcessNode` that runs each job on the host as another account, through `sudo` |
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
- **[Memory Channels](docs/memory-channels.md)** — Workspace-scoped channels that workstreams publish memories and messages to and subscribe to, with channel conversations and job syndication (`io.flowtree.channel`, `ChannelEndpointHandler`, `ChannelMessageHandler`).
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
  agent/                    # Agent worker image + host Server installers
    Dockerfile              # Worker image: one container per job for docker/colima Nodes
    docker-compose.yml      # Builds the worker image (defines no long-running agent)
    entrypoint.sh           # Image entrypoint: runs one JobWorker
    macos/                  # Native macOS host Server (launchd service)
      install.sh
      run.sh
      register-daemon.sh    # root-only registration of the LaunchDaemon (agent or runner); run from an admin-owned checkout
      com.almostrealism.flowtree-agent.plist
      agent.env.example
      nodes.properties.example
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
