# Agent Pool

A machine offers agent capacity to a FlowTree network by running **one host
Server** configured with a list of typed **Nodes**. The Server is installed on
the host — a launchd daemon on macOS, a systemd unit on Linux — and connects
outbound to the controller. Each Node takes jobs from the network and runs
them; what differs between Node kinds is only how a job is launched:

| Kind | Class | How a job runs |
|------|-------|----------------|
| `native` | `Node` | In the host Server's own process, on the host (Metal available on macOS) |
| `docker` | `DockerNode` | In a fresh container per job, on the `docker` daemon of `nodes.<i>.context` (or the ambient one), or through the account's own podman service with `nodes.<i>.engine=podman` |
| `colima` | `ColimaNode` | As `docker`, always on a Colima daemon (`nodes.<i>.context`, default `colima`) |
| `account` | `AccountNode` | On the host, as another account (`nodes.<i>.account`), through `sudo` and `account-worker.sh` |

A container Node starts the **agent worker image** once per job. The image's
entrypoint runs a single `JobWorker`: it reads the encoded job from
standard input, runs it (cloning the repository, running the Claude Code CLI,
committing and pushing), writes the job's output as one framed line to standard
output, and exits. There is no FlowTree Server inside a container; agents are
Nodes of the host Server, not Servers of their own.

## Prerequisites

- Java 17 or later and Maven 3.9 or later on the host (the installers build
  the runtime from source)
- For container Nodes: the `docker` CLI and a daemon the Server's account can
  reach (Docker Engine on Linux; Colima, started as that account, on macOS), or
  rootless podman on Linux
  ([Container Nodes on a podman host](../../docs/operations/PODMAN_HOST.md))
- A running FlowTree controller (see [Slack Integration](slack-integration.md))
- A Claude Code OAuth token **or** an Anthropic API key

## Quick Start

```bash
# as the account the Server should run as (macOS; use agent/linux on Linux)
cp flowtree/runtime/agent/macos/agent.env.example ~/flowtree-agent/agent.env
cp flowtree/runtime/agent/macos/nodes.properties.example ~/flowtree-agent/nodes.properties
chmod 600 ~/flowtree-agent/agent.env            # then fill both in
./flowtree/runtime/agent/macos/install.sh
```

The installer checks that every container Node's daemon is reachable, builds
the runtime JARs, builds the agent worker image into each container Node's
daemon, installs `agent.properties` with the node list appended, restarts the
host Server and fails unless it connects to the controller. The first run on a
host stops and prints the one administrator command that registers the
service. See [Running Agents](../README.md#running-agents-one-host-server-per-machine)
in the runtime README for each platform's details.

### Scaling

Capacity is the node list. To add a container agent, add a `nodes.<i>` entry
(indices contiguous from 0) and rerun the installer; to remove one, delete its
entry and renumber. Every job on a container Node gets its own container, its
own overlay filesystem and its own transcript directory, so adding Nodes never
introduces a shared volume.

### Draining and stopping

Draining a machine drains its host Server: close job intake on the controller
(`POST /api/config/accept-automated-jobs` with `{"accept":false}`), wait until
`GET /api/jobs/in-flight` reports no jobs, do the work, then reopen intake.
Restarting the Server (rerunning the installer, or signalling the process the
service manager supervises) restarts every Node on the machine at once.

## Authentication

Credentials are carried exactly as before: what a job carries rides the
serialized job, and the container worker decodes and uses it. The values a job
does not carry are read from the host Server's `agent.env` and passed to every
job's container as environment variables — by name, so their values never
appear in the `docker` argument list:

| Variable | Purpose |
|----------|---------|
| `CLAUDE_CODE_OAUTH_TOKEN` | Claude Code OAuth token from `claude setup-token` (recommended) |
| `ANTHROPIC_API_KEY` | Pay-as-you-go alternative to the OAuth token |
| `FLOWTREE_ROOT_HOST`, `FLOWTREE_ROOT_PORT` | Controller address, for the job's workstream and tool URLs; must be reachable from inside a container |
| `GIT_USER_NAME`, `GIT_USER_EMAIL` | Fallback git identity the image configures |
| `OPENCODE_PROVIDER_URL`, `OPENCODE_API_KEY`, `OPENCODE_DEFAULT_MODEL` | The alternative runner's inference endpoint |
| `AR_CONSULTANT_LLAMACPP_URL` | The consultant's inference endpoint |

`SSH_KEY_DIR`, when set in `agent.env`, names a host directory of SSH keys
that every container mounts read-only at `/home/agent/.ssh`, for private
repositories cloned over SSH. Nothing else in the host environment reaches a
container. A native Node runs in the Server's own environment and uses these
values directly.

## Configuration Reference

`agent.env` (beside the install, kept out of any checkout, mode `0600`):

| Variable | Required | Default | Description |
|----------|----------|---------|-------------|
| `CLAUDE_CODE_OAUTH_TOKEN` | Yes* | -- | OAuth token from `claude setup-token` |
| `FLOWTREE_ROOT_HOST` | Yes | -- | Controller hostname or IP |
| `FLOWTREE_ROOT_PORT` | No | `7766` | Controller FlowTree port |
| `AGENT_JVM_OPTS` | No | `-Xmx2048m` | JVM options for the host Server, also passed to each container job's worker JVM as `MAVEN_OPTS` |
| `GIT_USER_NAME` / `GIT_USER_EMAIL` | No | -- | Fallback git identity |
| `SSH_KEY_DIR` | No | -- | Host SSH key directory, mounted read-only into containers |
| `TRANSCRIPT_DIR_HOST` | No | `~/.flowtree/agent-transcripts` | Host root of the per-job transcript directories |
| `FLOWTREE_NODE_LABELS` | No | -- | Labels for host-resident Nodes (`key:value`, comma-separated) |

\* Either `CLAUDE_CODE_OAUTH_TOKEN` or `ANTHROPIC_API_KEY` must be set.

`nodes.properties` (the typed node list):

| Key | Description |
|-----|-------------|
| `nodes.<i>.kind` | `native`, `docker`, `colima` or `account` |
| `nodes.<i>.labels.<name>` | A label of this Node only; container Nodes take `platform` from here |
| `nodes.<i>.image` | Worker image of a container Node (required for `docker`/`colima`) |
| `nodes.<i>.cpus` / `nodes.<i>.memory` | `docker run --cpus` / `--memory` |
| `nodes.<i>.context` | `docker` context a container Node drives |
| `nodes.<i>.engine` | `docker` (the default) or `podman`, for a `docker` Node |
| `nodes.<i>.devices` | Podman only: comma-separated devices passed to the container (`--device`); none by default |
| `nodes.<i>.mounts` | Podman only: comma-separated host directories mounted read-only at the same path, such as a GPU driver's |
| `nodes.<i>.limits` | Podman only: `required` (the default) refuses to start when the CPU or memory limit is not enforced; `optional` accepts it |
| `nodes.<i>.account` | Host account an `account` Node runs its jobs as (required for `account`) |

There is no default platform label and no platform defaulting at submission.
A job with no required labels may run on any non-relay Node; a job that must
run on a particular platform carries that required label itself.

## Working Directory

A container Node's job runs under `/workspace/project` on the container's
private overlay filesystem; when the job has a `repoUrl` the repository is
cloned into a subdirectory there. The Node passes the root as
`FLOWTREE_WORKING_DIR`, and the worker sets `flowtree.workingDirectory` from
it, so a host-absolute working directory carried by the job is never used
inside the container. A native Node uses the host Server's own working
directory (`FLOWTREE_WORKING_DIR` in `agent.env`, default
`~/flowtree-agent/workspace`).

## How It Works

```
                       +------------+
                       | Controller |
                       |   :7766    |
                       +-----+------+
                             |
                  +----------+----------+
                  |  host Server        |   one per machine
                  |  NodeGroup          |
                  |   Node 0  native    |-- runs the job in-process
                  |   Node 1  colima    |-- docker run --rm -i --init <image>
                  |   Node 2  colima    |-- docker run --rm -i --init <image>
                  +---------------------+
```

1. The host Server connects outbound to the controller and offers its Nodes.
2. The controller routes a job to a Node whose labels satisfy the job's
   required labels; a Node that receives a job it does not satisfy relays it.
3. A native Node runs the job in-process. A container Node encodes the job,
   starts a container with a fresh transcript directory, feeds the encoded job
   to the worker's standard input, streams its output under an outer silence
   guard, forwards the job's output to the job's own output consumer, and
   treats a non-zero container exit as a failed job.
4. Cancelling a task kills its running containers as well as its queued jobs.
5. Job completion events are posted back to the controller.

## Isolation

- One container per job: a private overlay filesystem, Maven install space and
  transcript directory, by construction.
- The only writable mount is the job's own transcript directory at
  `/agent-transcripts`; the image's entrypoint refuses to start with any other
  writable mount, and the Node never adds one.
- Read-only mounts (`SSH_KEY_DIR`) cannot carry data from one job to another.

## Rebuilding

Rerun the installer. It rebuilds the JARs and the worker image, swaps the JARs
in atomically and restarts the host Server. `install.sh --no-build` installs
whatever is already built and leaves the images in the daemons as they are.
`flowtree/runtime/rebuild.sh --agents` builds the worker image on the controller
host's own daemon (proving it builds) and removes any `flowtree-agent-N`
container an older Server-in-a-container deployment left behind.
