---
status: proposed
created: 2026-12-24
closed:
tracker: [8580be48-fe63-48fa-892a-3826a211eabf]
---

# FlowTree without a controller: audit and separation plan

**Status: DRAFT, for the owner's approval. Nothing in Part B is to be implemented until
the owner approves it.**

The front matter says `proposed` because the repository's plan-header validator
(`tools/mcp/common/plan_front_matter.py`, enforced in CI by `tools/tests/test_sweep_plans.py`)
accepts only `proposed`, `approved`, `in-progress`, `completed` and `abandoned`. `proposed`
is its "draft awaiting approval" state.

## The rule

The owner's rule overrides anything written elsewhere in this repository, including
FlowTree's own agent instructions and documentation where they disagree:

> FlowTree cannot depend on access to a controller. The controller is a convenience for
> managing job submissions of a certain kind. The FlowTree platform (Server, Node,
> NodeGroup, NodeProxy, Connection and the rest of the runtime) must remain completely
> functional with no controller. Deployments are run without one, and FlowTree Nodes are
> embedded in desktop software where a controller is meaningless. FlowTree is a platform
> with other consumers.

Wherever this document says **platform**, it means the code a Server and a Node need to
accept, relay and run jobs with their peers. **Controller** means `FlowTreeController` and
everything that exists to manage coding-agent job submissions: the HTTP API, the job
statistics store, workstreams and workspaces, Slack, tracker and GitHub proxying,
remediation, memory channels. **Job** means a `Job` implementation and the code it runs on
a worker. Under the rule, a job may talk to the controller and the platform may not.

## Summary

1. **The platform runs jobs end to end with no controller today.** I ran it on master
   (A4):
   - Three Server JVMs with an empty environment relayed jobs from one Server and
     executed them on the other two.
   - A bare `NodeGroup` in a plain Java program, with no sockets and no configuration,
     ran its jobs.
2. **No platform class references a controller type, calls a controller endpoint or uses
   an HTTP client to reach one** (A2, method stated there). Its only HTTP use is URL
   resource loading and the AWS SDK.
3. **Controller logic and controller-shaped data have nonetheless been built into platform
   packages:**
   - `JobCustody`, a controller class, lives in `io.flowtree.node`.
   - `RelayHandOffs`, the held-job, free-slot and label fields of `NodeStatusReport`, and
     `NodeProxy`'s status JSON exist only for the controller's lost-job diagnosis and its
     `GET /api/agents`.
   - `WorkerProcessNode` forwards "the controller's address" and coding-agent credentials
     into every worker.
   - `WorkerProcessNode` and `DockerNode` depend on coding-agent job classes.
   - The platform's documentation describes the controller as the centre of FlowTree.
   None of these breaks the platform when no controller exists. All of them are the
   ground on which the next platform-to-controller dependency would be built.
4. **One open pull request adds real dependencies of the platform on the controller:**
   "Dispatch waiting jobs first-come to free workers, safely". In it:
   - a worker Node calls `POST /api/jobs/{id}/claim` before running a job, and retries
     forever while the controller is unreachable;
   - a `getWorkstreamUrl()` "controller URL" is added to the base `Job` interface;
   - peer status carries a `claims` flag.
   Twelve other open pull requests change only controller or job code (A3).
5. **The dispatch problem is a platform defect, reproduced with no controller.**
   - The relay pushes to a random peer and is blind to load.
   - A receiving Node always accepts and never re-offers.
   - In headless Servers no peer status is ever sent, because the periodic send requires
     the interactive `Client` singleton.
   - In my run, one worker ran 7 of 8 jobs while the other sat idle for 20 seconds (A6).
   The fix belongs in the platform and involves no controller.
6. **The plan** (Part B):
   - Split the controller into a new module `ar-flowtree-controller` that depends on the
     runtime.
   - Move the coding-agent jobs out of the runtime as well, so that the runtime depends
     on neither.
   - Move every controller conversation into `CodingAgentJob`/`GitManagedJob`, including
     a start claim made by the job itself.
   - Erect build, test, documentation and review barriers so the mistake cannot recur.

---

# PART A — THE AUDIT

All line numbers refer to `origin/master` at the merge of pull request #1491 (commit
`7a31d22205`), the commit this audit was run on. Nothing under `flowtree/` changed between
that commit and the later `origin/master` this branch was merged with, so the numbers
still hold there; they will drift as soon as FlowTree code changes again. They are kept
because this is a dated audit snapshot. `docs/CLAUDE.md` forbids line citations in
durable documentation, so none of them may be copied into the documents B3 item 4
rewrites; name the class and method there instead. All paths are under
`flowtree/runtime/src/main/java/io/flowtree/` unless stated otherwise.

## A1. The map of the code

Method:
- I classified every main-source class of the six Maven modules under `flowtree/` (399
  classes, excluding `package-info`).
- I resolved each class's references to every other FlowTree class by simple name: same
  package, explicit import, wildcard import, and fully qualified name. Comments and string
  literals were removed first, so same-package references are counted and javadoc-only
  links are not.
- A separate text search covered comments and strings for controller concepts that do
  not appear as types.

### Modules and their role

| Module (artifactId) | Path | Role today |
|---|---|---|
| `ar-flowtreeapi` | `flowtree/api` | Platform: `Job`, `JobFactory`, codecs, `Output`. No controller concept on master; the base `Job` interface is clean. |
| `ar-flowtree-base` | `flowtree/base` | Shared helpers (`JsonFieldExtractor`, `GitOperations`, `HostFingerprint`), job helpers (`ManagedDirectory`, `TestHidingAudit`), private-link detectors used by jobs and controller. |
| `ar-flowtree-agents` | `flowtree/agents` | Job: `AgentRunner`, `ClaudeCodeRunner`, `OpencodeRunner`, inactivity watchdog, `HarnessHeartbeatSender` (posts to the controller; job-side, allowed). Its classes already live in `io.flowtree.jobs` and `io.flowtree.jobs.agent`, so `io.flowtree.jobs` is today a package split across this module and `ar-flowtree-runtime`. |
| `ar-flowtree-python` | `flowtree/python` | Job: `JythonJob`. |
| `ar-graphpersist` | `flowtree/graphpersist` | Platform persistence (`DatabaseConnection`, `Query`, resources). |
| `ar-flowtree-runtime` | `flowtree/runtime` | **Platform, controller and jobs together in one module** (below). |

`ar-flowtree-runtime`'s `pom.xml` depends on `ar-flowtreeapi`, `ar-flowtree-base`,
`ar-flowtree-agents`, `ar-flowtree-python`, `ar-graphpersist` and `ar-utils-http`, plus
third-party libraries. Its only use of `ar-utils-http` is the `org.almostrealism.auth.Login`
interface (`Server` and `aws/CognitoLogin`). That module also contains
`org.almostrealism.event.DefaultHttpEventDelivery`, a `java.net.http` client, which no
FlowTree class uses today but which is on the runtime's class path; B3 item 2 bans it.
The libraries only controller code uses are:
- `slack-api-client` and `bolt-socket-mode`, imported by `controller/FlowTreeController.java:20`,
  `controller/WorkspaceConnection.java:19` and `slack/SlackNotifier.java:19`. The Gson
  enforcer exception in `flowtree/runtime/pom.xml` exists only for them.
- `jackson-dataformat-yaml`, imported by `workstream/WorkstreamConfig.java:25`.

NanoHTTPD, HSQLDB, the AWS SDK and Tomcat are also used by platform classes
(`www/WebServerNode`, `fs/OutputServer`, `Server` and `aws/*`, `www/TomcatNode`), so they
stay with the runtime; NanoHTTPD is also what the `api` handlers are built on, which the
controller module gets through its runtime dependency. Jetty (`jetty-server`) is different:
its only importer is `airflow/AirflowJobFactory`, which A1 classes as job code, so the
Jetty dependency leaves the runtime together with `airflow` at B1 step 3.

### Packages of `ar-flowtree-runtime`

| Package | Classes | Category |
|---|---|---|
| `io.flowtree` | `Server`, `ServerLauncher`, `ServerQueryExecutor`, `ServerResourceManager`, `ServerStatusWriter` | Platform |
| `io.flowtree` | `CodingAgentClient`, `Manager` | Client tools for coding-agent / process jobs (import `jobs.CodingAgentJob`, `jobs.ExternalProcessJob`) |
| `io.flowtree.msg` | `Connection`, `Message`, `NodeProxyByteWrapper`, `NodeProxyEventListener`, `NodeProxyStoredObject`, `PeerObjectInputStream` | Platform |
| `io.flowtree.msg` | `NodeProxy` | **Tangled**: socket transport, plus controller-serving status storage and JSON (A2 item P4) |
| `io.flowtree.node` | `Node`, `NodeGroup`, `NodeGroupMetrics`, `NodeGroupMessageHandler`, `NodeGroupNodeConfig`, `NodeGroupServerRegistry`, `NodeGroupStatusRenderer`, `NodeStatusRenderer`, `NodeTimeFormatter`, `NodeActivityListener`, `Proxy`, `Client`, `AutomaticLabel`, `NodeConfig`, `NodeKind`, `NodeLabelMatcher`, `AccountNode`, `AccountProcessLauncher`, `ColimaNode`, `ContainerLauncher`, `ContainerRequest`, `ContainerSession`, `DockerCliContainerLauncher`, `ProcessContainerLauncher` | Platform |
| `io.flowtree.node` | `WorkerProcessNode`, `DockerNode` | **Tangled**: platform Node kinds that depend on coding-agent job classes and forward coding-agent environment (P2, P3) |
| `io.flowtree.node` | `NodeStatusReport` | **Tangled**: platform peer-status payload whose extra fields are read only by the controller (P4) |
| `io.flowtree.node` | `RelayHandOffs` | Platform mechanism; its only reader is `JobCustody` (P5) |
| `io.flowtree.node` | `JobCustody` | **Controller**, placed in the platform package (P5) |
| `io.flowtree.fs`, `behavior`, `scheduler`, `www`, `aws` | resources, behaviours, node kinds, legacy AWS login | Platform |
| `io.flowtree.airflow` | `AirflowJob`, `AirflowJobFactory` | Job (default factory of `ServerLauncher`) |
| `io.flowtree.cli`, `ui`, `test` | CLI, Swing UI, `SubmitJobMain` | Client tools over the platform |
| `io.flowtree.controller` | 32 classes: `FlowTreeController`, `JobStatsStore`, `LostJobRecovery`, `StuckJobScanner`, remediation, statistics, … | Controller |
| `io.flowtree.api` | 41 classes: `FlowTreeApiEndpoint` and every handler | Controller |
| `io.flowtree.slack`, `workstream`, `channel`, `submission`, `tracker` | 14 / 16 / 8 / 5 / 2 classes | Controller |
| `io.flowtree.github` | 24 classes | Controller. Exception: `PullRequest` and `ReviewThread` are data records that worker jobs also read. |
| `io.flowtree.git` | `CommitTrailer`, `MergeSides` | Job |
| `io.flowtree.jobs` | 110 classes | Mostly job (`CodingAgentJob`, `GitManagedJob`, enforcement rules, prompt builders, codecs) |
| `io.flowtree.jobs` | `CompletionListenerFanout`, `JobCompletionListener`, `JobAlertNotifier`, `BlockReportRegistry`, `CiPromptScript`, `PostCompletionCommandValidator`, `PromptTestInstructionLinter` | **Controller** classes in the job package. For example, `CompletionListenerFanout` imports `FlowTreeApiEndpoint`, `SecretsRequestHandler`, `JobStatsStore`, `NotifierRegistry`, `SlackListener`, `SlackNotifier`, `Workstream`, `WorkspaceEntry` and `WorkstreamConfig`. |
| `io.flowtree.jobs` | `CodingAgentJobWorker`, `ContainerWorkerResult` | **Platform** worker-process protocol placed in the job package. `CodingAgentJobWorker` decodes any `Job` and runs it. It references `GitManagedJob.WORKING_DIRECTORY_PROPERTY`, and `ContainerWorkerResult` references `CodingAgentJobOutput`. |

### Edges that matter for the split

- **Platform → controller packages:** none at the type level.
- **Platform → job classes:**
  - `node/WorkerProcessNode.java:20-21` imports `jobs.CodingAgentJobWorker` and
    `jobs.ContainerWorkerResult`; the latter is used at `:260, :366, :373, :378, :380, :442`.
  - `node/DockerNode.java:20` imports `jobs.CodingAgentJobWorker`, used at `:165` and `:186`.
  - `ServerLauncher.java:19` imports `airflow.AirflowJobFactory`, its default factory
    when none is configured (`:77`). The A1 table classes `airflow` as job code, so this
    is a platform-to-job edge too, and B1 step 3 must cut it (A2's search treated
    `airflow` as a platform package and so did not report it).
- **Client tools → job classes.** The client tools that B1 keeps in the runtime
  (`cli`, `ui`, `test`) also import job code, and so do the two `io.flowtree` client
  classes B1 step 3 moves to the agents module:
  - `cli/FlowTreeCliCommands.java:32` and `cli/FlowTreeCliServer.java:26` import
    `io.flowtree.python.JythonJob` (the CLI's Jython interpreter, `enableJython`);
  - `test/SubmitJobMain.java:20` imports `jobs.ExternalProcessJob`;
  - `CodingAgentClient.java:19` imports `jobs.CodingAgentJob` and `Manager.java:19`
    imports `jobs.ExternalProcessJob`.
  The CLI edge is the only reason the runtime needs `ar-flowtree-python` in its main
  code, so B1 step 3 cannot drop that dependency without deciding what happens to it.
- **Javadoc-only links from platform classes to job and controller classes:**
  `node/ColimaNode.java:25` (`{@link io.flowtree.jobs.CodingAgentJobWorker}`),
  `fs/OutputServer.java:78` (`{@link io.flowtree.jobs.CodingAgentJobOutput}`),
  `io/flowtree/package-info.java:42` (describes `io.flowtree.jobs` as built-in) and
  `node/JobCustody.java:53` (`@see io.flowtree.controller.LostJobRecovery`). They do not
  affect compilation, but once the target classes leave the module the links no longer
  resolve, and the javadoc build reports them.
- **Job → controller packages**, which block a controller module that the jobs do not
  depend on:
  - `jobs/BranchPullRequests` and `jobs/PullRequestDetector` use `github.PullRequest`,
    and `BranchPullRequests` also uses `github.ReviewThread`;
  - `jobs/ConversationCatchUp` uses `workstream.WorkstreamMailbox`;
  - `jobs/CodingAgentJobFactory.java:27` imports `workstream.Workstream`, for javadoc only.
- **Controller → platform** is the allowed direction, and these edges remain:
  - `controller/FlowTreeController.java:600-610` embeds a platform `Server` with
    `nodes.initial=0`;
  - `api/DelayedJobQueue.java:77,84` and `slack/SlackListener.java:730` submit with
    `server.addTask(factory)`;
  - `api/AgentsQueryHandler.java:81` and `api/FlowTreeApiEndpoint.java:1063` read the
    embedded Server's peers;
  - `controller/CompletionListenerFanoutWiring.java:108` and `controller/LostJobRecovery.java:124`
    read `JobCustody` over the embedded `NodeGroup`.

So, on master, the controller is a consumer of the platform: it embeds a Server, submits
into it, and inspects it in process. The fleet's workers are ordinary Servers that connect
to that Server as a peer.

## A2. Every dependency of the platform on the controller, on master

### How I searched

1. **Type references.** I searched every import in the platform packages for
   `io.flowtree.{controller,api,slack,workstream,submission,tracker,github,channel,jobs}`.
   The platform packages are `io.flowtree` (Server*), `node`, `msg`, `behavior`, `fs`,
   `www`, `scheduler`, `ui`, `cli`, `aws`, `airflow` and `test`. (This search counted
   `airflow` as platform, while A1 classes it as job code; under A1's classification the
   `ServerLauncher` → `AirflowJobFactory` reference is a further platform-to-job edge,
   now listed in A1.)
   I also ran the simple-name resolution of A1, which catches same-package and
   fully-qualified references.
   Result: no controller edges; only job edges. The audit as first written reported
   only the `node` edges. A later review found the client-tool edges now listed in A1
   (`test/SubmitJobMain` → `jobs.ExternalProcessJob`, and `cli` → `python.JythonJob`,
   which this search could not find because `io.flowtree.python` was not in its package
   list).
2. **HTTP calls.** I searched all six modules for `HttpURLConnection`, `java.net.http`,
   `HttpClient` and `openConnection(`. The only matches are in controller packages
   (`channel`, `controller`, `github`, `tracker`), in job classes (`jobs/*`,
   `agents/OpencodeRunner`, `agents/OpenRouterPricing`) and nowhere else. No platform
   class makes an HTTP call to a controller. `Server.java:244` and `:559` open `new URL(...).openStream()`
   for distributed resources named by URI, as do `fs/DistributedResource` (its URL
   fallback load), `node/Client.main` and `cli/FlowTreeCliServer.main` (their properties
   files). The AWS SDK clients in
   `Server` and `aws/*` also talk HTTP. None of these is a controller endpoint.
3. **Endpoint paths and identifiers.** Searching the platform packages for `/api/`,
   `7780`, `workstream`, `JobStats` and `controller` (case-insensitive) found the
   javadoc and comment mentions listed under P1-P7 below, and no code.
4. **Environment and configuration.** I searched for `getenv(`, `FLOWTREE_*`,
   `AR_CONTROLLER_URL`, `AR_WORKSTREAM*` in the platform packages, and for the same names
   and "controller" in `flowtree/runtime/conf`, `bin` and `agent`. Results under P1 and P2.
5. **Status sent to a controller and state read from its store.** I traced every
   construction of `Message.ServerStatus` and every reader of `NodeStatusReport`,
   `NodeProxy.getStatus()`, `RelayHandOffs` and `Node.hasJob`/`appendHeldTaskIds`. I also
   searched the platform packages for `JobStatsStore` and for any read of controller
   state; there is none.

### Findings

"No controller" behaviour is established by the runs in A4 unless the row says otherwise.

| # | Where | What it does | Introduced | With no controller |
|---|---|---|---|---|
| **P1** | `node/NodeGroupServerRegistry.java:160-167` reads `FLOWTREE_ROOT_HOST` / `FLOWTREE_ROOT_PORT` and opens a persistent, reconnecting peer connection to that host. `node/NodeGroupNodeConfig.java:303-327` defines `flowtree.offline` to suppress it, documented as protecting tests from "the live controller". `NodeGroupServerRegistry.java:151` says "production controller". | A generic "root peer". The fleet sets it to the controller's Server port, so in the fleet every worker's only peer is the controller's Server. | The variable is older than the controller: it is present in the migration of FlowTree into this repository (2025-12-30). The controller arrived on 2026-02-16 (pull request #135). `flowtree.offline` arrived on 2026-04-19 (#197). | **Unaffected.** A4 scenarios 1-3 ran with the variable unset. Note: a Server constructed in a process whose environment sets the variable connects to that host whether or not the program intended it. Seen from a test or an embedding application, that is an **ambient configuration hazard**, not a dependency. |
| **P2** | `node/WorkerProcessNode.java:94-99` `FORWARDED_ENV` forwards `FLOWTREE_ROOT_HOST/PORT` (javadoc `:86-93`: "The controller's address resolves the job's workstream and tool URLs"), `CLAUDE_CODE_OAUTH_TOKEN`, `ANTHROPIC_API_KEY`, `GIT_USER_*`, `OPENCODE_*` and `AR_CONSULTANT_LLAMACPP_URL` into every worker process. `DockerNode.java:46` requires "the controller's address must be reachable" from the container. | Coding-agent and controller knowledge hard-coded into a platform Node kind. | #1138 (2026-11-28, `DockerNode`); extended by #1237 (2026-12-17, `WorkerProcessNode`/`AccountNode`). | **Unaffected:** each variable is forwarded only when set. I ran `AccountNodeTest` and `DockerNodeTest`, which use stub launchers: 130 of 131 tests passed in the run below. The failure is `DockerNodeTest.eachJobGetsAnIsolatedTranscriptDirectory`. It asserts no read-only mounts, and the session environment sets `SSH_KEY_DIR`, which `DockerNode` mounts. The test is sensitive to the host environment; this has nothing to do with the controller. It is recorded here and not fixed, because FlowTree is halted. |
| **P3** | `node/WorkerProcessNode.java:20-21`, `node/DockerNode.java:20,165,186` → `jobs.CodingAgentJobWorker`, `jobs.ContainerWorkerResult` | The platform's worker-process protocol lives in the coding-agent job package, which transitively references `GitManagedJob` and `CodingAgentJobOutput`. | #1138 (2026-11-28) | **Unaffected** at run time; it is a compile-time coupling of platform to job code, which blocks the module split. |
| **P4** | `node/NodeStatusReport.java` (javadoc `:29-38`: "so the controller can tell a submitter… renders it from `GET /api/agents`"). Built in `Server.java:1020-1031` (`getStatusMessage`: busy flag, labels, free/total slots, **task ids of every held job**). Parsed in `node/NodeGroupMessageHandler.java:249-285` into `NodeProxy.setStatus`. Stored at `msg/NodeProxy.java:351,970-989`; rendered by `describeStatus` `:998` and `toJson` `:1017`, whose callers are `JobCustody` and `api/AgentsQueryHandler.java:84`. | The platform's peer-status payload carries fields that only controller code reads; no platform routing code reads `getStatus()`, `canRun`, `hasFreeSlot` or `heldJobs`. | busy/labels: #1081 (2026-11-27). Slots and held ids: #1451 (2026-12-22). | **Unaffected.** The status is sent to every peer, not to a controller, and a receiver that ignores it loses nothing. **Separate platform defect:** the only sender is `msg/NodeProxy.java:1194-1225`. It fires after every 40 received messages, and only when `Client.getCurrentClient()` is non-null (`:1207-1209`). A headless Server (`ServerLauncher`, the fleet's host Servers, the controller's embedded Server) never sets a `Client`. In A4 scenario 1, after about 60 seconds every peer status on every Server still read `labels=? busy=? slots=? jobs=? (never reported)`, `activity=0.0`. The run shows only the symptom over that window; that the `Client` check is the cause is established by reading. |
| **P5** | `node/JobCustody.java` (whole class; `Place.CONTROLLER_QUEUE` `:66-67`; "still queued on the controller" `:136-137`, `:175-176`). Supported by `node/RelayHandOffs.java` (written by the relay at `node/Node.java:1020`, held at `node/NodeGroup.java:134`, exposed `:1093`), `Node.hasJob` `node/Node.java:1119`, `NodeGroup.holdsJob` `:1047`, `appendHeldTaskIds` (`Node.java:1135`, `NodeGroup.java:1064`), `NodeGroup.getFreeSlotCount` `:1080`. | The controller's lost-job custody logic, placed in the platform package. Its only main callers are `controller/LostJobRecovery.java` and `controller/CompletionListenerFanoutWiring.java:108`. `hasJob`/`holdsJob` have no main callers at all. | `hasJob`: #846 (2026-11-06). `JobCustody`, `RelayHandOffs`, held ids, slots: #1451 (2026-12-22). | **Unaffected** (A4): the relay records hand-offs whether or not anyone reads them. The ledger is bounded at 4096 entries (`RelayHandOffs.DEFAULT_CAPACITY`). |
| **P6** | `node/Node.java:1536-1542`, the worker relay guard `js > minJobs && (working \|\| js > 1)`, commented "This prevents eager relay-back to the controller by idle workers". | A platform behaviour justified by the fleet's star topology. The behaviour itself is general: an idle worker should run what it was given rather than bounce it. | Commit "Fix dependent repo branch switching and worker node relay loop" (2026-04-06), which reached master through #188. | **Unaffected:** the guard reads only local state. Its interaction with the load-blind relay is part of A6. |
| **P7** | Comments and javadoc that describe platform classes in controller terms: `node/NodeGroup.java:53` ("When an agent connects to the controller"), `:1057-1058`; `node/Node.java:1113`; `node/AutomaticLabel.java:175`; `node/RelayHandOffs.java:34`; `node/NodeGroupNodeConfig.java:312`. | Documentation only. | Various | No behaviour. These are the textual seed of the misunderstanding; see B3. |

Items searched for and **not found on master**:
- a platform class that waits for, polls or branches on a controller;
- a platform HTTP call to a controller;
- a controller token in platform configuration;
- a platform read of `JobStatsStore` or any other controller store;
- a controller concept in the base `Job` interface.

What I could not determine:
- Classes loaded only by name (`Class.forName`, codec class names in wire data) could
  hide further edges; the A1 graph covers only compiled references.
- I searched the deployment scripts textually (`conf/agent.properties:2`,
  `bin/start-agent.sh:5-10,28`, `agent/linux/run.sh:14-19,61,110`,
  `agent/entrypoint.sh:15-16`). They configure the fleet's host Servers to connect to the
  controller; they are fleet deployment, not platform code, and I did not run them.

### Run used as evidence in this section

`mcp__ar-test-runner__start_test_run`, module `flowtree/runtime`, classes
`NodeRelaySimulationTest`, `NodeLabelRoutingTest`, `AccountNodeTest`, `DockerNodeTest`,
`NodeStatusReportTest`.
- Result: 131 tests run, 130 passed, 1 failed (the environment-sensitive
  `DockerNodeTest` case under P2).
- `NodeRelaySimulationTest` passes. It runs multi-Server relay scenarios in one JVM with
  no `FlowTreeController`; its base class names the hub Server "controller" although the
  hub is a plain `Server` (`flowtree/runtime/src/test/java/io/flowtree/test/NodeRelaySimulationBase.java:137-188`).

## A3. Open pull requests that change FlowTree

Method:
- `github_list_open_prs` returns at most 30 pull requests, so I did not rely on it.
- I listed every `origin` branch not merged into master (52 branches) and looked up each
  with `github_pr_find`.
- I diffed every open pull request with `git diff origin/master...origin/<head>` and kept
  those that touch `flowtree/`.
- For each, I grepped the added lines in `node/`, `msg/`, `Server*`, `flowtree/api`,
  `flowtree/base`, `flowtree/agents` and `jobs/` for controller imports, `/api/` paths,
  controller URLs and HTTP clients.

Limits:
- An open pull request whose head branch was deleted would not be found this way.
- Draft state, and the author and creation date of the pull requests found only through
  `github_pr_find`, could not be read with the tools available.

| PR | Title | What it changes in FlowTree | Platform → controller |
|---|---|---|---|
| #1503 | Align unknown queue-wait boundary with the overlap rule | `QueueWaitStats`, `WindowStatsAggregator` (controller statistics) | None |
| #1488 | Close guard holes: volume spellings, Include globs, forged reply marker | `github/ReviewThread`, `jobs/BranchPullRequests`, test fakes | None |
| #1484 | Defer merge archive offer while a branch PR is open; share predicates | `workstream/WorkstreamLifecycle` (new), `api/MergeArchiveOffer`, `GitHubWebhookHandler`, `RepositoryBinding`, `jobs/PullRequestDetector` | None |
| #1478 | Refuse a second job on a branch atomically in the controller | `BranchSubmissionGate`, `InFlightJobQueries`, `JobStateUnavailableException`, `PermissionBypassPolicy` (controller) | None |
| **#1466** | **Dispatch waiting jobs first-come to free workers, safely** | 35 FlowTree files; see below | **Yes** |
| #1457 | Route every companion-branch submission through its owning workstream | `CompanionDispatch`, `WorkstreamRegistrationHandler`, `NotifierRegistry` (controller) | None |
| #1456 | Give API handlers request collaborators; shrink FlowTreeApiEndpoint | API handler refactor, `submission/PhaseSwitchOverrides` | None |
| #1452 | Gate workstream registration on controller-held facts | per-branch queue held on the controller (`BranchQueue`, `BranchQueueStore`, `QueuedJob`), `RegistrationGate`, `RegistrationLedger`, `SplitAudit`; `jobs/McpConfigBuilder` | None |
| #1445 | Allow pom.xml dependency/module changes only on structure/ branches | `base/JsonFieldExtractor`, `jobs/FileStagingConfig`, `MavenDependencyProtectionRule`, `submission/JobOptionOverrides`. Outside FlowTree it rewrites the root `CLAUDE.md` module and dependency rules and adds a pom-structure lock (B1 step 2) | None |
| #1444 | Hold owner-only BLOCKED verdicts, label them, act on already-done | controller remediation (`OwnerActionHold`, `PullRequestStateCache`); jobs: `BlockReport`, `CodingAgentJobEvent`, `GitCommitHandler`, `GitRepositorySetup`, `GitManagedJob.publishesBaseSync()` | None. It extends events that coding-agent jobs already send to the controller; a job doing so is allowed. |
| #1437 | Never run two goal-decomposition jobs at once for one tracker project | `InFlightSubmissionGuard` (controller) | None |
| #1386 | Bind every MCP tool's arguments to its published schema | `jobs/McpConfigBuilder` | None |
| #1334 | Replace the vendor-promotion log with an interest-conflict incident store | `base/FtignoreMatcher`, `jobs/JobCompletionEvent`, `McpConfigBuilder` | None |

All twelve "None" rows add code to `ar-flowtree-runtime`, the module the platform also
lives in. The direction is allowed, but each adds to what the split must move.

A later review rechecked this table. None of the pull requests opened after the audit
(#1505 to #1511) changes anything under `flowtree/`. The head of #1466 was unchanged:
the same 11 commits and the same diff size, with its last commit dated before the audit.
Pull requests older than #1465 were not rechecked, so whether each is still open must be
confirmed before B4 is acted on. A further recheck found #1445 still open, and found that
#1512 and #1513, opened later, change nothing under `flowtree/`.

### #1466 in detail

Head `ci/fleet-deploy-agent-runner`, base master: 11 commits, 54 files, +3932/−398.

The only owner review is on `flowtree/api/src/main/java/io/flowtree/job/Job.java:161`:
"For many jobs, this makes no sense. you must remove it, and include it only where it
does make sense". The thread is unresolved. Every Copilot review was "unable to review".

**The protocol it builds** (file:line in the pull request's head):

1. A worker Node dequeues a job. It sets `working = true` and calls `claimStart`
   before running it (`node/Node.java:394-399`).
2. `node/StartClaim.java` (new) sends `POST {controller}/api/jobs/{jobId}/claim` with the
   worker's id (`hostname/pid/nodeName`) and decides from the answer:
   - It uses `HttpURLConnection` (`:112`) with paths `JOBS_PATH="/api/jobs/"` (`:64`) and
     `ROUTE_SUFFIX="/claim"` (`:67`).
   - The controller base URL comes from the new `Job.getWorkstreamUrl()`, passed through
     `jobs.WorkspaceResolver` (import at `:21`), which reads `FLOWTREE_ROOT_HOST`.
   - 200 grants the start; 409 refuses it, and the worker drops the job.
   - 404 is treated as granted (a controller from before claims existed).
   - Anything else, or no answer, means the worker sleeps 15 s
     (`RETRY_INTERVAL_MILLIS`, `:70`) and asks again. There is no limit, and the worker
     holds its slot the whole time.
3. On the controller, `JobStartDecisions.claimStart` performs a SQL `MERGE` that moves the
   row from SUBMITTED to STARTED once.
4. `NodeGroup.publishStatus()` sends `ServerStatus` to every connected Server every 30 s
   and whenever a Node starts or stops a job, with a new `claims:true` field
   (`NodeStatusReport.CLAIMS_KEY`).
5. The controller's relay offers the earliest queued job that some peer can start now
   (`node/RelayDispatch.java`). Re-offers go only to peers that report `claims:true`.
6. `LostJobRecovery` re-offers pending jobs after 2 minutes, resubmitting the factory
   saved by `PendingJobRecovery`. Its scan interval drops from 5 minutes to 1.
7. New controller endpoints: `POST /api/jobs/{id}/claim`, `POST /api/jobs/{id}/withdraw`
   and `GET /api/dispatch` (`api/JobDispatchHandler.java`). New manager tools:
   `dispatch_view` and `workstream_withdraw_job`.

**Classification of each piece:**

| Piece | Class |
|---|---|
| `node/StartClaim.java`; `Node.claimStart` and the worker-loop gate; `Job.getWorkstreamUrl()` in the base interface; `NodeStatusReport.CLAIMS_KEY` and `claimsStarts`; the `claims:true` value in `NodeGroup.getStatusMessage()`; the re-offer filter `reoffer && !status.isClaimingStarts()` in `RelayDispatch` (`:98`); `NodeStartClaimTest` (which runs a fake controller HTTP server); the "Start claims" section added to `node-relay.md` | **Platform depends on controller — must go** |
| `NodeJobQueue`, `NodePeers` (thread-safe queue and peer set); `Node.getLoad()` and least-load `findNodeForJob`; `Node.acceptJob` (an arriving job is placed by the group); `RelayDispatch`'s rule of offering the earliest job to a peer that can start it now and never pushing to a busy peer; `RelayHandOffs` acknowledgement and per-peer free-slot accounting; `NodeGroup.publishStatus()` on a timer and on start/stop (replacing the `Client`-singleton send, which fixes the P4 defect); local `NodeGroup.withdraw(taskId)`; `Server.getStatusMessage()` delegating to the group | **Platform-general, no controller in it — worth keeping**, once the controller wording and the claims flag are removed |
| `api/JobDispatchHandler` withdraw and dispatch view; `JobStartDecisions.cancelIf`/withdraw; the 15-minute free-worker escalation; manager tools | **Controller-side**: fine in the controller module |
| `JobCustody` additions (`offeredAt`, `claimed`, `isReofferable`, `appendTo(ObjectNode)`); `LostJobRecovery` re-offer; the claim endpoint and `JobStartDecisions.claimStart` | Controller-side in location. Re-offering is safe only because of the platform claim, so as built it stands or falls with the claim. If the claim moves into the job (B2 item M8), these can stay on the controller unchanged in meaning. `JobDispatchHandler` and `JobStatsStore` import `node.StartClaim` and must stop doing so. |

## A4. Does the platform work without a controller today?

**Yes.** All three scenarios below ran on master with no controller process anywhere.

Each JVM was started with `env -i PATH=/usr/bin:/bin HOME=<scratch>`. This environment
has no `FLOWTREE_ROOT_HOST` or `FLOWTREE_*` variable, no `AR_*` variable and no
credentials. The session's own environment does set `FLOWTREE_ROOT_HOST`, so without
`env -i` a Server would have connected to the live controller (P1).

The harness was compiled against `flowtree/runtime/target/classes` and the module's
dependency class path (`mvn dependency:build-classpath`). It lives in the git-ignored
`flowtree/runtime/target/ftexp/`. Its full source is in the appendix; nothing was added to
the repository for it.

The job (`ExpJob`) sleeps, then writes `<id>.done` into a marker directory, naming the
executing process (`pid@host`) and Server. This makes "executed on another Server" and
"completed" observable from outside.

**Scenario 1: relay across Servers.**
- Setup:
  - S1 listens on port 17801. It has one worker Node labelled `site=a` and no peers
    configured.
  - S2 (port 17802) and S3 (port 17803) each have one worker labelled `site=b` and
    `servers.0` pointing at S1.
  - Ten seconds after start, S1 adds a factory of 4 jobs, each sleeping 3 s and requiring
    `site=b`.
- Result:
  - S1's relay Node logged "Relaying job S1-job0…S1-job3 to peer".
  - S2 executed job0, job1 and job2; S3 executed job3. All four `.done` files appeared,
    written by the S2 and S3 processes, which were different PIDs from S1.
  - A repeat run gave a 2/2 split.
- So submission, relay, execution on another Server and observable completion all work
  with no controller.

**Scenario 2: busy workers.** Same topology on ports 17811-17813, with 8 jobs of 4 s each.
- S2 ran 7 jobs, S3 ran 1. Timeline, with S3's PID 2083712 and S2's 2083711:
  - S3 finished its only job, job1, at `…346812`, then sat idle until the end.
  - S2 ran its 7 jobs back to back until `…366822`.
  - Makespan from the first start: about 34 s. Two workers could have done it in about 16 s.
- S2's busy Node relayed one job (job4) back to S1, and S1's relay Node sent it straight
  back to S2, which was still busy.
- This is the dispatch defect of A6, reproduced with no controller.

**Scenario 3: an embedded Node.**
- A plain Java `main` constructs `new NodeGroup(properties, factory)`:
  - properties: only `nodes.initial=2` and `group.thread.sleep=200`;
  - no `Server`, no socket, no peers, no environment.
- 3a: the jobs come from the group's default factory.
  - The first job completed about 51 s after start and the second about 50 s later.
  - The third had not started when the 150 s window ended.
- 3b: the jobs are added with `NodeGroup.addTask`. All three completed, the first after
  about 51 s and the rest 5 s apart, 61 s in total.
- So an embedded Node works with no controller configuration at all.
- It is slow to start, for a platform reason, not a controller one:
  - `Node.setSleep` clamps to `minSleep = 5000` ms (`node/Node.java:123,1240-1243`).
  - `NodeGroup.run` sleeps ten times that when it has no servers and no tasks
    (`node/NodeGroup.java:1300-1306`).
  - The default factory is polled once per group iteration (`:1387-1407`, with
    `jobsPerTask = 1`).
  - An embedding application therefore waits about 50 s for its first job, and a
    default-factory-only group runs one job per about 50 s. This is a platform defect to
    fix for embedding consumers.

**What was not run:**
- Servers on separate machines.
- The fleet's own host-Server scripts.
- `DockerNode` or `AccountNode` with a real container or account; only their unit tests
  with stub launchers ran.

I added no defect-documenting test. The A6 defect is probabilistic, so a deterministic
reproduction needs the relay's randomness controlled. The appendix harness reproduces it
reliably at this scale, and B3 makes it a test in the no-controller suite.

## A5. What the coding-agent fleet needs from the controller

Rule applied: only specific Job implementations talk to the controller. The controller
may use the platform (it embeds a Server); the platform may not use the controller.

| Behaviour | Where it lives now | Who should own it |
|---|---|---|
| Accepting a submission and queueing it | Controller: `FlowTreeApiEndpoint`, `DelayedJobQueue.java:77,84` → `server.addTask` on its embedded Server; `SlackListener.java:730` | Controller (unchanged). The platform API `Server.addTask` is general. |
| Recording that a job **started** | Job: `GitManagedJob.run` starts `HarnessHeartbeatSender` (`GitManagedJob.java:450-456`), which posts to `/api/jobs/{id}/heartbeat`; the controller promotes SUBMITTED to STARTED on the first heartbeat (`JobStatsStore.recordHeartbeat` → `promoteToStarted`, `controller/JobStatsStore.java:702-707, 648`) | `GitManagedJob` (existing). Already compliant. |
| Reporting **completion and cost** | Job: `GitManagedJob.fireJobCompleted` → `postStatusEvent` (`GitManagedJob.java:585-598, 1314-1323`), with the event built by `CodingAgentJob.createEvent` (`CodingAgentJob.java:1433`) | `GitManagedJob`/`CodingAgentJob` (existing). Already compliant. |
| **Exactly one start** of a job that may have been offered twice | On master, no one: the platform never duplicates a job, because relay moves custody and does not copy it. Only a controller re-submission can create a second copy, and on master the controller does not re-submit; it escalates (`LostJobRecovery`, javadoc "Why it escalates rather than re-dispatches"). #1466 puts the claim in `Node`. | **`CodingAgentJob` (new step at the start of `run()`), not the Node.** A job that the controller may re-offer asks the controller, as its first act on the worker, whether it is still the live attempt. If refused, it ends as a no-op. If the controller is unreachable, what to do is the job's policy (proceed, or fail fast and be re-offered), not a platform wait. The platform still sees an ordinary job that ran briefly. |
| **Custody**: where a job is | `node/JobCustody` (controller logic, platform package), reading the controller's embedded `NodeGroup` in process, the `RelayHandOffs` ledger and peers' `NodeStatusReport` held ids | `JobCustody` moves to the controller module. The platform keeps only general introspection that any consumer could use: which jobs a group holds, its free slots, the hand-off ledger. Whether peers should advertise held task ids at all is B5 question 2. |
| **Deciding which worker gets a job** | Platform: `NodeGroup.routeJob`/`findNodeForJob` (`node/NodeGroup.java:1373-1377`, `node/NodeGroupMetrics.java:249-271`) and the relay loop (`node/Node.java:1490-1569`, `getRandomPeer` `:1183`). The controller influences it only through the job's required labels. | **Platform**, for every consumer, with no controller in it (A6). The controller's Server is simply the hub peer where its jobs enter. |
| Knowing **workers' load** | Nobody, in practice: the peer status send never fires from headless Servers (P4) | **Platform**: peer status gossip sent by `NodeGroup` on start/stop and on a timer. The controller may read its embedded Server's `NodeProxy` statuses in process (allowed direction). |
| Detecting a **lost job** (accepted, never started) | Controller: `LostJobRecovery`, from a SUBMITTED row with no heartbeat plus `JobCustody` | Controller. A job that never runs cannot report anything, so this must stay entirely on the controller's side, as a reading of its own store and of its own embedded Server. The platform contributes only general guarantees: hand-off acknowledgement (a relay keeps custody until the receiver accepts), and a peer that disconnects returning nothing silently. |
| Detecting a **stuck job** (started, then silent) | Controller `StuckJobScanner` over the job's heartbeats | Controller, fed by the job's heartbeat (existing). |
| **Withdrawing** a job | Platform: `Message.Kill` / `Node.sendKill` / `NodeGroup.sendKill` (general, by task id). Master has no controller withdraw endpoint; #1466 adds one. | The controller calls its embedded Server's general kill or withdraw. A queued job that has not started is removed by the platform's general mechanism. A running coding-agent job is cancelled by the platform kill; `WorkerProcessNode.sendKill` already reaches worker processes. |
| The controller's **address and agent credentials** on workers | Platform: `WorkerProcessNode.FORWARDED_ENV` (P2) | The job, or the host's Node configuration. The job already carries its controller URL (`workstreamUrl`). A Node kind should forward the environment it is configured to forward (for example `nodes.N.env.forward=…` set by the fleet's host configuration), not a coding-agent list compiled into the platform. |
| Pushed MCP tools, workspace resolution, the GitHub proxy, conversation catch-up | Jobs: `ManagedToolsDownloader`, `WorkspaceResolver`, `ControllerGitHubProxy`, `ConversationCatchUp` | Jobs (existing). Already compliant. They read `FLOWTREE_ROOT_HOST` to find the controller's HTTP host; that is the job's business, but a job-specific variable would stop overloading the platform's root-peer variable (B5 question 4). |

**What is general and what is controller-specific, for the hard cases:**
- **General (platform):**
  - a relay hand-off that is acknowledged and refusable;
  - peers that know each other's free capacity;
  - a busy Node that can give a waiting job back to an idle peer;
  - withdrawal by task id;
  - a Node that reports which jobs it holds, if the owner wants that (B5 question 2).
  Every consumer, including a desktop application embedding a Node, benefits from these.
- **Controller-specific:**
  - "this job was accepted by me and is lost";
  - "this job may be re-offered";
  - "only one attempt may start";
  - statistics, Slack threads, remediation.
  These live in the controller module or in `CodingAgentJob`. Things that must happen
  before a job runs (dispatch, custody, loss detection) are either general platform
  mechanics with no controller in them, or controller reasoning over its own embedded
  Server's state. They are never platform calls out to a controller.

## A6. The dispatch problem, within the rule

**What the platform's relay does today when a Node is busy, with no controller:**

1. A receiving Connection always queues the job on its local Node
   (`msg/Connection.java:293-317`). There is no capacity check and no refusal, unless
   the receiving Node is a relay Node, which forwards to its parent group.
2. The sending relay picks a peer by `getRandomPeer()`, which is uniform at random
   unless `weightPeers` is set (`node/Node.java:120,1183-1231`, default `false`). Even
   with weighting, it weighs by the peer's reported activity rating, which headless
   Servers never report (P4). Nothing knows whether the peer is busy.
3. A busy worker re-relays its backlog only with probability `r` per activity iteration
   (`r` computed at `node/Node.java:1516-1531`, drawn at `:1543`), and only when
   `js > minJobs && (working || js > 1)` (`:1541-1542`). The activity sleep grows with
   load, so a busy worker iterates rarely. The `else if (js > this.maxJobs)` branch meant
   to double `r` for a long queue (`:1527-1528`) is unreachable unless `minJobs` exceeds
   `maxJobs`, because the `js > this.minJobs` test before it already matched.
4. When it does re-relay, it sends to a random peer. In the fleet's star topology that
   peer is the hub, whose relay may send the job straight back (A4 scenario 2).
5. Once handed off, a job is never offered elsewhere unless that random re-relay happens.

**Is that a platform defect in its own right? Yes.** It needs no controller to appear,
and it hurts every consumer: A4 scenario 2 took about twice the necessary time with an
idle worker available. The embedded-start latency of A4 scenario 3 is a second, separate
platform defect.

**A platform-level fix with no controller in it:**

1. **Status that is actually sent.** `NodeGroup` publishes its status (busy, labels,
   free/total slots) to every connected Server on start/stop of any Node and on a
   timer, with no dependency on `Client`. (#1466's `publishStatus` minus the `claims`
   flag.)
2. **Offer, not push.** A relay offers a job only to a peer whose latest report shows a
   free slot whose labels satisfy the job. With no reports, it keeps today's behaviour,
   so old peers still work. (#1466's `RelayDispatch` minus the claims filter.)
3. **Acknowledged, refusable hand-off.** The receiver accepts or declines; on decline or
   silence the sender keeps custody and the job goes back to the head of its queue
   (extending `relayJobToPeer`'s requeue-on-failure, `node/Node.java:997-1024`, to a
   decline). This keeps "a relay moves custody, never copies it", so the platform never
   creates two runs of one job.
4. **Give back or steal.** A worker whose Node is busy and whose queue holds a job not yet
   started offers it back to peers with a free slot. An idle Node may also ask its peers
   for work. Either way custody moves by the same acknowledged hand-off.
5. **Placement on arrival.** A job arriving at a Server is placed by the group on its
   least-loaded capable Node (#1466's `acceptJob` and least-load placement). Part of this
   exists on master: jobs a group takes from its own factory go through
   `NodeGroup.routeJob`, whose `findNodeForJob` already picks the capable Node with the
   lowest activity rating. What is missing is the network path: `Connection` queues a
   received job on its own Node and bypasses the group (item 1 above). There are two
   exceptions today: on a Node labelled `role=relay`, `Connection.recievedMessage` hands the
   job to its group, and a `Job` message addressed to the group itself (receiver `-1`) is
   routed by `NodeGroupMessageHandler.recievedMessage` through
   `NodeGroup.routeJobFromHandler` to `routeJob`. Neither covers relay traffic:
   `Connection.sendJob` addresses the message to the specific remote Node
   (`m.send(this.id)`), so a relayed job lands on that Node, not on its group.
6. **Embedding latency.** A group with no servers wakes on `addJob`/`addTask` instead of
   sleeping `10 × minSleep`, and the default factory is polled without the isolated-group
   multiplier.

With these, the fleet's problem disappears without the controller being involved: the
controller's embedded Server is the hub, and its relay offers each job only to a worker
that reports a free slot. The one thing the platform will not provide is "re-offer a job
whose custody is uncertain", because that requires an exactly-once start. That case is the
controller's, solved by the claim inside `CodingAgentJob` (A5).

---

# PART B — THE PLAN (for approval; not implemented by this job)

## B1. The module split

### Target

| Module | Path | Contents | Depends on |
|---|---|---|---|
| `ar-flowtree-runtime` (platform) | `flowtree/runtime` | `io.flowtree` (`Server*`), `msg`, `node` (minus `JobCustody`), `fs`, `behavior`, `scheduler`, `www`, `aws`, the platform worker-process protocol (today's `CodingAgentJobWorker`/`ContainerWorkerResult`, generalised, moved to `io.flowtree.node`), and `cli`/`ui`/`test` client tools over the platform, once their job imports are resolved (B1 step 3) | `ar-flowtreeapi`, `ar-flowtree-base`, `ar-graphpersist`, `ar-utils-http`, third-party (no Slack SDK, no YAML) |
| `ar-flowtree-agents` (jobs) | `flowtree/agents` (existing) | What it holds today (`AgentRunner` and related classes), plus `io.flowtree.jobs` (coding-agent jobs, enforcement rules, codecs, events), `io.flowtree.git`, the job-visible records now in `github`/`workstream` (`PullRequest`, `ReviewThread`, the mailbox message record), `CodingAgentClient`, `Manager`, `airflow`. `ar-flowtree-python` stays a separate job module. | `ar-flowtree-runtime`, `ar-flowtree-base`, `ar-flowtreeapi` |
| **`ar-flowtree-controller` (new)** | `flowtree/controller` | `io.flowtree.controller`, `api`, `slack`, `workstream`, `channel`, `submission`, `tracker`, `github`, `JobCustody`, and the 7 controller classes now in `io.flowtree.jobs`. Also the controller's deploy assets (`flowtree/runtime/controller/` Dockerfile, compose and `grafana/`, `flowtree/runtime/bin/start-controller.sh`), in step 2 or later (B5 question 13). | `ar-flowtree-runtime`, `ar-flowtree-agents` (it builds coding-agent job factories), Slack SDK, `jackson-dataformat-yaml` |

Dependency direction afterwards: `runtime ← agents ← controller`, with `runtime ← controller`
directly as well. The runtime depends on neither. A deployment with no controller (an
embedding application, a non-agent cluster) uses `ar-flowtree-runtime` alone. A fleet
worker host uses runtime + agents. Only the controller host uses
`ar-flowtree-controller`.

Only one new module is created; the jobs go into the existing `ar-flowtree-agents`,
reversing today's `runtime → agents` edge. If the owner prefers a separate
`ar-flowtree-jobs`, that is B5 question 1.

### Order of moves, each step building and testing green

0. **Barriers first, as a ratchet** (B3 items 1 and 2). At step 0 the runtime still
   depends on `ar-flowtree-agents` and `ar-flowtree-python`, and still contains the
   controller and job packages, so each barrier starts with an explicit allowlist that
   records exactly today's state and is green on the step-0 tree:
   - **Item 1 (dependency ban), initial allowlist:** `ar-flowtree-agents` and
     `ar-flowtree-python` (both declared in `flowtree/runtime/pom.xml` today), the Slack
     SDK, `bolt-socket-mode` and `jackson-dataformat-yaml`. `ar-flowtree-controller` is
     banned from the start, since it does not exist yet. The allowlisted artifacts leave
     the allowlist at the step that removes them from the runtime: Slack, Bolt and YAML
     at step 2, agents and python at step 3.
   - **Item 2 (reference ban), initial scope:** the *source* classes checked are the
     platform packages only: `io.flowtree` (`Server*` classes), `msg`, `node`, `fs`,
     `behavior`, `scheduler`, `www` and `aws`. The initial allowlist of *edges* is the
     platform-to-job edges of A1/P3 (`WorkerProcessNode` and `DockerNode` →
     `CodingAgentJobWorker`, `ContainerWorkerResult`; `ServerLauncher` →
     `airflow.AirflowJobFactory`) and `node.JobCustody` as a source class. Those entries
     leave at steps 1c, 3 and 1a respectively. The client-tool packages (`cli`,
     `ui`, `test`, plus `CodingAgentClient` and `Manager` in `io.flowtree`) are out of
     scope until step 3 moves or cleans them. After step 3 the scope widens to every
     class in the module, with no allowlist left.
   - The allowlists live in the barrier itself (the enforcer configuration and a
     constant in the test). A step may delete entries but never add one; a pull request
     that adds an entry is the review signal B3 item 5 names.
   With that, every later step only removes entries, and nothing new lands while the
   work proceeds.
1. **Package moves inside `ar-flowtree-runtime`; no module change.** Each is a pure
   move-and-update-imports step.
   - (a) `node.JobCustody` → `io.flowtree.controller`.
   - (b) The seven controller classes in `io.flowtree.jobs` → `io.flowtree.controller`
     (or `api`, matching their callers).
   - (c) `CodingAgentJobWorker` and `ContainerWorkerResult` → `io.flowtree.node`, as a
     generic worker-process protocol. The `GitManagedJob.WORKING_DIRECTORY_PROPERTY`
     reference becomes a platform-owned property name, and the legacy
     `CodingAgentJobOutput` parse is dropped or moved to the job side. The platform then
     has no job edges.
   - (d) `github.PullRequest`, `github.ReviewThread` and the mailbox message record that
     jobs read → a job-side package. The controller imports them from there. The
     mailbox record is `WorkstreamMailbox.Message`, a record nested in the controller's
     `workstream.WorkstreamMailbox` (which `ConversationCatchUp` reads through
     `WorkstreamMailbox.Message.fromJson`), so it is extracted into a top-level record,
     not moved with its enclosing class; the controller's mailbox, Slack and API
     classes that name `WorkstreamMailbox.Message` change with it.
   - (e) Remove the javadoc-only import in `CodingAgentJobFactory`.
   - After this step the job code references no controller package and the platform
     references no job package. B3 item 2 verifies it.
2. **Create `flowtree/controller` (`ar-flowtree-controller`)** on this `structure/` branch:
   - The root `CLAUDE.md` on master forbids agents to create a Maven module: no new module
     `pom.xml` and no new `<module>` entry in the root `pom.xml` (whose `flowtree/*`
     entries list the six modules today). Unless #1445 lands first (below), the owner
     therefore creates the empty module and its `<module>` entry by hand. An agent may
     move code into it after that (B5 question 6).
   - Move the controller packages, their tests (`flowtree/runtime/src/test/java/io/flowtree/{api,controller,slack,workstream,channel,submission,tracker,github}`
     and `node/JobCustodyTest`), the controller resources (`workstreams-example.yaml`,
     etc.) and the controller's Docker/compose/start scripts.
   - Move the Slack SDK, `bolt-socket-mode`, `jackson-dataformat-yaml` and the Gson
     enforcer exception from the runtime `pom.xml` to the new one.
   - These are `<dependency>` changes, and so are step 3's. The root `CLAUDE.md` tells
     agents never to change dependencies, and on master the job-side
     `MavenDependencyProtectionRule` rejects any `<dependency>` addition, removal or
     change when a job runs with Maven-dependency enforcement on. Until something like
     #1445 lands, the owner makes the `pom.xml` dependency edits or runs those jobs with
     the enforcement off (B5 question 6). Step 0's enforcer rule is plugin
     configuration, which the rule does not flag.
   - Pull request #1445 (still open at the last recheck) changes both constraints, not
     only the job-side rule:
     - It rewrites the root `CLAUDE.md` so that an agent may add modules and change
       dependencies on a `structure/` branch, and still may not on any other branch.
     - It exempts `structure/` target branches in `MavenDependencyProtectionRule`.
     - It adds a pom-structure lock: `tools/ci/agent-protection/check-pom-structure.sh`
       in the `changes` job, and rewrites the `block-pom-write.sh` edit hook (already on
       master, where it refuses such changes on every branch) to share its rule. Both refuse a
       `<dependency>`, `<dependencies>`, `<dependencyManagement>`, `<module>`, `<modules>`
       or `<parent>` change on any branch not named `structure/...`.

     If it lands before step 2, an agent on this branch may create the module itself.
     It also makes this step's pom edits impossible anywhere except on a `structure/`
     branch, including the companion `ci/` pull request, which therefore carries only
     the workflow changes.
   - At this step the job code is still in the runtime, so the controller depends on the
     runtime only.
   - The controller image's class path changes (its main class,
     `io.flowtree.controller.FlowTreeController`, keeps its name because the packages
     move unchanged), and `flowtree/runtime/rebuild.sh` follows.
   - Moving the deploy assets out of `flowtree/runtime/controller/` and
     `flowtree/runtime/bin/` reaches well beyond the module. On master the path
     `flowtree/runtime/controller/docker-compose.yml` is named by two CI-locked files
     (`.github/workflows/deploy.yaml`, as `COMPOSE_FILE` and in `docker compose -f`, and
     the image-input path list of `.github/workflows/analysis.yaml`'s change detection),
     so those edits belong to the same companion `ci/` pull request as the module list
     below. Outside the lock it is named by `flowtree/runtime/test-rebuild.sh`,
     `tools/mcp/manager/setup.sh`, `tools/tests/test_native_access_launchers.py` (which
     also names `bin/start-controller.sh`), `.gitignore`, a `FlowTreeController` error
     message, the `CiPromptScript` javadoc and a `tools/mcp/memory/Dockerfile` comment,
     and by documentation (`docs/ci/deployment.md`, `docs/tutorials/08-flowtree-stack-setup.html`
     and `09-workspace-secrets.html`, `flowtree/docs/operations/`, the runtime README and
     `docs/coding-agent.md`/`docs/memory-channels.md`, and READMEs under `tools/`).
     `git grep -e 'flowtree/runtime/controller' -e 'start-controller'` lists them. Moving the Java code does not
     require moving these assets, so they may stay where they are in step 2 and move in
     a later pull request (B5 question 13).
   - The CI module list changes too. `test-flowtree` in `.github/workflows/analysis.yaml`
     runs one `mvn test` over an explicit `-pl` list of the six flowtree modules, so
     without `flowtree/controller` in that list the controller's tests would stop
     running. CI files change only on a `ci/` branch, so this needs a companion `ci/`
     pull request merged in step with this one (B5 question 6). The `CI_RUN` audit list
     in `docs/ci/analysis-jobs.md` ("Keep `CI_RUN` above in sync with the `-pl`
     arguments") and the "What the `test-flowtree` job covers" section there are not
     locked, so they change in this pull request.
3. **Move the jobs into `ar-flowtree-agents` and reverse the edge**:
   - `io.flowtree.jobs`, `io.flowtree.git`, `airflow`, `CodingAgentClient` and `Manager`
     move to `flowtree/agents`.
   - `ar-flowtree-agents` gains `ar-flowtree-runtime`; `ar-flowtree-runtime` drops
     `ar-flowtree-agents`. `ServerLauncher`'s default factory (`AirflowJobFactory`)
     becomes a launch argument, or moves with it. `jetty-server`, imported only by
     `AirflowJobFactory` (A1), moves from the runtime `pom.xml` to the agents one at the
     same time.
   - `ar-flowtree-runtime` also drops `ar-flowtree-python`, which step 0's allowlist
     schedules for this step. Its only main-code user is the CLI's Jython interpreter
     (`cli/FlowTreeCliCommands`, `cli/FlowTreeCliServer` → `JythonJob`, A1), so this step
     must either move the Jython CLI feature out with the job modules, make the CLI load
     it by name when present, or keep the `runtime → python` edge and say so in the
     barrier (B5 question 11).
   - `test/SubmitJobMain` imports `jobs.ExternalProcessJob` (A1), so it moves to the
     agents module with the jobs, or stops naming a job class.
   - The javadoc links of A1 from platform classes to job and controller classes are
     rewritten in platform terms in the same pull request (they would otherwise stop
     resolving).
   - Job tests move with the jobs.
   - The fleet's host-Server launch scripts put the agents artifact on the class path.
   - `.github/CLAUDE.md` states the reverse of this step's result: its module graph
     lists `flowtree/runtime → … flowtree/agents …`, and its critical facts say that the
     runtime depends on `flowtree/agents` "(not the reverse)" and that runners needing
     runtime types register through `AgentRunnerRegistry.register(...)` from a higher
     module. Both, and the matching line in the root `CLAUDE.md` module map, are
     rewritten in this pull request. `.github/CLAUDE.md` is outside the CI-file lock
     (`.github/workflows/`, `.github/actions/`, `tools/ci/`, `.claude/hooks/`), so the
     `structure/` branch may edit it.
4. **Platform clean-up from B2** (items M1-M7), then the platform fixes of A6.
5. **Documentation and instructions** (B3 item 4) are rewritten in the same pull request
   as each move they describe, and in full at step 2.

What `ar-flowtree-runtime` depends on afterwards:
- `ar-flowtreeapi`, `ar-flowtree-base`, `ar-graphpersist`, `ar-utils-http`;
- NanoHTTPD (`www/WebServerNode`), Tomcat (`www/TomcatNode`), HSQLDB (`fs/OutputServer`),
  the AWS SDK (`Server`, `aws/*`), commons-lang3/io, `jackson-databind` (if
  `NodeStatusReport` keeps JSON; otherwise not), `aesh` (CLI).

The libraries with no import anywhere in the runtime (`netty-all`, `leveldb`,
`leveldbjni-all`, `jopt-simple`, `httpclient`, `tyrus-standalone-client`,
`commons-collections4`, `commons-codec`) should be confirmed unused at run time before
removal. Classes loaded only by name were not covered by this audit.

## B2. Moving every controller communication out of the platform

Items from A2 (P*) and A5, in order:

| # | Change | Risk |
|---|---|---|
| M1 | Move `JobCustody` to the controller (B1 step 1a). Keep the general read API it uses (`NodeGroup.appendHeldTaskIds`, `getFreeSlotCount`, `getHandOffs`), documented in platform terms. Delete `Node.hasJob`/`NodeGroup.holdsJob` (no main callers) or keep them as general queries. | Low: a mechanical move; its tests move with it. |
| M2 | Move `NodeProxy.toJson`/`describeStatus` and `NodeStatusReport.toJson` (`/api/agents` rendering) into the controller as a renderer over the public `NodeStatusReport` accessors. The platform drops its Jackson use for this. | Low. |
| M3 | Decide which `NodeStatusReport` fields are platform (busy, labels, slots: yes, A6 needs them; held task ids: B5 question 2). Rewrite its javadoc as peer status for relay decisions, not "so the controller can tell". | Low for the code; medium if held ids are removed, because the controller's custody then loses its view of peers' queues and must rely on hand-off acknowledgement. |
| M4 | `WorkerProcessNode.FORWARDED_ENV` (P2) becomes Node configuration (a forward list per Node in the typed node config), with the fleet's host configuration listing today's variables. `DockerNode`'s "controller's address must be reachable" wording goes. | Medium: a misconfigured host would start workers without credentials. Mitigate by changing the fleet host config in the same pull request, plus a startup log of what each Node forwards. |
| M5 | Platform worker-process protocol leaves the job package (B1 step 1c). | Medium: two launch scripts run `io.flowtree.jobs.CodingAgentJobWorker` by name, so both must change in step: the agent worker image's entrypoint (`flowtree/runtime/agent/entrypoint.sh`) and the account-worker launcher (`flowtree/runtime/agent/host/account-worker.sh`, `run`). Their comments, and those in `agent/Dockerfile`, `agent/docker-compose.yml` and `rebuild.sh`, name the class too. |
| M6 | `FLOWTREE_ROOT_HOST` (P1) stays the platform's root-peer setting, documented as "a peer this Server keeps connected", never as "the controller". Jobs stop reading it to find the controller's HTTP host and use the URL they carry (`workstreamUrl`) or a job-specific variable (B5 question 4). Tests stay offline by default. | Medium: the `0.0.0.0` placeholder substitution in `WorkspaceResolver` and `ManagedToolsDownloader` exists because jobs carry a controller-relative URL. A job-specific variable must be set on every worker host before the jobs stop reading the old one. |
| M7 | Reword P6/P7 comments and javadoc in platform terms. | None. |
| M8 | **Start claim, if the owner wants re-offers:** a first step in `CodingAgentJob.run` (or a `GitManagedJob` hook), with the controller endpoint and `JobStartDecisions` from #1466 on the controller side. The Node, `Job` interface and peer status learn nothing. | Medium: a job refused at start must end cleanly as a no-op and report that it did so. The policy when the controller is unreachable must be decided (B5 question 3). |
| M9 | Platform A6 fixes 1-6, salvaged from #1466 where noted, each with tests in the no-controller suite. | Medium to high: relay behaviour changes for every consumer. Land behind the existing fallback (no reports ⇒ today's behaviour) and measure with the A4 scenario 2 harness turned into a test. |

## B3. Barriers

The owner asked for much more substantial barriers than exist now. Proposed, each with
where it runs:

1. **Dependency ban at build time.** In `flowtree/runtime/pom.xml`, a Maven Enforcer
   `bannedDependencies` rule (the same plugin that already runs `ban-gson-transitive`)
   that fails `mvn validate` if the runtime's dependency tree contains
   `ar-flowtree-controller`, `ar-flowtree-agents`, `ar-flowtree-python`, the Slack SDK,
   `bolt-socket-mode` or `jackson-dataformat-yaml`. It runs in every build: locally, in
   the CI build job and in the agent build validator. Until B1 steps 2 and 3 remove them,
   the artifacts the runtime still declares are on the initial allowlist given in B1
   step 0.
2. **Reference ban at build time.** A test in `ar-flowtree-runtime`
   (`PlatformIndependenceTest`, extending `TestSuiteBase`). Flowtree tests are not
   sharded: `test-flowtree` runs every test of every flowtree module in one `mvn test`
   under the `pipeline` profile, so any package of the runtime's test tree is run, and
   the test must not carry a `@TestProperties` flag that the pipeline profile skips. It
   walks every compiled runtime class with the JDK's
   `javap` and every runtime main source file, and fails on any of:
   - a reference to a class in `io.flowtree.{controller,api,slack,workstream,channel,submission,tracker,github,jobs,git,airflow,python}`
     (at step 0 checked only for the platform packages and with the edge allowlist of
     B1 step 0; widened to the whole module after step 3);
   - a string constant containing `/api/`, `/workstreams/`, `:7780`, `claim` routes, or
     the names `AR_CONTROLLER_URL`, `AR_WORKSTREAM_ID`, `AR_WORKSTREAM_URL`;
   - use of `HttpURLConnection`, `java.net.http.*` or any HTTP client library outside an
     explicit, reviewed allowlist. In the platform packages that allowlist starts with
     five `new URL(...).openStream()` resource loads (two in `Server`, one each in
     `node/Client.main`, `cli/FlowTreeCliServer.main` and `fs/DistributedResource`) and
     the AWS SDK clients (`Server`,
     `aws/Encryptor`, `aws/KMSEngine`, `aws/CognitoLogin`). None of them names a
     controller, and without them on the allowlist the check would fail on the step-0
     tree.
     That includes the HTTP client the runtime receives through `ar-utils-http`
     (`org.almostrealism.event.DefaultHttpEventDelivery`, A1): the runtime keeps that
     dependency for `org.almostrealism.auth.Login`, so the reference check, not the
     dependency ban, has to keep the client out.

   A second, cheaper layer is a Checkstyle `ImportControl` file for the runtime's
   packages, run by the existing `checkstyle` CI job. Enabling it means adding an
   `ImportControl` module to the root `checkstyle.xml` (it has none today). A `ci/`
   branch does not unlock that file: the `checkstyle-integrity-check` job in
   `analysis.yaml` fails any pull request that changes `checkstyle.xml`, and its
   `ci/` exemption covers only files under `.github/workflows/`, `tools/ci/` and
   `.claude/hooks/`. The only way past it is the workflow's
   `override_integrity_checks` input, so this layer is the owner's own change, run with
   that override.

   The `CodePolicyViolationDetector` family is locked on every branch; a FlowTree rule
   there is the owner's choice (B5 question 7).
3. **A no-controller end-to-end suite** in `ar-flowtree-runtime`'s tests. With the split
   done, the controller module cannot be on that class path, and the suite asserts it
   (`Class.forName("io.flowtree.controller.FlowTreeController")` must fail). The suite:
   - (a) forks several Server JVMs with an empty environment and runs submission, relay,
     execution on another Server and observed completion: A4 scenario 1 as a test;
   - (b) the busy-worker scenario, asserting that no job waits behind a busy worker while
     a capable peer is idle: A4 scenario 2, the acceptance test for M9;
   - (c) an embedded `NodeGroup` with no Server, with a bound on first-job latency
     (A4 scenario 3);
   - (d) a Server whose environment sets `FLOWTREE_ROOT_HOST` to an unreachable host
     still runs local jobs, showing that the root peer is optional.
   The suite runs in the existing `test-flowtree` job; no CI file change is needed if it
   sits in the runtime's test tree. Every `@Test` needs a `timeout` (the build
   validator's `test_timeouts` check), and (a) and (b) fork JVMs on a hosted runner,
   so each scenario must be bounded in tens of seconds, as the harness is, and must
   use ports chosen at run time rather than the fixed ones the appendix used.
4. **The rule written down, and the passages that contradict it corrected.** The rule
   goes at the top of `flowtree/CLAUDE.md`, `flowtree/runtime/README.md`,
   `flowtree/runtime/docs/CLAUDE.md`, `flowtree/runtime/docs/node-relay.md` and the new
   `flowtree/controller` README, and as a paragraph in the root `CLAUDE.md` FlowTree
   module-map entry. Passages that describe the controller as central to FlowTree, listed
   as defects to correct:
   - root `CLAUDE.md:124`: "`ar-flowtree-runtime`: controller, jobs, NodeGroup, Slack
     integration";
   - `flowtree/CLAUDE.md`: the opening section, "A FlowTree job is configured on the
     controller and executed on another machine", and "`runtime/` — controller, jobs,
     `NodeGroup`, Slack, the HTTP API";
   - `flowtree/runtime/README.md:7-14`: "A full FlowTree deployment has two parts — a
     controller stack … Every host Server connects outbound to the same controller";
     `:413`, `FlowTreeController` listed among the core key classes; `:424`, "the
     controller's relay Node" as core relay reading;
   - `flowtree/runtime/docs/node-relay.md:4`: relay described "from submission on the
     controller to execution on a remote agent"; §"The Controller's Relay Node"
     (`:185` onward); custody `:219-240`;
   - `flowtree/runtime/docs/architecture.md:39-43, 194, 336-345`: a job "begins its life
     on the controller node";
   - `docs/modules/flowtree.html:62, 74, 129, 171, 228`;
   - `flowtree/runtime/conf/agent.properties:2`, `flowtree/runtime/bin/start-agent.sh:5-10`
     and `flowtree/runtime/agent/linux/run.sh:14-19`: the root peer described as "the controller" (fleet
     scripts may say that the fleet points it at the controller, but not that a Server
     needs one);
   - the platform javadoc in P6/P7.
5. **Review rounds.**
   - Add the rule to the review prompt used by the harness's review rounds
     (`jobs/ReviewPromptBuilder` and the review rules it drives) and to
     `.github/copilot-instructions.md`.
   - The instruction: reject any change by which a platform class (anything in
     `ar-flowtree-runtime`, or the `Job`/`JobFactory` interfaces) calls, waits on,
     branches on, reports to or names a controller, a workstream or a controller URL. That
     includes doing so "optionally", "behind a flag" or "when configured".
   - It names the #1466 shapes explicitly as examples: a worker claiming from an
     endpoint, status published for the controller, and a controller URL on `Job`.
6. **Agent-side guard (a hook, `ci/` branch).** A `.claude/hooks/` `PreToolUse` check
   that refuses an edit to `flowtree/runtime/**` or `flowtree/api/**` which adds one of the
   B3 item 2 tokens. It is a backstop, quicker than CI, and tells the agent why.
7. **Ownership.** A `CODEOWNERS` entry making the owner a required reviewer for
   `flowtree/runtime/src/main/java/io/flowtree/{node,msg}/**`, `Server*.java` and
   `flowtree/api/**`. The repository has no `CODEOWNERS` file today (none at the root,
   in `.github/` or in `docs/`), so this creates one. It is only a barrier if branch
   protection on `master` requires code-owner review, which is a repository setting the
   owner changes, not a file.
8. **Memory and planning.** The owner's rule is already a `decisions` memory on master. A
   short note in the FlowTree module documentation should say where controller
   functionality belongs (controller module, or a `Job`), so that a session looking for
   "where to put dispatch logic" finds the answer before it finds `Node`.

## B4. What to do with each open FlowTree pull request

| PR | Recommendation | Reason |
|---|---|---|
| #1466 Dispatch waiting jobs first-come… | **Close, and rework as three pull requests.** (1) Platform: `NodeJobQueue`, `NodePeers`, least-load placement, `acceptJob`, `RelayDispatch` without the claims filter, `RelayHandOffs` acknowledgement and slots, `NodeGroup.publishStatus` without `claims`, local `withdraw`. Delivered after the split, with B3's no-controller suite. (2) Job: the start claim inside `CodingAgentJob` (M8), if the owner wants re-offers. (3) Controller: claim/withdraw endpoints, dispatch view, re-offer, free-worker escalation, `JobStartDecisions`, in `ar-flowtree-controller`. Drop `StartClaim`, `Job.getWorkstreamUrl()`, the `claims` field, `NodeStartClaimTest` and the start-claim section of `node-relay.md`. | It makes the platform depend on the controller (A3), and the owner's review rejects `Job.getWorkstreamUrl()`. More than half of it is platform-general and valuable (A6). |
| #1503, #1478, #1457, #1456, #1437 | **Keep as is**; merge or rebase per B5 question 5. | Controller-only. They add nothing to the platform and move whole with the controller packages. |
| #1452 | **Keep as is**; same timing question. | It holds jobs on the controller before dispatch, which is the controller's own business. Its `McpConfigBuilder` change is job-side. |
| #1484 | **Keep as is.** | Controller plus a small job-side clean-up (`PullRequestDetector`). |
| #1444 | **Keep as is.** | Controller remediation, and job events that the job sends to the controller, which the rule permits. |
| #1488 | **Keep as is**, but note that it edits `github/ReviewThread`, which B1 step 1d moves to the job side. | Job/controller code only. |
| #1445 | **Keep as is**; decide its timing with B5 question 6. | No platform change. It is the pull request that would let an agent create `ar-flowtree-controller` and move the `<dependency>` entries of B1 steps 2 and 3 on a `structure/` branch, and it adds the pom-structure lock those steps must pass (B1 step 2). |
| #1386, #1334 | **Keep as is.** | Job-side and `base` helpers; no platform change. |

### Other open plans that touch the platform

[PLAN-20261220-orchestrator-guardrails.md](PLAN-20261220-orchestrator-guardrails.md)
(`proposed`) overlaps this plan in its item F7 ("A fleet-status tool, a reason for every
waiting job, busy-aware routing, and host admission"):
- **Busy-aware relay.** F7 asks for a relay that forwards only to a peer with an idle node
  matching the job's labels. That is A6 fixes 1, 2 and 4 here, and it needs no controller.
  The two plans should not each implement it; this plan's M9 is the platform version.
- **Per-node reports for the controller.** F7 extends `NodeStatusReport` and
  `Message.ServerStatus` with each child node's `currentJobId` and `queuedJobIds`, so that
  the controller can serve a `fleet_status` tool and a `waitReason` per job. Under the
  owner's rule that is the shape that M3 and B5 question 2 call into question: platform peer status that
  grows fields only the controller reads. If F7 goes ahead, its controller side reads the
  embedded Server's peer statuses in process (the allowed direction, as
  `api/AgentsQueryHandler` does today), and whatever extra fields it needs must be
  justified as general peer status, not as controller reporting (B5 question 12).
- **Host admission** (a clone self-test before a Server accepts jobs) is a coding-agent
  fleet concern. In platform terms it is a Node that does not advertise free slots until a
  configured readiness check passes; the clone itself belongs to fleet configuration or a
  job, not to the runtime.

## B5. Questions for the owner

1. Should the coding-agent jobs go into the existing `ar-flowtree-agents` (one new module
   in total, reversing today's `runtime → agents` edge), or into a new `ar-flowtree-jobs`
   beside it?
2. Should peers keep advertising the **task ids of the jobs they hold** in peer status?
   It is general information, but its only consumer is the controller's custody view.
   Without it, the controller knows custody only through its own Server's hand-off
   acknowledgements.
3. Do you want controller **re-offers** of possibly-lost jobs at all? If yes, the
   exactly-once start is a claim made by `CodingAgentJob`. When the controller cannot be
   reached at start, should the job proceed or end?
4. Should coding-agent jobs stop reusing the platform's `FLOWTREE_ROOT_HOST` to find the
   controller's HTTP host, in favour of a job-specific variable or only the URL the job
   carries?
5. Timing for the twelve controller-only pull requests under the halt: merge them before
   the split (less to rebase), or hold them until after it (the split pull request stays
   smaller)?
6. Steps B1.2 and B1.3 need CI module-list changes, which only a `ci/` branch may make.
   Should the companion `ci/` pull request be prepared by an agent for your review, or
   will you make those changes? Step B1.2 also creates `ar-flowtree-controller`, and
   the root `CLAUDE.md` forbids an agent to create a Maven module, so you create its
   `pom.xml` and root `<module>` entry. Do you want to do that before step 2 begins,
   or to take step 2 entirely by hand? Steps 2 and 3 also move `<dependency>` entries
   between `pom.xml` files, which agents are told never to do and which
   `MavenDependencyProtectionRule` refuses under enforcement (B1 step 2). #1445 lifts
   both prohibitions on `structure/` branches, which would let an agent do all of step 2
   on this branch: should #1445 land first, or will you create the module and make those
   edits yourself?
7. Should a FlowTree platform-independence rule be added to the locked
   `CodePolicyViolationDetector` family as well, on top of the enforcer rule, the
   reference test and Checkstyle `ImportControl` proposed in B3?
8. `WorkerProcessNode`/`DockerNode`/`AccountNode` exist for the fleet's isolation needs.
   Are they platform features (generalised as in M4/M5), or fleet-specific Node kinds
   that should move out of the runtime with the jobs? They are the subject of
   [PLAN-20261126-flowtree-host-nodes.md](PLAN-20261126-flowtree-host-nodes.md), which is
   still `in-progress` and introduced the forwarded-environment list M4 replaces (it
   calls it `DockerNode.FORWARDED_ENV`; on master the list is
   `WorkerProcessNode.FORWARDED_ENV`). M4 and M5 change what that plan built, so its
   remaining stages and this plan's B1 step 1c and M4 need ordering: finish or close
   the host-nodes plan first, or fold its remaining work into this one.
9. B1 step 3 moves `io.flowtree.jobs` into `ar-flowtree-agents`, where part of that
   package already lives (A1). That ends today's split package, but it also makes
   `ar-flowtree-agents` large and gives it a dependency on the whole runtime. Is the
   agents module meant to stay a small runner library that other consumers could use
   without the platform? If so, question 1's separate `ar-flowtree-jobs` is the better
   home, and the agents module keeps no runtime dependency.
10. Step 0 allowlists (B1) make the barriers green from the start, but they also mean
    the barriers protect only against *new* edges until step 3. Is that acceptable as
    the halt's protection, or should the halt stay in force until step 3 lands?
11. The FlowTree CLI (`cli/FlowTreeCliServer`, `cli/FlowTreeCliCommands`) embeds a Jython
    interpreter through `ar-flowtree-python`'s `JythonJob` (A1). Should Python scripting
    remain a CLI feature of the platform (keeping a `runtime → python` edge, which the
    step-0 allowlist would then keep permanently), become an optional feature loaded by
    name when the python module is present, or leave the CLI?
12. The orchestrator-guardrails plan's item F7 (see "Other open plans that touch the
    platform", after B4) proposes per-node `currentJobId`/`queuedJobIds` in peer status for
    a controller `fleet_status` tool, and its own busy-aware relay. Should F7's relay work be
    folded into this plan's M9, and should its status fields be decided together with
    question 2, before either plan is approved?
13. Should the controller's deploy assets (`flowtree/runtime/controller/` and
    `bin/start-controller.sh`) move to `flowtree/controller` in step 2, or stay where they
    are until a later pull request? Moving them in step 2 adds `deploy.yaml` and the
    `analysis.yaml` image-input list to the companion `ci/` pull request, and touches the
    rebuild tests, the manager setup script and the deployment documentation (B1 step 2);
    leaving them keeps step 2 a Java-only move, at the cost of a controller module whose
    deploy files live in the runtime's directory for a while.

---

## Appendix: the A4 harness, exactly as run

Location: `flowtree/runtime/target/ftexp/` (git-ignored; not part of the change).
- Build: `javac -d classes -cp "classes:../classes:<runtime dependency class path>" src/ftexp/*.java`,
  where the class path came from
  `mvn -o dependency:build-classpath -pl flowtree/runtime -Dmdep.outputFile=…` after
  `mvn -o install -DskipTests -pl flowtree/runtime -am`.
- Scenario scripts (each `env -i PATH=/usr/bin:/bin HOME=<scratch> java -cp <cp> ftexp.ExpMain …`):
  - `run1.sh`:
    - `server S1 17801 - 1 site=a <markers> 70 4 3000 site=b 10`;
    - after 4 s, `server S2 17802 17801 1 site=b <markers> 64`;
    - `server S3 17803 17801 1 site=b <markers> 64`.
  - `run2.sh`: the same topology on ports 17811-17813 with `8 4000 site=b 10`.
  - `run3.sh`: `group <markers3a> 3 1000` and `group <markers3b> 3 1000 task`.
- Host names in outputs are shown as `<host>`.

Selected output:

```
scenario 1:  4 .done files; S1-job0..2 written by <pid A>@<host> S2, S1-job3 by <pid B>@<host> S3
scenario 1 (status probe, ~60 s): peerStatus /127.0.0.1 labels=? busy=? slots=? jobs=? (never reported) activity=0.0
scenario 2:  EXPJOB start S1-job0,2,3,5,6,7,4 on S2; S1-job1 on S3; S3 idle from ...346812 to end; last done ...366822
             S2 node0: "Relaying job S1-job4 to peer ... remote node 1"; S1 relay: "Relaying job S1-job4 to peer" (back to S2)
scenario 3a: TIMEOUT after 150 s with 2 of 3 jobs done (~51 s, ~101 s)
scenario 3b: all 3 jobs completed after 61081 ms
```

`ExpJob.java`:

```java
package ftexp;

import io.flowtree.job.Job;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Experiment job: sleeps, then writes a marker file naming the executing process. */
public class ExpJob implements Job {
	private String taskId = "";
	private long sleepMs;
	private String dir = "";
	private final Map<String, String> labels = new HashMap<>();
	private final CompletableFuture<Void> future = new CompletableFuture<>();

	public ExpJob() { }

	public ExpJob(String id, long sleepMs, String dir, Map<String, String> labels) {
		this.taskId = id; this.sleepMs = sleepMs; this.dir = dir; this.labels.putAll(labels);
	}

	@Override
	public void run() {
		String who = ManagementFactory.getRuntimeMXBean().getName() + " " + System.getProperty("ftexp.name");
		System.out.println("EXPJOB start " + taskId + " on " + who + " at " + System.currentTimeMillis());
		try {
			Thread.sleep(sleepMs);
			Files.writeString(new File(dir, taskId + ".done").toPath(),
					who + " " + System.currentTimeMillis() + "\n");
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
		System.out.println("EXPJOB done " + taskId + " on " + who + " at " + System.currentTimeMillis());
		future.complete(null);
	}

	@Override
	public void set(String key, String value) {
		if ("id".equals(key)) taskId = value;
		else if ("sleep".equals(key)) sleepMs = Long.parseLong(value);
		else if ("dir".equals(key)) dir = value;
		else if (key.startsWith("label.")) labels.put(key.substring(6), value);
	}

	@Override
	public String encode() {
		StringBuilder sb = new StringBuilder("ftexp.ExpJob::id:=" + taskId + "::sleep:=" + sleepMs + "::dir:=" + dir);
		labels.forEach((k, v) -> sb.append("::label.").append(k).append(":=").append(v));
		return sb.toString();
	}

	@Override public String getTaskId() { return taskId; }
	@Override public String getTaskString() { return "ExpJob:" + taskId; }
	@Override public Map<String, String> getRequiredLabels() { return Collections.unmodifiableMap(labels); }
	@Override public CompletableFuture<Void> getCompletableFuture() { return future; }
	@Override public String toString() { return "ExpJob:" + taskId; }
}
```

`ExpFactory.java`:

```java
package ftexp;

import io.flowtree.Server;
import io.flowtree.job.Job;
import io.flowtree.job.JobFactory;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Hands out a fixed list of jobs once. */
public class ExpFactory implements JobFactory {
	private final ArrayDeque<Job> pending;
	private final CompletableFuture<Void> future = new CompletableFuture<>();

	public ExpFactory(List<? extends Job> jobs) { pending = new ArrayDeque<>(jobs); }

	@Override public synchronized Job nextJob() { return pending.poll(); }
	@Override public Job createJob(String data) { return Server.instantiateJobClass(data); }
	@Override public synchronized boolean isComplete() { return pending.isEmpty(); }
	@Override public double getCompleteness() { return pending.isEmpty() ? 1 : 0; }
	@Override public String getTaskId() { return "expfactory"; }
	@Override public String getName() { return "ExpFactory"; }
	@Override public String encode() { return "ftexp.ExpFactory"; }
	@Override public void set(String key, String value) { }
	@Override public void setPriority(double p) { }
	@Override public double getPriority() { return 1.0; }
	@Override public CompletableFuture<Void> getCompletableFuture() { return future; }
}
```

`ExpMain.java`:

```java
package ftexp;

import io.flowtree.Server;
import io.flowtree.node.Node;
import io.flowtree.node.NodeGroup;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Experiment driver.
 *
 * server NAME PORT PEERPORT|- NODES LABELS|- MARKERDIR SECONDS [COUNT SLEEPMS REQLABELS|- DELAYSEC]
 * group  MARKERDIR COUNT SLEEPMS [task]  (a bare NodeGroup, no Server, no sockets)
 */
public class ExpMain {
	public static void main(String[] a) throws Exception {
		if (a[0].equals("server")) server(a); else group(a);
	}

	static Map<String, String> labels(String s) {
		Map<String, String> m = new HashMap<>();
		if (s.equals("-")) return m;
		for (String kv : s.split(",")) { String[] p = kv.split("=", 2); m.put(p[0], p[1]); }
		return m;
	}

	static void server(String[] a) throws Exception {
		String name = a[1];
		System.setProperty("ftexp.name", name);
		Properties p = new Properties();
		p.setProperty("server.port", a[2]);
		if (!a[3].equals("-")) {
			p.setProperty("servers.total", "1");
			p.setProperty("servers.0.host", "localhost");
			p.setProperty("servers.0.port", a[3]);
		}
		p.setProperty("nodes.initial", a[4]);
		p.setProperty("nodes.jobs.max", "4");
		p.setProperty("group.thread.sleep", "200");
		labels(a[5]).forEach((k, v) -> p.setProperty("nodes.labels." + k, v));
		String dir = a[6];
		int seconds = Integer.parseInt(a[7]);

		Server s = new Server(p);
		speedUp(s);
		s.start();
		System.out.println("EXP " + name + " started port=" + a[2] + " peer=" + a[3]);

		if (a.length > 8) {
			int count = Integer.parseInt(a[8]);
			long sleep = Long.parseLong(a[9]);
			Map<String, String> req = labels(a[10]);
			Thread.sleep(Long.parseLong(a[11]) * 1000);
			List<ExpJob> jobs = new ArrayList<>();
			for (int i = 0; i < count; i++) jobs.add(new ExpJob(name + "-job" + i, sleep, dir, req));
			s.addTask(new ExpFactory(jobs));
			System.out.println("EXP " + name + " submitted " + count + " jobs sleep=" + sleep + " req=" + req);
		}

		long end = System.currentTimeMillis() + seconds * 1000L;
		while (System.currentTimeMillis() < end) {
			Thread.sleep(2000);
			report(name, s.getNodeGroup());
		}
		System.out.println("EXP " + name + " exiting");
		System.exit(0);
	}

	static void report(String name, NodeGroup g) throws Exception {
		StringBuilder b = new StringBuilder("EXP " + name + " t=" + System.currentTimeMillis()
				+ " servers=" + g.getServers().length);
		for (Node n : g.getNodes()) {
			b.append(" | node").append(n.getId()).append(" working=").append(n.isWorking())
					.append(" done=").append(n.getCompletedJobCount())
					.append(" relayed=").append(n.getRelayedJobCount())
					.append(" peers=").append(n.getPeers().length)
					.append(" ").append(n);
		}
		for (io.flowtree.msg.NodeProxy pr : g.getServers()) {
			b.append(" | peerStatus ").append(pr.describeStatus(java.time.Instant.now()))
					.append(" activity=").append(pr.getActivityRating());
		}
		Node relay = relayNode(g);
		b.append(" | relay relayed=").append(relay.getRelayedJobCount())
				.append(" peers=").append(relay.getPeers().length).append(" ").append(relay);
		System.out.println(b);
	}

	static Node relayNode(NodeGroup g) throws Exception {
		Field f = NodeGroup.class.getDeclaredField("relayNode");
		f.setAccessible(true);
		return (Node) f.get(g);
	}

	static void speedUp(Server s) throws Exception {
		NodeGroup g = s.getNodeGroup();
		speedUp(g);
		for (Node n : g.getNodes()) speedUp(n);
		speedUp(relayNode(g));
	}

	static void speedUp(Node n) throws Exception {
		Field minSleep = Node.class.getDeclaredField("minSleep");
		minSleep.setAccessible(true);
		minSleep.setDouble(n, 400.0);
		Field sleep = Node.class.getDeclaredField("sleep");
		sleep.setAccessible(true);
		sleep.setInt(n, 400);
	}

	static void group(String[] a) throws Exception {
		System.setProperty("ftexp.name", "embedded");
		String dir = a[1];
		int count = Integer.parseInt(a[2]);
		long sleep = Long.parseLong(a[3]);
		List<ExpJob> jobs = new ArrayList<>();
		for (int i = 0; i < count; i++) jobs.add(new ExpJob("embedded-job" + i, sleep, dir, new HashMap<>()));

		Properties p = new Properties();
		p.setProperty("nodes.initial", "2");
		p.setProperty("group.thread.sleep", "200");
		boolean viaTask = a.length > 4 && a[4].equals("task");
		NodeGroup g = new NodeGroup(p, viaTask ? new ExpFactory(new ArrayList<ExpJob>()) : new ExpFactory(jobs));
		g.start();
		long t0 = System.currentTimeMillis();
		if (viaTask) g.addTask(new ExpFactory(jobs));
		System.out.println("EXP embedded NodeGroup started with " + g.getNodes().length + " nodes viaTask=" + viaTask + " t0=" + t0);

		long end = System.currentTimeMillis() + 150_000;
		while (System.currentTimeMillis() < end) {
			Thread.sleep(1000);
			int done = 0;
			for (int i = 0; i < count; i++) if (new File(dir, "embedded-job" + i + ".done").exists()) done++;
			report("embedded", g);
			if (done == count) {
				System.out.println("EXP embedded all " + count + " jobs completed after "
						+ (System.currentTimeMillis() - t0) + " ms");
				System.exit(0);
			}
		}
		System.out.println("EXP embedded TIMEOUT");
		System.exit(2);
	}
}
```

Notes on the harness:
- The Server scenarios shorten each Node's `minSleep`/`sleep` to 400 ms by reflection, as
  `NodeRelaySimulationBase.speedUpNodes` does in the repository's own tests, so that a
  run takes seconds rather than minutes.
- The embedded scenario does not shorten them; it shows the default behaviour an
  embedding application gets.
- Scenario 1 was run twice: the second time with the `peerStatus` probe added, with the
  same outcome (all four jobs relayed and executed on S2/S3, split 2/2).
