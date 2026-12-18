---
status: in-progress
created: 2026-11-26
closed:
tracker: [c2e54a19-0204-46b6-9500-dd8fdf8826bd]
---

# FlowTree on the Host: Containers as a Node Kind

## Summary

FlowTree was designed as **one Server per machine, many Nodes per Server**. Today
we invert that: isolation between agents is obtained by running a whole FlowTree
`Server` inside each Docker container, so one machine ends up with several Servers
that know nothing about each other or about the machine.

This plan makes the container a **kind of `Node`** inside a single host Server. The
native host Node is today's `Node` (runs the job in-process). New Node subtypes —
Docker first, then Colima — hand the job to a container that does the work in
isolation and report the result back. FlowTree becomes the light scheduler that
owns the whole machine; the container runtime becomes an implementation detail of
one Node kind.

The work is staged so each stage is useful alone and reviewable on its own, and
**Stage 1 leaves existing deployments behaving identically**. No new Maven module
is required (see [§6](#6-no-new-maven-module)).

---

## 1. Decisions

The task lists nine decisions. Decisions 1–4 and 7 are settled concretely below;
5, 6, 8 and 9 give a recommendation and the open questions that remain for the stage
that implements them.

### Decision 1 — What crosses the container boundary — **the serialized job**

**Recommendation: (a) the serialized job, decoded and run by a thin worker process
in the container that speaks the existing wire format.**

`flowtree/CLAUDE.md` opens with "the job is the source of truth for the workload":
every property that describes what a job does already lives on `CodingAgentJob`,
travels over the wire, and is visible in the job record. The job *already*
serializes — `Node.addFailedJob(j.toWire())` (`Node.java`) encodes a job to a
String and `Server.instantiateJobClass(String)` decodes it. A
container Node therefore needs no second description of the work: it encodes the
`Job` it dequeued with the same codec path (`CodingAgentJobCodec`,
`GitManagedJobCodec`) and hands the bytes to a worker in the container.

The container runs a **new thin main — `io.flowtree.jobs.CodingAgentJobWorker`**,
NOT a `Server`. It has no `NodeGroup`, no peer connections, no relay. It reads one
encoded job (from a file or stdin), decodes it via `Server.instantiateJobClass`,
calls `job.run()`, and exits with a status that encodes success/failure. This
reuses the **entire** existing execution path — `GitManagedJob.run()`
(`GitManagedJob.java`), the `AgentRunner` (`ClaudeCodeRunner`), `RestartGovernor`,
the inactivity watchdog — unchanged, inside the container.

Two contracts the worker must supply explicitly, because the in-process assumptions
do not hold without a `Server` in the container (both are Stage 2 deliverables, each
with a dedicated tracker task):

- **Output transport.** A native Node's `prepareJob` assigns
  `OutputServer.getCurrentServer()`, but the worker is not a `Server`, so that
  singleton is `null` and would silently drop the job's output. The worker installs
  its *own* output consumer that writes the job's output to its stdout; the Docker
  Node reads that stdout and forwards it to the job's real output consumer on the
  host. The worker does not reuse `OutputServer`.
- **Success/failure signal.** `GitManagedJob.run()` is `final`, catches execution
  exceptions, and returns normally after recording the error, so the worker cannot
  infer the outcome from `run()` returning. It must read the outcome from the job's
  own completion signal (its `CompletableFuture` / recorded error) and encode that
  into its process exit status, which the Docker Node maps back onto the job's
  completion (`addFailedJob` on failure).

Option (b) (a command line built by the Node, results read from files/exit status)
is rejected: it re-describes the job in a second form, cannot run an arbitrary job
type, and duplicates logic the codec already owns. It is exactly the shortcut
`flowtree/CLAUDE.md` warns against.

**Consequence:** a Docker Node can run *any* `Job` whose class is on the worker
image's classpath, because the worker decodes and runs it the same way a native
Node's worker thread does.

**Dependency on in-progress serialization work.** This decision reuses whatever
codec a job already carries rather than defining a new container wire format, so it
composes with the separate, in-progress *pluggable job serialization* work
(`docs/plans/PLAN-20261115-pluggable-job-serialization.md`): that effort has landed
a codec SPI (the string codec stays the default) and proposes an opt-in protobuf
format for coding-agent jobs. A container Node inherits whichever codec its job uses
with no change here — but both efforts touch the encode/decode path, so the
implementer of Stage 2 should confirm the codec SPI is the stable entry point before
building `CodingAgentJobWorker` on top of `Server.instantiateJobClass` directly.

### Decision 2 — Container lifetime — **one container per job (ephemeral)**

**Recommendation: one fresh container per job.**

The current isolation guarantees are all per-container-start: each agent clones the
repo onto its own overlay filesystem (`entrypoint.sh`,
`docker-compose.yml`), gets an isolated Maven install space
(`install.sh`, `MavenInstallSpace`), and its own transcript sink. A
long-lived container that runs jobs in sequence would have to *reset* all of that
between jobs, and a missed reset is a silent cross-job data leak — precisely the
April 2026 collision class documented in the `entrypoint.sh` guard
(`entrypoint.sh`). Ephemeral containers get the same guarantees FlowTree has
today, by construction, with no reset logic to get wrong.

**How per-job state is provided** (this is what Decision 2 settles):

- **Workspace checkout** — the container clones into its container-private overlay
  FS at `/workspace/project`, exactly as today. Never a shared writable mount. A
  serialized `GitManagedJob` can carry an explicit absolute `workingDirectory`, and
  when `repoUrl` is absent `run()` uses that path directly; in the current container
  deployment it is `FLOWTREE_WORKING_DIR` in the Server process that forces the path
  to `/workspace/project`. A worker with no Server must therefore resolve every
  checkout under a container-local root and reject or remap a host-absolute
  `workingDirectory`, so it never receives a host path that does not exist in the
  container. This remapping rule is part of the Stage 2 worker contract.
- **Maven install space** — the per-job split local repository
  (`MavenInstallSpace`) is created inside the container, as today.
- **Transcript volume** — the single sanctioned writable mount at
  `/agent-transcripts` is bound to a **per-job** host subdirectory (the host Server
  allocates a distinct path per launch), preserving the per-agent isolation that
  `tools/ci/validate_agent_volume_isolation.py` enforces today.

The slow cold start (image pull is cached; the cost is `git clone` + a cold Maven
resolve) is the price of isolation and is already paid on every container start
today. A **warm container pool** is a possible later optimization and is called out
as an explicit non-goal of this plan (see [§5 Risks](#5-risks) and Stage 4/5);
introducing it would require the reset discipline above and must not be smuggled in
under the isolation-critical stages.

### Decision 3 — Where the launch seam goes — **a method Node subtypes override**

**Recommendation: a `launch`/`execute` seam on `Node`, overridden by subtypes; and
`NodeGroup` constructs Nodes from typed configuration.**

The project's design rules ("A class IS what its name says"; honor the interface,
not the implementation) favour the subtype: a Docker Node *is* a `Node`. Introduce
a single protected seam the worker thread calls instead of `j.run()`:

```
// Node.java worker thread, today:
j.setExecutorService(pool);
j.run();

// after:
j.setExecutorService(pool);
launch(j);          // protected; native Node runs it in-process
```

`Node.launch(Job)` has the native body (`j.run()`); `DockerNode extends Node`
overrides it to encode the job, start the container worker, stream output, and map
the exit status back onto the job's completion. Everything else on `Node` — the
queue, `satisfies`, relay, peer connections, status — is inherited unchanged, so a
container Node takes part in routing and relay exactly as a native Node does
(task intent #4).

`NodeGroup` stops calling `new Node(this, i, ...)` directly (`NodeGroup.java`)
and instead asks a small factory to build the Node for each typed configuration
entry (`kind -> Node`). The relay Node (`NodeGroup.java`) stays a plain `Node`
with `role=relay`.

A launcher *object* a Node is configured with is rejected: it would make a Docker
Node a `Node` that merely *has* a launcher, inviting `instanceof`/cast checks and a
split of behaviour away from the type that owns it.

### Decision 4 — Configuration format — **a list of typed Node entries; per-Node labels**

**Recommendation: replace the scalar node count with an indexed list of typed Node
entries in the existing properties file, each carrying its own kind, labels, and
resource overrides.**

Today `NodeGroup` reads a single `nodes.initial` count (`NodeGroup.java`) and
builds homogeneous Nodes, and `NodeGroup.setLabel` broadcasts one label set to
*every* child Node (`NodeGroup.java`). That broadcast is the specific thing
that makes a mixed-kind Server impossible: a Server holding a macOS-native Node and
Linux Docker Nodes cannot give them all `platform=linux`.

New format (additive; parsed by `NodeGroupNodeConfig`, which already owns the
`nodes.*` dispatch table, `NodeGroupNodeConfig.java`):

```
# Typed node list. Index is the node id.
nodes.0.kind=native
nodes.0.labels.platform=macos          # or omitted: AutomaticLabel detects it
nodes.1.kind=docker
nodes.1.labels.platform=linux
nodes.1.image=flowtree/agent:latest
nodes.1.cpus=4
nodes.1.memory=4g
nodes.2.kind=docker
nodes.2.labels.platform=linux
```

- **Back-compat:** when no `nodes.<i>.kind` entries are present, fall back to the
  current scalar path — `nodes.initial` native Nodes with group-level labels —
  so existing `agent.properties` files are unchanged (Stage 1 requirement).
- **Per-Node labels:** labels move from group-broadcast to per-Node. `AutomaticLabel`
  (`platform`, `hostname`) still auto-detects values for the **native** Node (it
  describes the host the Server runs on); container Nodes take `platform` from their
  typed config, because the container's platform is a property of the image, not of
  the host. The native Node's `hostname` label continues to come from
  `AutomaticLabel.HOSTNAME`.
- **Routing is already per-Node:** `findNodeForJob` iterates child Nodes and checks
  each one's own `satisfies(requirements)` (`NodeGroupMetrics.java`), and the
  worker relays a mismatched job to the parent for re-routing
  (`Node.java`). So routing by `required_labels` keeps working per Node with
  **no change to the routing code** — the only change is that each Node now carries
  distinct labels instead of inheriting the group's. This is the single most
  important reason the redesign is tractable.

`NodeGroup.setLabel`'s broadcast is retained only for the legacy/back-compat path
(a homogeneous group); the typed path sets labels on each Node directly and does
not broadcast.

### Decision 5 — How the Server reaches the runtime — recommend CLI, host install default

**Recommendation: drive Docker/Colima through their CLIs (`docker run`,
`docker kill`, `docker rm`; Colima via its Docker context), not the socket API, at
least through Stage 4.** The host install is the **default** deployment.

CLI is simpler, adds no client-library dependency (honoring "do not modify
pom.xml"), is identical to what the compose/fleet scripts already shell out to, and
keeps the JVM from holding raw root-equivalent socket access. A Server that itself
runs in a container would need the host's Docker socket bind-mounted — root-
equivalent access to the host — which is exactly why the host install is the
default and the container-hosted Server is discouraged.

**Open questions:** whether a later stage moves to the Docker Engine API over the
socket for finer lifecycle control and native stdout attach (vs. parsing CLI
output); how Colima's `docker` context is selected per Node on a host that also has
Docker Desktop.

### Decision 6 — Progress, cancellation, silence — recommend stream + container kill

**Recommendation:** the boundary carries the same NDJSON event stream, and
cancellation becomes a container kill.

- **Progress / activity stream:** `ClaudeCodeRunner` captures the agent's NDJSON
  internally, and `prepareJob`'s output consumer is invoked only once, after the
  runner finishes — so a worker that merely calls `job.run()` emits *no* per-event
  stdout, and the coarse outer guard below would then be able to kill a healthy job
  during a long tool call. Stage 2 must therefore give the worker an explicit
  streaming hook: either the `AgentRunner` exposes a per-event callback the worker
  forwards to its stdout (preferred), or the outer guard keys off the liveness the
  inner `AgentInactivityMonitor` already tracks rather than off raw container stdout.
  With such a hook the Docker Node reads the container process's stdout and forwards
  it to the job's output consumer, so the activity stream and transcript capture are
  unchanged from a consumer's point of view.
- **Inactivity:** the existing `AgentInactivityMonitor` /
  `AgentRunner.DEFAULT_INACTIVITY_TIMEOUT_MILLIS` (35 min stdout silence,
  `AgentRunner.java`) runs **inside** the container (it is part of the job's own
  `run()` path), so it already governs the agent subprocess. The Docker Node adds a
  coarser outer guard: if the **container process** emits no output for a longer
  bound, the Node `docker kill`s it — this catches a container that wedges below the
  worker (e.g. a hung clone before the agent starts).
- **Cancellation:** today `Node.sendKill(task, relay)` (`Node.java`) removes
  *queued* jobs with that task id and broadcasts `Message.Kill`, but a job already
  running keeps running — the controller only marks the record `CANCELLED`
  (`JobStatsStore.java`: "a cancelled job's agent keeps running"). For a
  Docker Node, `sendKill` must additionally `docker kill`/`docker rm` the container
  for the running task id, so cancellation actually reaches a containerized agent —
  a genuine *improvement* over today's native behaviour. The seam for this is a
  `Node` method the Docker subtype overrides (parallel to the launch seam).
- **A container that dies or never starts:** the Node treats a non-zero container
  exit as a job failure (`addFailedJob`, as today), logs it, and does **not** retry
  the container silently; a container that never starts (image/pull/daemon error)
  is reported, not gated into a skip (the "missing CI resource is reported" rule).

**Open questions:** exact outer-guard timeout relative to the inner 35-minute
window; whether a failed container start requeues to a peer or fails fast; how
mid-stream kill interacts with the in-container `RestartGovernor` relaunch loop.

### Decision 7 — Secrets and credentials — **unchanged (owner decision, 2026-11-29)**

**Owner decision (2026-11-29) — settled.** Credentials are unchanged: they keep
travelling as they do today, serialized with the job (`arManagerToken`, `agentEnv`),
and the containerized worker decodes and uses them directly, exactly as a peer Server
does on the wire now. In the narrow cases where a value is not serialized with the job,
it is supplied to the container as an environment variable or a read-only mounted file —
never a shared writable mount. The credential-reference / redaction design is **not**
wanted and is not to be built; the in-transit exposure that today's wire already carries
is retained deliberately.

Today each container gets tokens/keys from compose env and `:ro` binds
(`docker-compose.yml`, `*vol-ssh`). In the new model the credentials a job carries
ride the serialized job payload instead (see below), so the Server does **not** own a
credential superset that it stamps onto each container. The per-container `-e`/`--mount
...:ro` flags survive only for the narrow values that are *not* serialized with the job,
plus the per-job transcript directory; a job in one container still cannot read
another's: distinct env, distinct `/agent-transcripts` subdir, no shared writable volume
(the `entrypoint.sh` guard and `validate_agent_volume_isolation.py` continue to hold for
the launched containers).

**Already-serialized credentials.** This per-Node injection bounds *cross-container*
exposure (one container cannot read another's env or transcript), but it does not by
itself make the job wire payload secret-free: `CodingAgentJobCodec` already serializes
`arManagerToken` and `agentEnv`, and `Node.toWire()` forwards that payload through
peers, so a relaying Node and the worker that decodes the job already receive those
secrets before any launch-time `-e`/`:ro` injection. That in-transit exposure is
intentionally retained — the wire is already trusted today — and per the owner decision
above no credential-reference / redaction design replaces the inlined secrets; the
per-Node injection boundary bounds cross-container exposure but is not, on its own, a
secret-free wire, and by this decision it is not meant to be.

**Stage 2 behaviour (this is the settled model).** The job's credentials
(`arManagerToken`, `agentEnv`) continue to travel inside the encoded job payload, exactly
as they do on the wire between Servers now, and the containerized worker decodes and uses
them directly. For a credential that already rides the payload, the `DockerNode` makes no
second copy — it does not re-inject `arManagerToken`/`agentEnv` through a separate `-e`,
so the only writable, per-job surface it adds is a distinct transcript directory, and
cross-container isolation holds — and no new secret crosses a boundary that today's wire
does not already cross. This matches the owner decision above: the credential-reference /
redaction design that would replace the inlined secrets with a handle the worker resolves
locally is not wanted, so this is the final behaviour, not an interim step. The one
launch-time injection that remains is the fallback for values *not* carried in the job
payload: such a value is supplied to the worker container as an environment variable or a
read-only mounted file. That fallback is the complement of "no second copy", not a
contradiction of it — the `DockerNode` injects a credential exactly when the payload does
not already carry it, and never duplicates one that it does.

### Decision 8 — Resource limits — recommend runtime-enforced per-Node limits

**Recommendation:** the Server enforces per-Node CPU/memory through the runtime,
from the typed config, mirroring today's compose limits.

`docker-compose.yml` sets `deploy.resources.limits` (`AGENT_CPUS`,
`AGENT_MEMORY`). Those move to `nodes.<i>.cpus` / `nodes.<i>.memory` and become
`docker run --cpus/--memory` flags. GPU maps to Node kind: the native macOS Node has
Metal (the whole reason `macos/install.sh` exists — containers have no Metal,
`install.sh`); Linux Docker Nodes get CUDA/OpenCL via `--gpus` when configured.

**Open questions:** whether the native Node needs any Server-side cap at all (it
shares the host JVM); how GPU contention between several Docker Nodes on one host is
bounded.

### Decision 9 — Migration — recommend no wire change, parallel operation, retire last

**Recommendation:** the wire protocol between Servers does **not** change; the
Server-in-a-container layout keeps working throughout; the old layout is retired
only in the final stage.

Jobs still travel as encoded `Job`s and Nodes still relay exactly as now, so a
machine running the old compose and a machine running the new host Server
interoperate on the same network — a fleet migrates machine by machine, never all
at once. Stage 1 is behaviour-identical (native-only). Each later stage is opt-in by
configuration. The agent container stops starting a Server only in Stage 5, after
the host-install and Docker-Node paths are proven.

---

## 2. How the change maps onto the code

All paths verified against current `master`.

| Concern | File / symbol | Current behaviour | Change |
|---|---|---|---|
| In-process execution | `flowtree/runtime/.../node/Node.java` (worker thread, `j.run()`) | Worker dequeues, checks `satisfies`, runs `j.run()` in-process | Replace `j.run()` with `launch(j)` seam; native body unchanged |
| Node construction | `Node.java` (`Node(NodeGroup,int,int,int)`) | Single concrete class | Add `DockerNode`/`ColimaNode extends Node` overriding `launch` |
| Homogeneous build | `NodeGroup.java` (`nodes.initial`, `new Node(...)` loop, relay Node) | Builds N identical Nodes from a count | Build from typed `nodes.<i>.*` entries via the `NodeKind` kind→Node factory (landed Stage 1); keep count path for back-compat |
| Label broadcast | `NodeGroup.java` (`setLabel` → all children) | One label set applied to every child | Per-Node labels from typed config; broadcast only on the legacy path |
| Config dispatch | `NodeGroupNodeConfig.java` (`setParam`, `applyNodeLabels`) | `nodes.*` keys and `nodes.labels.*` | Typed `nodes.<i>.kind/labels.*` parsing landed in the new `NodeConfig` (Stage 1); `nodes.<i>.image/cpus/memory` fields added there in Stage 2 |
| Routing | `NodeGroupMetrics.java` (`findNodeForJob`), `NodeGroup.java` (`routeJob`) | Least-active child whose own labels `satisfy` the job | **No change** — already per-Node; benefits directly from per-Node labels |
| Relay on mismatch | `Node.java` | Worker relays a mismatched job to parent for re-routing | **No change** — correctly refuses to run a wrong-kind job |
| Label matching | `NodeLabelMatcher.java`, `Node.satisfies` (`Node.java`) | `role=relay` never runs; empty reqs match any non-relay | **No change** |
| Auto labels | `AutomaticLabel.java` (`PLATFORM`, `HOSTNAME`) | Detects host platform/hostname, applied to group | Apply to the **native** Node only; container Nodes take platform from config |
| Job execution path | `GitManagedJob.java` (`run()`, final) → `doWork()` → `AgentRunner` | Clone, lock, prepare, `doWork`, commit; agent via runner | **No change** — runs unchanged inside the container worker |
| Serialization | `Node.toWire`, `Server.instantiateJobClass`, `CodingAgentJobCodec`, `GitManagedJobCodec` | Encode/decode jobs over the wire and for failed-job retry | Reused to carry the job into the container |
| Required labels | `CodingAgentJobFactory.java` (`getRequiredLabels().forEach(job::setRequiredLabel)`) | Factory stamps required labels onto the job | **No change** — routing works per Node from these |
| Inactivity | `AgentRunner.java` (`DEFAULT_INACTIVITY_TIMEOUT_MILLIS`), `AgentInactivityMonitor` | 35-min stdout-silence kill of the agent process tree | Runs inside the container worker; Node adds an outer container guard |
| Cancellation | `Node.java` (`sendKill`), `JobStatsStore.java` | Removes queued jobs, broadcasts `Message.Kill`; running agent keeps going | Docker Node also `docker kill`s the running task's container |
| Container entry | `flowtree/runtime/agent/entrypoint.sh` (`exec java io.flowtree.Server`) | Container starts a full Server | New `CodingAgentJobWorker` main; no Server in the container (Stage 2/5) |
| Pool definition | `flowtree/runtime/agent/docker-compose.yml` | Explicit `agent-N` services, each a Server | Retired; the host Server launches containers per job (Stage 5) |
| Host install model | `flowtree/runtime/agent/macos/install.sh`, `run.sh`, `*.plist` | Native host Server as a launchd daemon | The template for the Linux host install (Stage 3) |
| Server bootstrap | `flowtree/runtime/.../Server.java` (`new NodeGroup(p, …)`) | Builds the group from properties | **No change** to call site; the group reads typed config |

Key structural facts that make this safe:

1. **Routing is already per-Node and label-driven.** The hard part — selecting the
   right Node by capability — exists (`findNodeForJob`), and a mismatched job is
   relayed, not run (`Node.java`). The redesign mostly feeds it *distinct*
   per-Node labels instead of uniform ones.
2. **The job already serializes.** `toWire` / `instantiateJobClass` /
   `CodingAgentJobCodec` are exercised today by the failed-job retry path, so the
   container boundary needs no new serialization format.
3. **The host-install path exists.** `macos/install.sh` already installs and
   supervises a host Server as a daemon, builds/stages JARs atomically, verifies the
   controller connection, and provisions an isolated Maven space — the Linux host
   install is a port of it, not a new design.

---

## 3. Stages

Each stage is independently useful and reviewable. The task's suggested shape maps
one-to-one onto these five stages.

### Stage 1 — Launch seam + typed Node config (native only) — *behaviour-identical* — **IMPLEMENTED**

**Changes (as landed)**
- Added the protected `launch(Job)` seam to `Node`; the native body is today's
  `j.run()` (`Node.java`). The worker thread calls `launch(j)` — the single override
  point a container Node will use.
- Added `NodeKind` (the kind→Node factory enum, `native` only, modelled on the
  existing `AutomaticLabel` strategy-enum) and `NodeConfig` (parses the typed
  `nodes.<i>.kind` / `nodes.<i>.labels.*` entries into an ordered list, validating
  contiguous zero-based indices, unknown kinds, and malformed indices). `NodeGroup`'s
  constructor builds from the typed list when present, falling back to the legacy
  `nodes.initial` loop when `NodeConfig.parse` returns empty.
- Per-Node labels for the typed path are applied directly to each Node by
  `NodeConfig.applyLabels`, never broadcast; the legacy path keeps the `setLabel`
  broadcast.
- **Automatic labels target only host-resident Nodes.** `AutomaticLabel` detection
  runs per Node and only when `NodeKind.describesHost()` is true, so the host's
  `platform`/`hostname` are not copied onto a container Node — resolving the review
  finding that the group-wide broadcast would otherwise mislabel Docker/Colima Nodes.
  (The only kind so far, `native`, is host-resident; `describesHost()` returns
  `false` for the container kinds Stage 2+ adds.)
- No `agent.properties` change ships; the absence of `nodes.<i>.kind` selects the
  legacy path.

**Tests that prove it (landed)**
- `NodeConfigTest` — the back-compat fallback (empty list without a typed entry),
  index/kind/label extraction, ordering, and rejection of gaps, unknown kinds, and
  malformed indices.
- `NodeGroupTypedConfigTest` — two typed native Nodes carrying *different* `platform`
  labels each satisfy only their matching job (the capability the broadcast made
  impossible); per-node labels are not broadcast to siblings; a typed native Node
  with no configured platform takes the host's detected one; the legacy path still
  broadcasts.
- `NodeLaunchTest` — the default seam runs the job in-process, an override replaces
  that body, and the worker thread executes dequeued jobs *through* `launch` (so a
  subtype's override is reached).
- `OfflineNodeTestBase` — shared offline-mode guard the three group tests extend,
  removing the duplicated setup `NodeGroupTest` previously carried inline.

**Rollback / migration**
- Pure addition behind config. Reverting the typed-config parse leaves the legacy
  path. No deployment changes: existing agents read unchanged `agent.properties`
  and behave exactly as before.

### Stage 2 — Docker Node + container worker — **IMPLEMENTED (stub-launcher verified)**

**Changes (as landed)**
- `DockerNode extends Node` overrides `launch`: it encodes the dequeued job, allocates a
  per-job transcript subdir, starts the worker container through an injectable
  `ContainerLauncher` with per-Node `--cpus/--memory` and the job fed to stdin, streams
  the container output under a coarse outer silence guard, forwards the worker's output
  to the job's own `Job.getOutputConsumer()`, and throws on a non-zero container exit so
  the inherited worker loop records the job as failed via `addFailedJob`.
- The launch seam is reached through a `ContainerLauncher` interface (`ContainerRequest`,
  `ContainerSession`), whose production implementation `DockerCliContainerLauncher` shells
  to the `docker` CLI; a test substitutes a stub launcher, so the Node is proven without a
  real runtime (`DockerNodeTest`).
- New `io.flowtree.jobs.CodingAgentJobWorker` main: decode one job via `Job.decode`,
  remap the working directory by setting `flowtree.workingDirectory` to the container
  root, install its own output consumer, run the job, and frame the result
  (`ContainerWorkerResult`) onto stdout with a liveness heartbeat. No `Server`, no
  `NodeGroup`.
- `NodeKind.DOCKER` (`describesHost()=false`) and the `nodes.<i>.image/cpus/memory`
  fields on `NodeConfig` select and configure a Docker Node from typed config.
- `DockerNode.sendKill` override: `docker kill`/`rm` the running task's container.

**The seven design contracts, as resolved in this stage**
1. *Output transport* — the worker installs its own `Consumer<JobOutput>` (no
   `OutputServer`) and frames the output onto stdout; `DockerNode` parses it and forwards
   it to the job's own consumer (new `Job.getOutputConsumer()`).
2. *Success/failure signal* — the worker exits zero once the job's future completes (the
   job self-reports via its completion event, matching the native loop, which only treats
   a thrown exception as a failure); a non-zero exit means the worker/container could not
   run the job, which `DockerNode` throws and the loop maps to `addFailedJob`.
3. *workingDirectory remap* — the worker sets `flowtree.workingDirectory` to the
   container root, which `GitManagedJob.run()` already uses to null any host-absolute path
   and resolve every checkout under that root.
4. *Streaming/heartbeat* — the worker emits a periodic heartbeat line; the `DockerNode`
   outer guard resets on any container output and only kills a container wedged below the
   inner `AgentInactivityMonitor` window.
5. *Credential exposure* — secrets ride the job payload as today; see Decision 7 (the
   credential-reference / redaction design is not wanted — settled owner decision,
   2026-11-29 — and any value not carried in the payload is supplied as an environment
   variable or a mounted file).
6. *Platform labels — no default (owner decision, 2026-11-29)* — there is no
   submission-time platform defaulting and no mandatory platform label. Every Node is
   *capable* of running any job type (coding-agent jobs certainly); no Node kind is
   restricted to a job type by default. Routing still respects a job's required labels:
   a Node runs a job only when its own labels `satisfy` the job's requirements, and a job
   with **no** required labels matches every non-relay Node and goes wherever routing
   sends it — which may be an unpredictable environment, accepted peer-to-peer behaviour.
   No Server-level default, no `CodingAgentJobFactory`/controller
   stamping of a platform requirement, and no required platform label at submission is
   added. A job that must run on a particular platform carries that required label itself
   (as the controller already stamps where a job needs it), and the existing per-Node
   `satisfies` machinery honours it.
7. *sendKill* — `DockerNode.sendKill` kills the running task's container via the launcher.

- Not changed here (Stage 5): the agent image's `entrypoint.sh`/`Dockerfile`/compose. That
  image's `ENTRYPOINT` still started a Server, so `DockerCliContainerLauncher` passed the
  request command's first element as `--entrypoint` and the `DockerNode` command was
  `java -cp /app/lib/* io.flowtree.jobs.CodingAgentJobWorker`. **Superseded in Stage 5**:
  the entrypoint now is the worker, and the `--entrypoint` override is gone.
- Review-round hardening: container names and transcript directories carry a per-launch
  nonce (a factory gives every job it creates the same task id, and task ids are
  sanitized for the runtime); `sendKill` reaches every container registered for the
  task, registration happens before the container starts, and a cancellation is sticky
  (re-applied by the silence guard) so a kill during startup is not lost; the host's
  `FLOWTREE_ROOT_HOST`/`FLOWTREE_ROOT_PORT` are forwarded so the job can resolve its
  `0.0.0.0` workstream/tool URLs (the address must be reachable from inside the
  container); and the result frame carries the full `CodingAgentJobOutput` (prompt,
  session id, exit code), which the `DockerNode` reconstructs.
- Settled by the owner (Decision 7, 2026-11-29): credentials ride the job payload as
  today. Where an agent credential (`CLAUDE_CODE_OAUTH_TOKEN`, `ANTHROPIC_API_KEY`) or git
  identity is not carried in the payload, it is supplied to the worker container as an
  environment variable or a mounted file; no credential-reference / redaction design is
  introduced.

**Tests that prove it**
- Round-trip: `GitManagedJobSerializationTest.roundTripFactory` already proves a
  `CodingAgentJob` survives encode/decode — extend it to assert the worker-side
  decode reconstructs the same job properties (the boundary carries the full job).
- A `DockerNode` unit test with a **stub launcher** (no real Docker) asserting:
  job encoded once; mismatched-label job is never launched (relayed instead); a
  non-zero container exit becomes `addFailedJob`; `sendKill` invokes the container
  kill for a running task id.
- Isolation assertion reusing `validate_agent_volume_isolation.py`'s invariant: the
  per-job launch binds a distinct `/agent-transcripts` subdir and no other writable
  mount.

**Rollback / migration**
- Docker Nodes exist only when configured (`nodes.<i>.kind=docker`). A host with no
  such entries is pure Stage 1. Reverting disables the kind; native Nodes and the
  old compose layout are untouched.

### Stage 3 — Linux host install path (modelled on macOS) — **IMPLEMENTED**

Landed as `flowtree/runtime/agent/linux/` (`install.sh`, `register-unit.sh`, `run.sh`,
`smoke.sh`, `flowtree-agent.service`, `agent.env.example`, `nodes.properties.example`).

**Changes (as landed)**
- `flowtree/runtime/agent/linux/` mirrors `macos/`: `install.sh` builds, stages and swaps
  the JARs atomically, installs `agent.properties` with the operator's typed node list
  (`nodes.properties`, example in `nodes.properties.example`) appended, renders the
  systemd unit (`flowtree-agent.service`) and refuses to continue unless the unit systemd
  loaded is byte-for-byte the rendered one, enabled at boot and not awaiting a
  daemon-reload, then restarts the Server under `Restart=always` and fails unless the new
  process connects to the controller. `register-unit.sh` is the one-time, root-run
  registration from an administrator-owned checkout (it validates the unit before root
  acts on it); `run.sh` is the launcher; `smoke.sh` is the ops-gated end-to-end check
  that sends one job to a native Node and one to a Docker Node through the controller.
- Preconditions: an owner-only env file (it holds the credential), Maven 3.9 or later
  (split local repository), and — when the node list configures a Docker Node — a daemon
  the service account can reach. Never runs as root.
- The parts that do not depend on a service manager (env-file checks, the Maven probe,
  the build, the stage/swap and build provenance) moved into the shared
  `flowtree/runtime/agent/host/install-lib.sh`, which `macos/install.sh` sources too.

**Tests that prove it (landed)**
- `tools/tests/test_linux_host_install.py` drives `install.sh` against fake `systemctl`,
  `ss`, `mvn`, `docker`, `java` and `uname`: unregistered/stale/not-enabled/
  needs-reload units are refused, the JARs are swapped in with provenance, a running
  agent is restarted and its replacement verified, the preconditions (env-file mode,
  Maven version, Docker daemon, root) are enforced, and the rendered unit passes the
  registrar's validation. Its shellcheck test skips where `shellcheck` is absent; CI does
  not install it yet (task f92e28b2, listed under the CI-locked changes below).
- The ops-gated smoke (`smoke.sh`) is not in the unit suite.

**Rollback / migration**
- Additive; the macOS and container deployments are unaffected. A Linux host can run
  the old compose until its host Server is installed and drained onto.

### Stage 4 — Colima (and further runtimes) as Node kinds — **IMPLEMENTED (stub-launcher verified)**

**Changes (as landed)**
- `ColimaNode extends DockerNode` — a thin specialization whose only difference from a
  Docker Node is *which daemon* the `docker` CLI talks to. It overrides nothing: the
  launch seam, the `CodingAgentJobWorker`, output streaming, the outer silence guard,
  cancellation (`sendKill`), resource limits and per-job transcript isolation are all
  inherited from `DockerNode` unchanged, so Colima is one more Node kind behind the
  Stage 2 seam rather than a parallel implementation. This is where **the Colima migration
  plugs in**: a machine using Colima configures `nodes.<i>.kind=colima`.
- `NodeKind.COLIMA` (`describesHost()=false`, like `DOCKER`) builds a `ColimaNode`, so
  the kind→Node factory wires the new kind with no type switch in `NodeGroup`.
- Context selection is explicit and deterministic (Decision 5's open question). A new
  `nodes.<i>.context` field on `NodeConfig` (`context()`) names the `docker` context a
  container Node drives. `DockerCliContainerLauncher` gained a `context` constructor
  argument and passes it as a `docker --context <name>` **global flag** (before the
  subcommand) on every `run` and `rm`; a `null`/empty context leaves the flag off, so an
  unconfigured Docker Node behaves exactly as before. A `ColimaNode` resolves its context
  to the configured one or, when none is set, Colima's own default context `colima`
  (`ColimaNode.DEFAULT_CONTEXT`), and always names it — never relying on the ambient
  `DOCKER_CONTEXT` or the current-context setting. So a host running Docker Desktop
  alongside Colima never sends a Colima Node's container to the wrong daemon.
- Additive: `DockerNode`'s public constructor now builds its launcher from
  `config.context()` (null for today's configs → no flag). Native and Docker Nodes, the
  compose deployment and the container deployment are unchanged. Any further runtime
  (e.g. a remote builder) is a further `Node` subtype behind the same seam.

**Tests that prove it (landed)**
- `ColimaNodeTest` — the stub-launcher tests parameterized over the Colima context: the
  Colima kind builds a `ColimaNode` that is a `DockerNode`; the job is encoded once into
  the request; a mismatched-label job is refused by `satisfies` (so the worker relays it
  rather than running it); a non-zero container exit is thrown onto the failure path;
  `sendKill` kills the running container; the context defaults to `colima` and a configured
  context overrides it; and the launcher's `docker` invocation names the context as a
  global flag before the subcommand (and omits it entirely for the ambient context).
- `NodeConfigTest` — the Colima `nodes.<i>.context` parse: the context is read alongside
  the image, is `null` when unset, is rejected when it has no matching `kind`, and a
  per-node label named `context` is stored as a label rather than misread as the selector.
- The Stage 2 stub infrastructure (`StubContainerLauncher`, `StubContainerSession`,
  `StubContainerJob`) was extracted from `DockerNodeTest` into shared package-private test
  classes so both `DockerNodeTest` and `ColimaNodeTest` drive the same seam without
  duplication.
- The ops-gated Colima-host smoke is **not** in the unit suite (it needs a real Colima
  host); it is deferred to the ops environment per Stage 5 rather than gated on a property
  here.

**Rollback / migration**
- A new kind behind config; reverting removes the kind. Colima and Docker hosts
  coexist on the same FlowTree network because the wire protocol is unchanged.

### Stage 5 — Operations and retirement of the Server-in-a-container layout — **IMPLEMENTED in the repository; CI-locked changes and host cutover pending**

**Changes (planned)**
- Port deploy / drain / rebuild / fleet scripts from "an agent is a container
  running a Server" to "a host Server with configured Nodes": draining a machine
  drains its host Server; rebuild restarts one host Server, not N containers.
- The agent image's entrypoint stops starting a `Server`
  (`entrypoint.sh`) — the image is now only the per-job worker.
- Retire `docker-compose.yml`'s explicit `agent-N` Server services
  (`docker-compose.yml`).
- Update architecture/operations docs (`flowtree/runtime/README.md`,
  `flowtree/runtime/docs/node-relay.md`, operations docs) to the new model.

**Changes (as landed)**

*Worker output encoding (task 9847c7db).*
- `JobOutput` (base/io) gained a protected extension point — `encodeExtension()` /
  `decodeExtension(String)` — so a subtype's own fields travel through
  `JobOutput.encode()`/`decode(String)` as one segment between the timestamp and the
  output. A plain `JobOutput` writes no segment, so its encoding is unchanged; `decode`
  asks a fresh instance of the encoded class whether it has one. `decode` was also made
  robust: it no longer throws on an empty output or mis-parses an output that starts
  with `/`.
- `CodingAgentJobOutput` has a no-argument constructor and carries its exit code,
  session id and prompt in that segment (decimal exit code; Base64 session id and
  prompt, `-` for null), so a prompt with line breaks or the entry separator cannot
  corrupt the record.
- `ContainerWorkerResult` now carries the `JobOutput.encode()` of whatever output the job
  emitted (Base64 on the framed line, so it stays newline-safe), and `jobOutput()` decodes
  it back to the same type. `CodingAgentJobWorker` captures any `JobOutput` with no
  `instanceof`, and `DockerNode` forwards the decoded output tagged with the host job's
  task id (`JobOutput.setTaskId`).
- `ContainerWorkerResultTest` round-trips a plain `JobOutput` (every field, multi-line
  output containing the separator) and a `CodingAgentJobOutput` (type, prompt, session id,
  exit code, multi-line text), and an output whose session id and prompt are absent.

*The agent image is only the per-job worker.*
- `flowtree/runtime/agent/entrypoint.sh` keeps the writable-mount guard and the git
  identity, then `exec`s one `CodingAgentJobWorker` (stdin stays attached). It never
  starts a Server. The `Dockerfile` no longer copies `agent.properties`.
- `DockerCliContainerLauncher` no longer passes `--entrypoint`; the container runs the
  image's own entrypoint, so the in-image guard now runs for every job. It adds `--init`
  (zombie reaping, which compose's `init: true` used to provide) and passes environment
  values by name (`-e NAME`) with the values in the `docker` process's own environment,
  so a credential never appears in the host's process table. `ContainerRequest.command()`
  and `DockerNode.WORKER_CLASSPATH` are gone.
- Credentials are unchanged (Decision 7): what the job carries rides the payload. The
  values it does not carry are forwarded from the host Server's environment as container
  environment variables (`DockerNode.FORWARDED_ENV`: `FLOWTREE_ROOT_HOST/PORT`,
  `CLAUDE_CODE_OAUTH_TOKEN`, `ANTHROPIC_API_KEY`, `GIT_USER_NAME/EMAIL`,
  `OPENCODE_PROVIDER_URL/API_KEY/DEFAULT_MODEL`, `AR_CONSULTANT_LLAMACPP_URL`), and
  `SSH_KEY_DIR`, when set, is mounted read-only at `/home/agent/.ssh`. No other host value
  reaches a container, and no credential-reference design was introduced.

*Compose, rebuild and the host installers.*
- `flowtree/runtime/agent/docker-compose.yml` defines a single build-only `agent` service
  with no volumes, no restart policy and no fixed image name (compose names it after the
  project, so a rehearsal never retags the image a live Node runs). The `agent-N` Server
  services, `start.sh` and the pool's `.env.example` are removed.
- `rebuild.sh --agents` builds that image (proving it builds, which the rehearsal relies
  on) and then `docker compose ... down --remove-orphans` removes any `flowtree-agent-N`
  Server container an older deploy left behind. It no longer needs or prompts for agent
  credentials; `FLOWTREE_AGENT_ENV` is now read only by `--with-llm`. `test-rebuild.sh`
  pins the order (image build → preflight → controller swap → retirement), that no agent
  container is started, and that a failed image build retires nothing.
- `host/install-lib.sh` gained the node-list helpers both installers use:
  `container_nodes` (parses `nodes.<i>.kind/context/image` with the runtime's
  `java.util.Properties` separators; a colima Node with no context resolves to `colima`,
  exactly as `ColimaNode` does), `require_container_runtimes` (`docker [--context]
  info` for every container Node, then a configured image), `build_worker_images` (builds
  the worker image into each distinct context/image once, skipped under `--no-build`) and
  `install_agent_properties`. `macos/install.sh` now supports `nodes.properties` too, so a
  macOS host Server runs one native Node plus Colima Nodes; `macos/nodes.properties.example`
  shows that list. Both `agent.env.example` files document the forwarded values.
  `tools/tests/test_linux_host_install.py` covers the context check, the missing-image
  refusal and the per-context image build.
- Draining is unchanged in mechanism and now means "drain the host Server": the
  controller's intake switch plus `GET /api/jobs/in-flight`, then the installer.

*Documentation.* `flowtree/runtime/README.md` (overview, the worker image, "Running
Agents: one host Server per machine" with a typed `agent.properties` example of one
native Node, two Colima Nodes and a Docker Node, draining), `flowtree/runtime/docs/agent-pool.md`
(rewritten), `flowtree/runtime/docs/node-relay.md` (one Server per machine, `launch`,
per-Node labels, no default platform label), `flowtree/docs/operations/SETUP.md`,
`OPENCODE.md` (transcript isolation and location), `COLIMA_DEPLOY_HOST.md` (task
609f5405: the deploy host runs the controller stack on a service account's Colima and one
host Server with `nodes.<i>.kind=colima` Nodes on the agent account's Colima),
`docs/internals/standalone-modules.md` and the stack-setup tutorial.

*Controller deployment.* Untouched (§4): no controller code, controller compose file or
controller image changed.

**Tests that prove it**
- `ContainerWorkerResultTest`, `DockerNodeTest` (the image entrypoint runs unchanged with
  `--init`; forwarded values stay out of the argument list; SSH keys are mounted
  read-only), `ColimaNodeTest`, `NodeConfigTest`, `CodingAgentJobWorkerTest`.
- `flowtree/runtime/test-rebuild.sh`, `tools/tests/test_linux_host_install.py`,
  `tools/tests/test_native_access_launchers.py`, `tools/tests/test_deploy_rehearsal.py`
  and `tools/ci/test_validate_agent_volume_isolation.py` (the real compose file still
  validates: one agent service, no volumes).

**Rollback / migration**
- This is the only stage that removes the old path. Merging it retires the
  Server-in-a-container layout: the next `rebuild.sh --agents` removes the
  `flowtree-agent-N` containers and starts none, and a newly built agent image no longer
  starts a Server. It must therefore be merged only once a host is running the new layout
  (a host Server with container Nodes), and deployed with `redeploy_agents=false` until
  the CI-locked changes below land, because `deploy.yaml` still asserts that
  `flowtree-agent-1/-2` were recreated. Rollback is re-deploying the commit before this
  stage on a machine and restarting its compose stack.

### Stage 5 — CI-locked changes

These files are under the CI-file lock and cannot change on this branch. Apply them
together on one `ci/...` branch, landed with or before the first agent deploy after this
stage merges.

1. **`.github/workflows/deploy.yaml`**
   - `on.workflow_dispatch.inputs.redeploy_agents.description`: replace "Rebuild and
     recreate the agent pool (flowtree-agent-1/-2 and the native macOS agent)" with
     "Rebuild the agent worker image, retire any Server-in-a-container agents, and
     reinstall the host Server (deploy-macos-agent)". *Why:* there is no pool to recreate.
   - Remove the step "Record the agent containers being replaced" (`id: agents_before`).
     *Why:* there are no `flowtree-agent-N` containers to record.
   - Replace the step "Verify the agent pool was replaced" with "Verify no
     Server-in-a-container agent remains": fail if
     `docker ps -aq --filter 'name=^flowtree-agent-'` prints anything. *Why:* the current
     step fails every agent deploy once `rebuild.sh --agents` retires those containers;
     the new invariant is that none exist.
   - In "Rebuild and restart the controller stack", drop the `FLOWTREE_AGENT_ENV`
     variable, its `vars.FLOWTREE_AGENT_ENV` wiring and the
     `/Users/Shared/flowtree/secrets/agent.env` fallback, and reword the comment about
     `--agents` ("the agent image bundles the flowtree JARs … leaves flowtree-agent-1/-2
     on the JARs") to: `--agents` builds the worker image and retires old agent
     containers; a running agent changes only when `deploy-macos-agent` reinstalls the
     host Server. *Why:* `rebuild.sh --agents` no longer reads agent credentials.
   - `deploy-macos-agent` header comment: replace "The Docker pool has no GPU. This job
     keeps a third agent — a plain JVM under launchd …" with a description of the machine's
     one host Server (a native Node with Metal plus Colima Nodes) that `install.sh` rebuilds
     — JARs and the worker image in the agent account's Colima — and restarts. *Why:* that
     job is now the whole agent deploy for the host. No step change is required: it already
     runs `macos/install.sh`, which builds the worker image into the Colima context its
     node list names. The `ar-deploy-agent` runner account must have Colima and the
     `docker` CLI on `FLOWTREE_AGENT_PATH`/the launchd PATH (see `COLIMA_DEPLOY_HOST.md`).
2. **`tools/ci/drain-agent-jobs.sh`** — no functional change required: it counts the
   controller's in-flight jobs across every workstream, which is exactly "drain the
   machine's host Server" in the new model. Optional wording: "agent containers" →
   "agent jobs" in the header comment.
3. **`tools/ci/validate_agent_volume_isolation.py`** and
   **`tools/ci/test_validate_agent_volume_isolation.py`** — assert the per-job launch
   isolation instead of per-service compose isolation:
   - Validator: the agent compose file must define agent services that are image builds
     only — fail if an agent service declares any `volumes`, a `restart` policy, a
     `command`, or an `entrypoint` (a long-running agent service is the retired layout);
     keep "no agent services found" as an error so the file cannot silently vanish.
     Keep the cross-service checks for any compose file passed explicitly.
   - Tests: a case proving a compose file with an `agent-1` service carrying a transcript
     volume now fails ("a Server-in-a-container service"), a case for `restart:` and one for
     `command:`; the real-file test keeps passing. Per-job isolation itself (a distinct
     `/agent-transcripts` subdirectory per launch and no other writable mount) is asserted
     in Java by `DockerNodeTest.eachJobGetsAnIsolatedTranscriptDirectory` and
     `sshKeysAreMountedReadOnly`; reference those in the validator's docstring.
   - `.github/workflows/analysis.yaml`, `agent_isolation_changed`: add
     `flowtree/runtime/src/main/java/io/flowtree/node/DockerNode.java` and
     `flowtree/runtime/src/main/java/io/flowtree/node/DockerCliContainerLauncher.java`
     to `ISO_FILES`. *Why:* those classes now own the isolation the compose file used to
     express.
4. **Shellcheck in CI (task f92e28b2)** — `.github/workflows/analysis.yaml`, job
   `python-tests`: add a step before the tests that installs shellcheck
   (`sudo apt-get update && sudo apt-get install -y shellcheck`) so
   `tools/tests/test_linux_host_install.py::ScriptHygieneTests::test_scripts_are_shellcheck_clean`
   runs instead of skipping, and extend that test's script list (not CI-locked, but done
   in the same change) to `flowtree/runtime/agent/entrypoint.sh`,
   `flowtree/runtime/agent/macos/install.sh` and `flowtree/runtime/rebuild.sh`, all of
   which Stage 5 changed. Fix any finding in the scripts; never exclude a check.
5. **`tools/ci/macos/README.md`**, section "Deploying the native macOS agent": describe
   the agent as the machine's one host Server (native Node + Colima Nodes) and add that
   the `worker` account needs Colima started under it (as a LaunchDaemon with
   `UserName` set to it) and `docker` on its tool PATH, because `install.sh` now builds the
   worker image into that Colima daemon. *Why:* documentation of the runner the deploy
   job uses; it lives under the lock.
6. **`.github/CLAUDE.md`** (not under the lock, but it documents the workflows above and
   should change with them): rewrite "The agent pool is part of the deploy" to say the
   deploy builds the worker image, retires `flowtree-agent-N` containers and asserts none
   remain, and that `deploy-macos-agent` reinstalls the host Server; update the
   `agent-volume-isolation` job description to the per-job isolation in item 3.

Done on this branch rather than deferred, because it is outside the lock: the Docker-daemon
precondition tests in `tools/tests/test_linux_host_install.py` passed on a host with a real
`docker` in `/usr/local/bin` (the installer's default tool path precedes the fake), so they
now point `FLOWTREE_AGENT_PATH` at the fake bin and exercise the fake.

---

## 4. The controller's own deployment is not disturbed

The controller Server is constructed the same way (`Server.java`); none of the
stages change controller code. The controller keeps routing by `required_labels`
and relaying to peer Servers exactly as today, because the wire protocol and
`routeJob`/`findNodeForJob` are unchanged. A host Server is just another peer that
happens to own container Nodes.

---

## 5. Risks

| Risk | Why it matters | Mitigation this plan relies on |
|---|---|---|
| **Wider blast radius** | One Server per machine means one failure stops every agent on it, where today a container fails alone. | A container Node's failures are contained in its container; the Node maps a container crash to a job failure (`addFailedJob`) and never propagates it into the Server process. A Node kind must not run host code that can wedge the shared JVM: the Docker Node only shells out (CLI) and reads a stream — it never runs the agent in-process. Stage 1 is behaviour-identical, so the shared-process risk is introduced only with Docker Nodes, incrementally. |
| **Host access** | A Server that can start containers can do anything the runtime can; on shared machines that is real privilege and changes what the isolation/exfil controls protect. | Host install is the **default** (Decision 5), so the Server runs as an ordinary account (as `macos/install.sh` already does — never root, `install.sh`), not as a container with the host Docker socket. The exfil/mount guards (`entrypoint.sh`, `validate_agent_volume_isolation.py`) continue to apply to each launched container. |
| **Isolation regressions** | Today isolation of filesystem, Maven repo, transcripts, credentials is by construction (separate containers); each becomes something the Docker Node must set up, and a mistake is silent. | One container per job (Decision 2) keeps the by-construction guarantees. The per-job launch reuses the existing in-container guard (`entrypoint.sh`) and the CI isolation validator, extended in Stage 5 to assert the per-job launch (distinct transcript subdir, no shared writable mount). No warm-pool reset logic is introduced in the isolation-critical stages. |
| **Relay with mixed Node kinds** | Relay/peer selection treats Nodes in a group as interchangeable; mixed kinds make that false, and a job relayed to the wrong kind must be refused, not run in the wrong environment. | Already enforced: `findNodeForJob` only returns a Node whose own labels `satisfy` the job (`NodeGroupMetrics.java`), and a worker that still receives a mismatch relays it rather than running it (`Node.java`). Per-Node labels (Decision 4) make "wrong kind" visible to this existing machinery. By owner decision (2026-11-29) there is **no** default platform label and no submission-time defaulting: a job with no required labels intentionally matches every non-relay Node and goes wherever routing sends it, which may be an unpredictable environment — accepted peer-to-peer behaviour, because every Node is meant to run any job type. This is not a gap to close: no Server-level default and no `CodingAgentJobFactory`/controller platform stamping is added. A job that must run on a particular platform carries that required label itself (as the controller already stamps where a job needs it), and the machinery above then keeps it off the wrong kind. |
| **Operational change** | Deploy/rebuild/drain/fleet scripts are written around "an agent is a container running a Server"; each needs an equivalent, and the controller's deployment must not be disturbed. | Stage 5 ports each script with the old layout still working until then; the host-install scripts are a port of the proven `macos/` scripts; the controller is untouched ([§4](#4-the-controllers-own-deployment-is-not-disturbed)). |

---

## 6. No new Maven module

**No new Maven module is required.** The new code lands in existing modules:

- `Node`, `DockerNode`, `ColimaNode`, the kind→Node factory, and typed-config
  parsing → `io.flowtree.node` in **`flowtree/runtime`** (where `Node`/`NodeGroup`
  already live).
- `CodingAgentJobWorker` → `io.flowtree.jobs` in **`flowtree/runtime`** (where
  `CodingAgentJob` and its codec already live); it reuses `GitManagedJob.run()` and
  the `AgentRunner` contract in **`flowtree/agents`** unchanged.
- The container worker is a build artifact (a Docker image built from the existing
  `Dockerfile`), not a Maven module.
- The Linux host install is shell scripts under `flowtree/runtime/agent/linux/`,
  not a module.

If, during implementation, a stage appears to need a new module, the implementer
must **stop and report it** rather than create one (repository rule: agents never
create Maven modules). Nothing in this plan foresees that need.

---

## 7. Open questions carried forward

Settled: Decisions 1–4 and Decision 7 (credentials — unchanged; owner decision,
2026-11-29), together with the owner decision (2026-11-29) that there is no default
platform label and no submission-time platform defaulting. Carried into their
implementing stages: the runtime-access transport (Decision 5, Stage 2+), outer-guard
timeout and container-death semantics (Decision 6, Stage 2), native-Node resource caps
and multi-Node GPU contention (Decision 8, Stage 2/4), and the warm-container-pool
optimization (explicitly out of scope; revisit only after Stage 5).
