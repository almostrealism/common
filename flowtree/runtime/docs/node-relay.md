# Node Relay and Job Routing

This document describes how jobs move through the FlowTree network,
from submission on the controller to execution on a remote agent. It
is the authoritative reference for the relay mechanism and should be
consulted before modifying any code in `Node`, `NodeGroup`, or
`Connection`.

## Core Concepts

### Servers, NodeGroups, and Nodes

A FlowTree **Server** hosts a single **NodeGroup**. A NodeGroup
contains one or more **Nodes**. Each Node has a job queue, a worker
thread that executes jobs, and an activity thread that manages peer
connections and relays excess jobs.

```
Server
  └── NodeGroup
        ├── Node 0  ← job queue, worker thread, activity thread
        ├── Node 1
        └── Node 2
```

There is one Server per machine. An agent machine runs one **host
Server**, installed on the host, whose Nodes are configured as a typed
list (`nodes.<i>.kind`, see `NodeConfig`). A Node's kind decides only how
its worker thread launches a job (`Node.launch(Job)`): a `native` Node
runs it in the Server's own process, while a `docker` Node (`DockerNode`)
or `colima` Node (`ColimaNode`) runs it in a fresh container per job, whose
worker (`CodingAgentJobWorker`) is not a Server and takes no part in the
network. Every Node, whatever its kind, has the same queue, worker thread,
activity thread, peer connections and relay behaviour described here, so a
container Node is routed to and relays exactly as a native Node does.

### Server Connections vs. Peer Connections

These are two distinct networking layers and confusing them is a
common source of bugs.

**Server connections** (`NodeProxy`) are socket-level links between
two Servers. They live on the `NodeGroupServerRegistry` associated with
this `NodeGroup`. When an agent Server starts, it connects outbound to
the controller Server, creating a `NodeProxy` on each side. Server
connections carry `Message` objects (tasks, connection requests, job
data).

**Peer connections** (`Connection`) are logical links between two
individual Nodes on different Servers. They live in each `Node.peers`
set. A peer connection wraps a `NodeProxy` and targets a specific
remote Node by ID. Peer connections are how jobs actually move
between Nodes.

```
Controller Server              Agent Server
  NodeGroup                      NodeGroup
    NodeGroupServerRegistry ←TCP→ NodeGroupServerRegistry
      [NodeProxy, ...]            [NodeProxy, ...]

    Node 0                       Node 0
      peers: [Connection] ←→ peers: [Connection]
```

### How Peer Connections Are Established

Peer connections are not configured manually. Nodes request them
automatically through the activity thread:

1. A Node's activity thread runs periodically (controlled by sleep
   intervals and the `connect` probability).
2. If the Node has fewer peers than `maxPeers`, it calls
   `this.parent.getConnection(this.id)`.
3. The `NodeGroup.getConnection()` method picks a random entry from
   the server registry and sends a `Message.ConnectionRequest` through
   that `NodeProxy`.
4. The remote `NodeGroup` receives the request, finds its least
   connected child Node, creates a `Connection`, and sends back a
   `Message.ConnectionConfirmation`.
5. Both sides now have a `Connection` in their `peers` set, linking
   a local Node to a remote Node.

The upshot: once two Servers are connected (via `NodeProxy`), their
child Nodes will gradually establish peer connections with each other.
This takes a few seconds after the initial server connection.

## The Job Lifecycle

### 1. Submission

Jobs enter the system through `Server.addTask(JobFactory)`. The
factory is added to `NodeGroup.tasks`. On each iteration of the
NodeGroup run loop, `addJobs(factory)` calls `factory.nextJob()` to
produce a `Job` and hands it to `getLeastLoadedNode().addJob(job)`.

### 2. Queuing

The job enters a child Node's `jobs` queue. `Node.addJob()` also
starts the worker thread if it is not already running.

### 3. Execution or Re-queue

**On a relay Node** (`role:relay`), the worker thread is never
started. Jobs accumulate in the queue and are moved exclusively by
the relay loop in the activity thread. There is no contention.

**On an execution Node**, the worker thread pulls jobs from the
queue. Before executing, it checks `this.satisfies(job.getRequiredLabels())`:

- **Labels match:** The worker executes the job via `launch(job)`: a
  native Node calls `job.run()` in-process; a container Node encodes
  the job and runs it in a fresh container, and a non-zero container
  exit is recorded as a failed job.
- **Labels do not match:** The worker puts the job back at the
  **end** of the queue via `addJob(job)`, yields, and continues to
  the next job. While the worker is busy executing matching jobs,
  the activity thread's relay loop sends the mismatched job to a
  peer.

### 4. Relay

The activity thread (separate from the worker thread) runs
continuously on every Node. On each iteration, after handling
connection establishment, it moves queued jobs to peers. A relay Node
and a worker Node do this differently.

**A relay Node** (`role:relay`, the controller's) dispatches through
`Node.dispatchQueued()`, which asks `RelayDispatch` for the next offer:
the *earliest* queued job that some connected worker can start now —
one whose latest `NodeStatusReport` has the job's required labels and
a free slot that no earlier hand-off has already taken
(`RelayHandOffs.freeSlotsOf`). That job is removed from the queue and
sent to such a worker, chosen at random among equally able ones.

A hand-off takes a slot only until the worker's status accounts for it.
Every status report that arrives is passed to `RelayHandOffs.acknowledge`;
a job the worker has once listed as held is no longer counted against its
free slots, so when it finishes and drops out of the next report its slot
is free again at once rather than after `REPORT_SETTLE`.

- A job no worker can start now keeps its place, and a later job some
  free worker can run is not held behind it.
- A worker that reports no free slot is never sent a job. A job pushed
  to a busy worker would wait behind that worker's running job,
  however long it runs, while other workers sat idle.
- A peer that has never reported a status (a build that does not
  report one) is offered a job only when no reporting peer has the
  job's labels.
- A job the relay has handed off before (it has a hand-off in
  `RelayHandOffs`) is being offered again: it goes only to a worker
  that claims each start (see [Start claims](#start-claims)).

**A worker Node** relays a queued job to a peer only when it cannot
start it soon: when its queue holds more than `minJobs` jobs and it is
either running a job or holding more than one. The relay probability
increases with queue depth, and peer selection is optionally weighted
by activity rating.

The relayed job arrives at the remote Node's `Connection`, which hands
it to `Node.acceptJob()`. On a worker host that routes it through the
group (`routeJobFromHandler`), and `findNodeForJob()` chooses, among
the Nodes whose labels match, one with the least load — queued jobs
plus the job it is running — so a job does not queue behind a running
session while an idle Node with the same labels waits. If no local
Node matches, the job is placed on the relay Node.

**Critical:** the relay Node's queue is fed exclusively by local
worker Nodes (via `parent.addJob()` from the worker thread when labels
do not match). Jobs arriving from the network must never re-enter the
relay Node's queue — see [Relay-to-Relay Circuits](#relay-to-relay-circuits).

On the remote (agent) side, the worker Node picks up the job, checks
labels, claims the start from the controller, and executes it.

### 5. Complete Flow Diagram

```
Controller                              Agent
──────────                              ─────
server.addTask(factory)
  │
  ▼
NodeGroup run loop
  factory.nextJob() → Job
  routeJob(job)
    findNodeForJob() → relay Node (no label match)
  relayNode.addJob(job)
  │
  ▼
relay Node (worker thread not started)
  jobs sit in queue
  │
  ▼
relay Node activity thread
  dispatchQueued(): earliest job a
  free, eligible worker can start
  peer.sendJob(job) ─────────────────→ Connection → acceptJob(job)
                                          routeJobFromHandler(job)
                                            findNodeForJob() → least
                                            loaded matching Node
                                          agentNode.addJob(job)
                                          │
                                          ▼
                                        agent Node worker thread
                                          nextJob() → job
                                          satisfies()? YES
  POST /api/jobs/{id}/claim  ←───────── claim the start
  200 (first claim) ─────────────────→  job.run()
```

## The Controller's Relay Node

The `FlowTreeController` starts its Server with:

```java
flowtreeProps.setProperty("nodes.initial", "1");
flowtreeProps.setProperty("nodes.labels.role", "relay");
```

This creates a single child Node labeled `role:relay` with a large
queue (`nodes.jobs.max=100`) and zero minimum job threshold
(`nodes.mjp=0.0`). The `Node.satisfies()` method returns `false`
for any Node with `role:relay`, regardless of the job's
requirements. This means:

- **The relay Node never executes jobs.** Its worker thread always
  rejects jobs back into the queue.
- **Jobs accumulate in the queue** until the relay Node establishes
  peer connections with agent Nodes.
- **The activity thread dispatches them** to free, eligible workers
  through `dispatchQueued()` (see [Relay](#4-relay)).

The relay Node's worker thread is never started (the `addJob()`
method skips worker startup for Nodes with `role:relay`). This means
there is no contention between the worker and the relay loop — jobs
enter the queue and stay there until the activity thread sends them
to a peer.

### Where an accepted job sits: `JobCustody`

The relay node records every job it hands to a peer in the group's
`RelayHandOffs` ledger. Each `NodeStatusReport` a worker sends now carries its
free and total slots (`slots:f/t`) and the ids of every job it holds
(`jobs:a,b`), and the controller keeps the time of each worker's last report
(`NodeProxy.getStatusReportedAt`). From those, `JobCustody.of` places an
accepted job that has not started:

- `CONTROLLER_QUEUE`: a queue on the controller still holds it.
- `PEER`: a connected worker reports holding it, or it was handed to a
  connected worker that has not reported since (allowing `REPORT_SETTLE`).
- `NOWHERE`: no queue holds it. This covers a job handed to a worker that has
  since disconnected, a job handed to a worker whose later report omits it,
  and a job that no queue on the controller or any connected worker lists.
- `UNKNOWN`: a connected worker has not reported its held jobs.

For a held job, the custody also records whether any connected worker able to
run it (by labels) has a free slot. `LostJobRecovery` escalates using that
classification, not the job's age alone:

- A job found `NOWHERE` on two consecutive scans is escalated at once,
  whatever its age.
- A held job is escalated past the lost threshold only when it is not waiting
  its turn behind busy eligible workers.

Every escalation includes the custody and the controller's view of each
connected worker: labels, busy state, slots, held jobs and report age.
`GET /api/agents` shows the same per-worker fields (`connected`, `reportedAt`,
`freeSlots`, `slots`, `heldJobs`, `claimsStarts`). Each worker host's
`NodeGroup` publishes its status to every connected server every
`STATUS_INTERVAL_MILLIS` (30 seconds) and whenever one of its Nodes starts or
finishes a job; shortly after a reconnect a worker may not have reported yet,
and its capacity is then unknown.

A held job is also escalated once a worker able to run it has reported a free
slot, without the job starting, for `LostJobRecovery.FREE_WORKER_BOUND`
(15 minutes), however young the job.

### Start claims

Just before a worker Node runs a job, it asks the job for permission to start
(`Job.claimStart(worker)`). A job no dispatcher can offer twice grants itself
the start; a job submitted through a controller (`GitManagedJob`) posts
`POST /api/jobs/{jobId}/claim` to the controller found from its workstream URL
(`StartClaim`). The generic `Job` carries no controller URL. The controller moves the job from `SUBMITTED` to `STARTED` in
one conditional write (`JobStatsStore.claimStart`), so it grants the first
claim and answers `409` to a claim by any other worker, and to a job that was
withdrawn or has ended; the worker then drops its copy. The claim names the
job's workstream, read from the same URL, so a job the controller has no record
of is recorded as started in its own workstream. A repeated claim by the
worker already granted — its first answer was lost, so it asked again — is
granted again without moving the recorded start, so the job is not left
`STARTED` with nothing running it. The worker names itself by its host identity
(`HostFingerprint.node()`: host name and network address), process id and Node
name, so neither two worker processes on one host nor two containers sharing a
host name are taken for the same worker. A controller configured without a job
store grants every claim: nothing offers a job twice without the store, since
both restart recovery and the re-offer start from its record of pending jobs.
A `404` comes from a controller that
predates claims and is read as leave to start; any other failure keeps the job
on the worker that dequeued it, which claims it again every 15 seconds. The job
does not go back to the queue meanwhile: a queued job can be relayed, and a
peer's claim for a job whose first answer was lost would be refused, leaving it
`STARTED` with nothing running it. While a claim is being made or retried
the worker counts as working: it reports no free slot for that Node and a load
of at least one, so the group and the controller do not hand it another job to
wait behind the claim. Because the decision is
in the database, it holds across a controller restart.

That single decision is what makes it safe to offer a job to a second worker. A
worker that claims its starts says so in its status report (`claims:true`).

### Offering a job again

Each scan of `LostJobRecovery` (every minute) offers a pending job to the
workers again when `JobCustody.isReofferable()` and its last offer is at least
`LostJobRecovery.REOFFER_AFTER` (2 minutes) old:

- it sits with a worker that is busy (or has not reported since the hand-off)
  while another worker able to run it has a free slot; or
- no queue holds it, for example after the worker holding it restarted.

In both cases every worker that may hold a copy must claim its starts;
otherwise the job is not offered again and is escalated instead. The re-offer
hands the factory persisted when the job was accepted (`PendingJobRecovery`)
back to the controller's group, unless the group still holds the job.

A job accepted before a controller restart is re-dispatched at startup
(`FlowTreeApiEndpoint.recoverPendingJobs`). If a worker still holds it from
before the restart, the start claim admits only one of the two copies.

### Withdrawing a job, and the dispatch view

`POST /api/jobs/{jobId}/withdraw` (`{"reason", "requestedBy"}`) ends a job that
has not started as `CANCELLED`, recording who asked and why, and releases
anything waiting on it. Once the job has started the controller refuses with
`409`. The ar-manager tool `workstream_withdraw_job` is the supported way to
call it; it is refused to a coding agent's session and is available to the
owner and to a dispatch-capable (orchestrator) workstream.

`GET /api/dispatch` (ar-manager `dispatch_view`) lists each connected worker
with its reported slots, held jobs and claim support, the jobs still queued on
the controller, and, for each pending job, its custody, capacity, reason, last
offer and whether it can be offered again.

## Label-Based Routing

### Node Labels

Each Node has a `Map<String, String>` of labels set via
`Node.setLabel(key, value)`. Labels are configured through:

- Typed node list: `nodes.<i>.labels.<key>=<value>` labels Node `<i>`
  alone; such labels are never broadcast to its siblings
- Properties file: `nodes.labels.<key>=<value>` (group-wide)
- Environment variable: `FLOWTREE_NODE_LABELS=key1:value1,key2:value2`
- Auto-detection: `platform` label is set to `macos` or `linux`
- Auto-detection: `hostname` label identifies the machine (see below)
- Auto-detection: `gpu` label names the machine's GPU interface (see below)
- Per-Node properties: `nodes.<i>.labels.<key>=<value>` (typed configuration only)

With the legacy `nodes.initial` count, the group-level labels and the
automatic labels are broadcast to every child Node. With a typed
`nodes.<i>.kind` configuration (`NodeConfig`), each Node's labels are
applied to that Node alone, and `nodes.<i>.labels.*` overrides a
group-level value for the same key. The group-level and automatic labels
reach only Nodes whose kind describes the host (`native`, `account`); a container
Node (`docker`, `colima`) takes neither, because its platform is a
property of its image and the host's `hostname` would misroute jobs meant
for the host onto the container. Set such a Node's `platform` with
`nodes.<i>.labels.platform`.

With a typed node list, the group-wide labels and the automatic labels
apply only to Nodes that run on the host itself (`native`, and `account`,
which runs each job as another account of the same host). A container
Node describes its image, not the host, so it takes `platform` from its
own `nodes.<i>.labels.platform` and never inherits the host's `platform`
or `hostname`. There is no default platform label: a container Node with
no configured `platform` simply has none.

Every Node of a typed configuration, container kinds included, also gets
`node-kind` set to its `nodes.<i>.kind` value (`native`, `docker`,
`colima` or `account`; `NodeKind.LABEL`), unless `nodes.<i>.labels.node-kind`
already sets it. Several runtimes can share a platform, so this is what
tells them apart: `platform:linux,node-kind:docker` reaches a Linux host's
Docker containers and not a Mac's Colima ones. A host set up with
`tools/bin/fleet linux host` also labels each Node it configures
`server=<the host's name>`, so `server:dgx-spark,node-kind:docker` reaches
the containers of that one host.

Labels that describe the machine rather than the configuration are the
`AutomaticLabel` constants. Each knows how to `detect()` its own value
and to `applyTo(Node)` it, and detection never overwrites a configured
value. A new machine-derived label is a new constant there, not a new
branch wherever labels are applied.

`AutomaticLabel.describeMachine()` joins every automatic label this process
can detect into one string, in the terms a job's `required_labels` would
use — e.g. `"platform=linux, hostname=halo"`. `GitManagedJob.describePlacement()`
appends the checked-out branch and short commit hash (e.g.
`"... at feature/x@abc1234"`) and is reported on a job's first phase-entry
status message, since the controller never sees a worker's labels and this is
how a submitter learns which machine took the job and how to target it again.

### The `hostname` Label

Some workloads must run at a specific place on the network rather than
on any machine of a given platform. The `hostname` label exists to
target those, and is auto-detected from the system host name by
`AutomaticLabel.HOSTNAME`.

Detection lower-cases the name and discards any domain suffix, so a
machine reporting `Mac-Studio.local` is labelled `hostname=mac-studio`.
That short form is ordinarily also the machine's name on the private
network overlay, which is the name operators use to refer to it. A job
targets it with the requirement `hostname:mac-studio`.

No label is assigned when the name does not identify a particular
machine — an unresolved host (where the name is the literal IP
address), or `localhost`. Labelling every node identically would let
any of them satisfy a requirement meant for one. When no label is
assigned, jobs requiring a `hostname` simply never match that node.

When a machine's system host name differs from the name it is known by
on the network overlay, configure the label explicitly with
`nodes.labels.hostname=<name>` or
`FLOWTREE_NODE_LABELS=hostname:<name>`. Both are applied before
auto-detection and are left untouched by it.

### The `gpu` Label

A job that has to run on a particular accelerator requires it, for example
`gpu:cuda` for a job that builds and tests the CUDA backend, or `gpu:metal`
for the Metal one. `AutomaticLabel.GPU` detects it: `metal` on every Mac, and
`cuda` on a Linux machine whose NVIDIA kernel driver is loaded (it publishes
`/proc/driver/nvidia/version`). A machine with neither has no `gpu` label, and
its absence is not logged, since most machines have none.

Like every automatic label it reaches only Nodes that run on the host, so a
job that requires a GPU never lands on a container Node, which cannot reach
one. A job on a Mac that needs its work checked on CUDA submits a follow-up
job with `required_labels` `gpu:cuda`, and the controller routes it to a host
Node of a machine with an NVIDIA GPU.

### Job Requirements

Each `Job` can declare required labels via `getRequiredLabels()`.
`ClaudeCodeJob.Factory` propagates these from `setRequiredLabel()`.

### Matching Rules

`Node.satisfies(requirements)` returns true if and only if:

1. The Node does **not** have `role:relay` (relay nodes never execute).
2. Every key-value pair in `requirements` exists in the Node's labels.
3. If `requirements` is empty, any non-relay Node satisfies it.

Nothing stamps a platform requirement onto a job by default, neither at
submission nor on the Server. A job with no required labels may therefore
run on any non-relay Node, native or container; a job that must run on a
particular platform carries that required label itself, and the rules
above then keep it off every Node of the wrong kind.

### Important Invariant

**Relay Nodes do not execute jobs and do not queue jobs received from
the network.** When a relay Node's `addJob()` is called with a job
that arrived from the network, it immediately forwards to the parent
NodeGroup rather than queuing locally. This is intentional: the relay
Node's queue is exclusively for jobs coming from local worker Nodes
that could not satisfy the job's label requirements. Execution Nodes
pull from their own queue and run jobs directly.

## Common Pitfalls

### Relay-to-Relay Circuits

The relay loop sends jobs to a randomly selected peer via
`Connection.sendJob()`. If that peer is another relay Node (e.g. on a
controller Server that has no execution Nodes), the job ends up in
that relay Node's queue and will eventually be relayed back — creating
a closed circuit where the job bounces between relay Nodes indefinitely
without ever reaching an execution Node.

**The rule:** a relay Node's queue must only be fed by local worker
Nodes. When a relay Node receives a job from the network (i.e., its
`addJob()` is invoked as a result of an incoming `Message.Job`), it
must forward the job to its parent NodeGroup immediately. The parent
NodeGroup routes it to a local worker via `routeJob()`, where it will
be executed if a matching Node exists.

The correct flow for network-received jobs on a relay Node is:
```
peer.sendJob(job)
  → NodeGroup.recievedMessage()
  → routeJob(job)
  → findNodeForJob() → null (no local match)
  → relayNode.addJob(job)
  → relay Node detects network origin → parent.addJob(job)   ← forward up
  → NodeGroup routes to execution Node
```

This breaks the circuit: the job is handled by the NodeGroup (which
can route it to any local worker) rather than re-entering the relay
loop that sent it here in the first place.

### Do Not Bypass the Relay Mechanism

The relay loop is the only correct way to move jobs between Nodes on
different Servers. Do not:

- Send jobs directly to a specific server index (`sendTask` with a
  hardcoded index). This bypasses label matching and fails silently
  if the server is unreachable.
- Try to send jobs from the NodeGroup's worker thread using
  `instanceof` checks or special NodeGroup methods. The NodeGroup's
  role is to distribute to child Nodes; the child Nodes relay to
  peers.
- Create parallel relay paths outside the activity thread. The
  activity thread's relay loop already handles peer selection,
  activity weighting, and connection management.

### Relay Depends on Peer Connections

Jobs will not move to remote Servers until peer connections are
established. This happens automatically but takes a few seconds after
server connection. If jobs appear stuck on the controller:

1. Check that the agent Server connected (look for "Added server" in
   logs).
2. Check that the relay Node established peers (look for "Selected"
   or connection messages).
3. Verify `nodes.peers.max` is at least 1 (default: 10).

### Worker Relay Depends on Queue Exceeding minJobs

This applies to worker Nodes; a relay Node dispatches every queued job
through `dispatchQueued()`. The relay loop only fires when
`jobs.size() > minJobs`. The
`minJobs` threshold is computed as `(int)(maxJobs * minJobP)`. With
the defaults (`maxJobs=4`, `minJobP=0.4`), `minJobs` is 1 — meaning
a single job in the queue will **not** trigger relay. A worker
also relays only while it is running a job or holding more than one,
so a job it can start next is not sent away.

### The Worker Thread and Activity Thread Are Independent

The worker thread pulls jobs and either executes or re-queues them.
The activity thread manages connections and relays excess jobs. They
operate on the same job queue but serve different purposes. The
worker thread should never attempt to relay jobs itself — it simply
puts rejected jobs back in the queue for the activity thread to
handle.

## Configuration Reference

| Property | Default | Description |
|----------|---------|-------------|
| `nodes.initial` | `1` | Number of child native Nodes in the NodeGroup; ignored when any `nodes.<i>.kind` is set |
| `nodes.<i>.kind` | -- | Kind of Node `<i>` (`native`, `docker`, `colima`, `account`); indices must be contiguous from 0 |
| `nodes.<i>.labels.<key>` | -- | Label key-value pairs for Node `<i>` only |
| `nodes.<i>.image` | -- | Worker image for a container Node |
| `nodes.<i>.cpus` / `nodes.<i>.memory` | unbounded | Resource limits passed to `docker run` for a container Node |
| `nodes.<i>.context` | ambient (`docker`), `colima` (`colima`) | `docker --context` a container Node targets |
| `nodes.<i>.account` | -- | Host account an `account` Node runs its jobs as |
| `nodes.jobs.max` | `4` | Maximum job queue depth per Node |
| `nodes.peers.max` | `10` | Maximum peer connections per Node |
| `nodes.relay.peers.max` | `10` | Maximum peer connections for the relay Node |
| `nodes.labels.<key>` | -- | Group-level label key-value pairs (every Node in the legacy path; host-resident Nodes only in the typed path) |
| `nodes.relay` | `1.0` | Base relay probability (0.0 to 1.0) |
| `group.thread.sleep` | `10000` | NodeGroup run loop sleep (ms) |
