---
status: in-progress
created: 2026-12-24
closed:
tracker: [8580be48-fe63-48fa-892a-3826a211eabf, f26ade71-4cc8-475a-88a4-f2ff95db7e83]
---

# FlowTree without a controller: audit and separation plan

**Status: in progress.** The owner submitted Part B for implementation.

- **Step 0+1 is implemented** on `structure/flowtree-controller-separation`. It covers
  package moves (a) to (f), the `ban-flowtree-controller-and-jobs` Enforcer execution in
  `flowtree/runtime/pom.xml`, and `io.flowtree.PlatformIndependenceTest` with the initial
  allowlists of B1 "Step 0+1". The reference test reads class files with a small
  constant-pool reader (`io.flowtree.ClassFile`, test scope) instead of `javap`, and it
  reads the main sources with comments and literals stripped. Any allowlist entry that is
  no longer needed fails the test.
- Move (b) removed the two `TODO(review)` notes from `CompletionListenerFanout` and filed
  them as the second tracker task in the header.
- **Steps 2 to 4 are not started.** Each waits on the owner:
  - the companion `ci/flowtree-controller-module` change;
  - the locked detector's path list;
  - the B5 answers (Q1 for step 2, Q2 for step 3, Q3 to Q7 for step 4).
- **Step 5 follows the moves it documents.**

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

   After the audit, #1466 was reworked in answer to the owner's review (A3 "#1466 since
   the audit"). `Job.getWorkstreamUrl()` is gone, and the HTTP claim moved into
   `jobs/StartClaim`, called from `GitManagedJob`. The platform keeps a generic
   `Job.claimStart(worker)` hook that the Node retries forever, the `claims` flag and the
   re-offer filter. None of those names a controller, so the Step 0+1 barriers do not
   catch them (B5 question 7).
   At the audit, twelve other open pull requests changed only controller or job code
   (A3). Three of those have since merged (#1445, #1444, #1452), and nine are still open
   (B4).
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
   - Move the coding-agent jobs into a second new module, `ar-flowtree-jobs`, so that the
     runtime depends on neither (decision 1 below).
   - Move every controller conversation into `CodingAgentJob`/`GitManagedJob`, including
     a start claim made by the job itself.
   - Erect build, test, documentation and review barriers so the mistake cannot recur.
7. **What the owner has decided** (section "Owner decisions", next):
   - The coding-agent jobs get their own module, `ar-flowtree-jobs`. Putting them in
     `ar-flowtree-agents` is possible without a cycle, but only by giving that small
     runner library a dependency on the whole runtime.
   - Steps 0 and 1 are **one pull request**. The halt on FlowTree changes lifts when it merges.
   - The plan does not wait for the open controller-only pull requests. B1 "Open pull
     requests at each step" says what each step does if one is still open.
   - `WorkerProcessNode`, `DockerNode` and `AccountNode` stay in the platform as general
     Node kinds. Each needs only small changes to stop assuming coding-agent jobs.
   - Since #1445 merged, an agent may create the new modules and move `<dependency>`
     entries on a `structure/` branch.
   - The CI changes go on the companion branch `ci/flowtree-controller-module`. It merges
     before step 2 and works with or without the new modules. It is open as #1515.
   - One change only the owner can make comes before step 2: a locked policy detector
     exempts three FlowTree files by path, and steps 2 and 3 move them (B1 "The locked
     detector's path list").
8. **The first pull request** (B1 "Step 0+1"):
   - Two build barriers. An Enforcer ban stops the runtime from gaining any banned
     artifact. A `PlatformIndependenceTest` stops platform classes from referencing job
     or controller code, HTTP clients or controller names, and stops job classes from
     referencing controller packages.
   - Five moves inside `ar-flowtree-runtime`:
     - `JobCustody` into `io.flowtree.controller`;
     - the seven controller classes now in `io.flowtree.jobs` into `io.flowtree.controller`;
     - the worker-process protocol into `io.flowtree.node`;
     - the records jobs read from `github`/`workstream` into a job-side package, after
       their own two controller-facing methods are taken out;
     - the javadoc-only controller import in `CodingAgentJobFactory` removed, and the job
       classes' javadoc links to `Workstream` and `FlowTreeController` reworded.
   - The reference check's allowlist has one edge left: `ServerLauncher` →
     `AirflowJobFactory`, which step 3 removes.
   - The dependency ban leaves unbanned only the five artifacts the runtime still
     declares. Steps 2 and 3 remove them and ban them.
   - It changes no `pom.xml` structure and no CI file.

## Owner decisions (2026-12-24)

The owner read the plan and answered B5 questions 1, 5, 6, 8, 9 and 10 of the first draft.
His words are quoted. The parts of this document that changed because of them are named
after each answer.

1. **Where the coding-agent jobs go (first-draft questions 1 and 9).** "The coding agent
   jobs probably need to go in their own module, but if it's possible to put them in the
   agents module without creating dependency cycles then that's fine."
   - **Finding (edges):**
     - `flowtree/agents/pom.xml` declares only `ar-flowtree-base` (`:20`), `ar-meta`
       (`:26`) and `ar-utils` (`:32`).
     - Its only consumer in the repository is `flowtree/runtime/pom.xml:33`; no other
       `pom.xml` names `ar-flowtree-agents`.
     - No platform class (`io.flowtree` `Server*`, `node`, `msg`) imports an agents-module
       class. The importers are job and controller packages (`jobs`, `api`, `controller`,
       `slack`, `submission`, `workstream`).
     - The job code does depend on the runtime's platform classes:
       - `jobs/GitManagedJob.java:23,1410` → `node.AutomaticLabel.describeMachine`;
       - `airflow/AirflowJobFactory.java:21,160` → `node.Client`, and `:165` →
         `Server.instantiateJobClass`;
       - `CodingAgentClient.java:20-21` → `msg.Message`, `msg.NodeProxy`.
     - Its third-party imports are Jackson and, in `airflow`, Jetty.
   - **Conclusion:**
     - Moving the jobs into `ar-flowtree-agents` creates **no cycle**, provided the runtime
       drops `ar-flowtree-agents` in the same step.
     - But `ar-flowtree-agents` would then depend on `ar-flowtree-runtime`, and through it
       on the whole platform stack: NanoHTTPD, Tomcat, the AWS SDK, HSQLDB, `aesh` and the
       rest of `flowtree/runtime/pom.xml`. That would contradict the agents module's
       documented contract: "Depends only on `ar-flowtree-base` and `ar-meta`" and "The
       dependency direction is strictly `runtime → agents`"
       (`flowtree/docs/architecture/AGENT_RUNNERS.md:19,22`).
     - Avoiding that dependency would mean spreading the three runtime-using job classes
       over other modules. Either way the result is awkward.
     - Under the owner's rule the jobs therefore get **their own module,
       `ar-flowtree-jobs`** (`flowtree/jobs`). `ar-flowtree-agents` stays a runner library
       that needs no platform.
   - My reading of "awkwardly" is B5 question R1. The plan proceeds with
     `ar-flowtree-jobs` either way, because the only thing that answer could change is
     the target directory of step 3.
   - Changed: Summary, B1 Target, B1 step 3.
2. **When the halt lifts (first-draft question 10).** "I prefer to try and do step 0 and
   step 1 in a single PR anyway if we can."
   - Steps 0 and 1 can be one pull request with the build and tests green (B1 "Step 0+1").
   - The recomputed allowlists are in that section.
   - **The halt on FlowTree changes lifts when that pull request merges.** B1 "What the
     barriers protect against after Step 0+1" says what is and is not protected until
     steps 2-4 land.
3. **Open controller-only pull requests (first-draft question 5).** The owner merges those
   in good shape now and does not wait for the rest.
   - No step depends on any of them having merged or not.
   - B1 "Open pull requests at each step" gives, for each step, the rebase each
     still-open pull request needs and which moves conflict with it.
   - Rechecked for this revision: #1445, #1444 and #1452 have merged. The other ten are
     still open (B4).
4. **Worker-process and container Node kinds (first-draft question 8).** "ideally platform
   features, but if they have some expectations around the use of coding agent jobs only
   then I think it's okay to just make them specific to our coding agent deployment for
   now (putting them outside the core platform modules if that is the case)."
   - B2 "The worker Node kinds" lists every coding-agent, credential, environment or
     controller assumption in each, with file and line.
   - Result: **all three stay platform features**. In each the assumptions can be removed
     with a small change:
     - for all three, step 1's move of the worker protocol and M4's configured forward
       list;
     - for `DockerNode` also M10 (configurable mounts).
   - What runs coding agents is the agent image and the account worker script. Those are
     fleet deployment assets, and they stay with the fleet.
5. **Build-file structure on `structure/` branches.** #1445 has merged (merge commit
   `ee2e5825d9`).
   - An agent may create `flowtree/controller` and `flowtree/jobs` and move `<dependency>`
     entries on a `structure/` branch.
   - B1 steps 2 and 3 list the exact `pom.xml` edits and the checks they must pass, read
     from what #1445 added.
6. **The companion CI change** is prepared on `ci/flowtree-controller-module`.
   - B1 "The companion `ci/flowtree-controller-module` change" states what it contains
     for each step and the merge order.

The questions the owner has not answered (first-draft 2, 3, 4, 7, 11, 12, 13) remain in B5,
reordered so that those blocking the next step come first. None of them blocks steps 0 and 1.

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

## A0. What current master has made stale since the audit

The audit was not redone. This revision compared the audit commit `7a31d22205` with the
master this branch last merged (`780e9597e0`, the merge of #1452) under `flowtree/`. Since
the sandbox could not fetch, pull-request state was confirmed through the GitHub API.
The branch has since merged `738b3ed7ec` (the merge of #1479); nothing under `flowtree/`
differs between `780e9597e0` and it, so this section still holds there.
- **The platform is unchanged.** No file under `node/`, `msg/`, `Server*.java`,
  `flowtree/api` or `flowtree/agents` changed, so every platform citation (A1, A2 P1-P7,
  A4, A6) still holds.
- **Three pull requests from A3 have merged:** #1445, #1444 and #1452. What they added is
  controller or job code:
  - #1452 added `api/BranchQueue`, `BranchQueueEndpoints`, `RegistrationGate`,
    `RegistrationEndpoints`, `SplitAudit`, `controller/BranchQueueStore`, `QueuedJob`,
    `submission/AcceptedSubmission` and `workstream/RegistrationLedger`, and changed
    `jobs/McpConfigBuilder`;
  - #1444 added `controller/OwnerActionHold` and `RemediationSubmission`, changed
    `api/PullRequestStateCache`, and changed the job-side `GitCommitHandler`,
    `GitManagedJob`, `BlockReport`, `CodingAgentJobEvent` and `JobCompletionEvent`;
  - #1445 added `jobs/FileStagingConfig.isStructureBranch`, the `structure/` exemption
    in `jobs/MavenDependencyProtectionRule.java:50`, and the pom-structure lock (B1
    step 2).

  None of them adds a platform-to-controller edge.
- **Class counts in A1 are higher.** Excluding `package-info`: `controller` 36 (A1: 32),
  `api` 46 (41), `slack` 14, `workstream` 17 (16), `channel` 8, `submission` 6 (5),
  `tracker` 2, `github` 24, `jobs` 110. All of the additions move with their package.
- **Job and controller line numbers that moved:**
  - A5: `GitManagedJob.postStatusEvent` is now at `jobs/GitManagedJob.java:1317` (was
    `:1314`), and `CodingAgentJob.createEvent` at `jobs/CodingAgentJob.java:1435` (was
    `:1433`).
  - A1: the peer read in `api/FlowTreeApiEndpoint` is now at `:1097` (was `:1063`).
  - The other A1/A5 citations into job and controller files are in files that did not
    change.
- **B1 step 2's "unless #1445 lands first" is settled:** it has landed (Owner decision 5).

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
  classes B1 step 3 moves to the jobs module (`ar-flowtree-jobs`, Owner decision 1):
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
  - those two records reach further into the controller themselves:
    `PullRequest.slackLink()` uses `slack.SlackText`, and `ReviewThread.toFinding()` returns
    `github.PullRequestEscalation.Finding`;
  - `jobs/ConversationCatchUp` uses `workstream.WorkstreamMailbox` (its nested `Message`
    record in code, and the enclosing class in two javadoc links through the same
    import; B1 moves (d) and (e));
  - `jobs/CodingAgentJobFactory.java:27` imports `workstream.Workstream`, for javadoc only;
  - fully qualified javadoc links, with no import, from `McpConfigBuilder`,
    `CodingAgentJobFactory` and `CodingAgentJob` to `workstream.Workstream`, and from
    `McpToolDiscovery` to `controller.FlowTreeController` (listed under B1 move (e)).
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
#1512 and #1513, opened later, change nothing under `flowtree/`. At the owner-decision
revision (A0), #1445, #1444 and #1452 had merged and every other row was still open. #1514,
opened later, is not a FlowTree pull request. #1515 is the companion CI change (B1); it
changes nothing under `flowtree/`.

A recheck for the fourteenth review pass (2026-12-24, after the merge of `738b3ed7ec`):
#1516, #1517 and #1518, opened later, change nothing under `flowtree/`, and #1515 still
changes nothing there. The head of #1466 **has** changed; see "#1466 since the audit"
below. Only the 30 newest open pull requests could be listed, so the rows older than
#1483 were not rechecked then.

A later recheck the same day looked up every remaining row by its branch and diffed each
head against master:
- All ten rows not marked merged in A0 are still open, and no other FlowTree pull request
  was found.
- Three of them have grown past the table's description:
  - #1478 also changes the job-side `jobs/DeduplicationSpawner` (its audit follow-up is
    queued behind the calling job);
  - #1457 also changes the job-side `jobs/PullRequestDetector`, and controller classes in
    `submission`, `workstream` and `controller`;
  - #1456 also changes `base/JsonFieldExtractor`, and no longer changes main code in
    `submission`.
- None of the additions is in the platform, and the job-side ones add no import of a
  controller package, so the "None" entries stand. The B1 table "Open pull requests at each step" and B4 describe the
  current heads.

A recheck for the seventeenth review pass found two pull requests opened since then: #1519
("Declare owned state with @Owned in domain and engine modules") and #1520 ("Handle files
without details and a node's own file in WaveDetailsNode"). Their heads, as of the
remote-tracking refs available to this pass, change nothing under `flowtree/`.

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

### #1466 since the audit

The description and table above are the audit's reading of the head as it was then. The
head was reworked later. Read from `origin/ci/fleet-deploy-agent-runner` at the
fourteenth review pass, it had 14 commits and changed 66 files, +4196/−491. The commit "Let
a job claim its own start instead of exposing a controller URL" answers the owner's review
thread (the agent's reply in that thread describes it; the thread was still unresolved at
that pass):
- `Job.getWorkstreamUrl()` is removed from `ar-flowtreeapi`'s `Job`. In its place `Job`
  has `default StartVerdict claimStart(String worker)`, which returns `GRANTED`, and the
  new enum `io.flowtree.job.StartVerdict` (`GRANTED`, `REFUSED`, `RETRY`).
- `StartClaim` moved from `node` to `jobs` and takes `(workstreamUrl, taskId, worker)`.
  `GitManagedJob.claimStart` builds one from its own workstream URL; it is the only
  override.
- `Node.claimStart(Job)` now calls `j.claimStart(worker)` and sleeps
  `Node.START_CLAIM_RETRY_MILLIS` (15 s) on every `RETRY`, with no limit, holding the
  worker's slot. Its javadoc still says "The controller grants a repeated claim".
- `JobDispatchHandler` and `controller/JobStartDecisions` import `jobs.StartClaim`
  (no longer `JobStatsStore`).

It has since gained a merge of master and one commit, "Test a status report's startable slot
count directly" (16 commits, 68 files, +4296/−506). That commit tidies `JobCustody`, makes
`withdraw(taskId)` a `Node` method that `NodeGroup` overrides, and records a claimed job's
staged trigger reason. Nothing in the lists above or below changes.

At the eighteenth review pass the head is `63a60dc177` (17 commits, 73 files,
+4378/−546). Its newest commit, "Test that withdrawing a task reports whether any queue
held it", touches two platform files and some controller ones:
- `NodeStatusReport` loses its five-argument constructor, so callers use the
  one taking `claimsStarts`.
- `NodeGroup.publishStatus` is no longer `synchronized`.
- `controller/PendingJob` gains `toJsonNode`, and `controller/JobStartDecisions` now
  takes a `Set` of `jobs.JobCompletionEvent.Status`.

The last is a controller-to-job import, a direction the rule allows and B1's target keeps.
Neither platform change adds a controller reference, so the lists above and below
still hold.

What this changes in the classification table:
- **Gone from the platform:** `node/StartClaim.java`, its `HttpURLConnection` and
  `/api/jobs/…/claim` path, and `Job.getWorkstreamUrl()`. The claim's HTTP call is now job
  code calling the controller, which the rule allows.
- **Still in the platform:** the `Job.claimStart` hook and `StartVerdict`; the unbounded
  retry loop in `Node`; `NodeStatusReport.CLAIMS_KEY`/`claimsStarts`, whose javadoc says
  the peer "claims each start from the controller"; the re-offer filter in
  `RelayDispatch` (still `reoffer && !status.isClaimingStarts()`); `JobCustody`'s new
  fields in `node`; the "Start claims" section of `node-relay.md`, which still describes
  `POST /api/jobs/{jobId}/claim`. `NodeStartClaimTest`, in the `node` test package,
  imports `jobs.StartClaim` and runs a NanoHTTPD stub controller.
- Apart from `JobCustody`, which move (a) takes out of `node`, none of the remaining
  main-source platform pieces names a controller in code (only in javadoc), so the Step
  0+1 reference check would pass them (B1 "What the barriers protect against"). Whether the
  generic hook may stay is B5 question 7. Move (a) still conflicts: `node/JobCustody.java`
  is edited.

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
| **Custody**: where a job is | `node/JobCustody` (controller logic, platform package), reading the controller's embedded `NodeGroup` in process, the `RelayHandOffs` ledger and peers' `NodeStatusReport` held ids | `JobCustody` moves to the controller module. The platform keeps only general introspection that any consumer could use: which jobs a group holds, its free slots, the hand-off ledger. Whether peers should advertise held task ids at all is B5 question 3. |
| **Deciding which worker gets a job** | Platform: `NodeGroup.routeJob`/`findNodeForJob` (`node/NodeGroup.java:1373-1377`, `node/NodeGroupMetrics.java:249-271`) and the relay loop (`node/Node.java:1490-1569`, `getRandomPeer` `:1183`). The controller influences it only through the job's required labels. | **Platform**, for every consumer, with no controller in it (A6). The controller's Server is simply the hub peer where its jobs enter. |
| Knowing **workers' load** | Nobody, in practice: the peer status send never fires from headless Servers (P4) | **Platform**: peer status gossip sent by `NodeGroup` on start/stop and on a timer. The controller may read its embedded Server's `NodeProxy` statuses in process (allowed direction). |
| Detecting a **lost job** (accepted, never started) | Controller: `LostJobRecovery`, from a SUBMITTED row with no heartbeat plus `JobCustody` | Controller. A job that never runs cannot report anything, so this must stay entirely on the controller's side, as a reading of its own store and of its own embedded Server. The platform contributes only general guarantees: hand-off acknowledgement (a relay keeps custody until the receiver accepts), and a peer that disconnects returning nothing silently. |
| Detecting a **stuck job** (started, then silent) | Controller `StuckJobScanner` over the job's heartbeats | Controller, fed by the job's heartbeat (existing). |
| **Withdrawing** a job | Platform: `Message.Kill` / `Node.sendKill` / `NodeGroup.sendKill` (general, by task id). Master has no controller withdraw endpoint; #1466 adds one. | The controller calls its embedded Server's general kill or withdraw. A queued job that has not started is removed by the platform's general mechanism. A running coding-agent job is cancelled by the platform kill; `WorkerProcessNode.sendKill` already reaches worker processes. |
| The controller's **address and agent credentials** on workers | Platform: `WorkerProcessNode.FORWARDED_ENV` (P2) | The job, or the host's Node configuration. The job already carries its controller URL (`workstreamUrl`). A Node kind should forward the environment it is configured to forward (for example `nodes.N.env.forward=…` set by the fleet's host configuration), not a coding-agent list compiled into the platform. |
| Pushed MCP tools, workspace resolution, the GitHub proxy, conversation catch-up | Jobs: `ManagedToolsDownloader`, `WorkspaceResolver`, `ControllerGitHubProxy`, `ConversationCatchUp` | Jobs (existing). Already compliant. They read `FLOWTREE_ROOT_HOST` to find the controller's HTTP host; that is the job's business, but a job-specific variable would stop overloading the platform's root-peer variable (B5 question 5). |

**What is general and what is controller-specific, for the hard cases:**
- **General (platform):**
  - a relay hand-off that is acknowledged and refusable;
  - peers that know each other's free capacity;
  - a busy Node that can give a waiting job back to an idle peer;
  - withdrawal by task id;
  - a Node that reports which jobs it holds, if the owner wants that (B5 question 3).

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
| `ar-flowtree-runtime` (platform) | `flowtree/runtime` | `io.flowtree` (`Server*`), `msg`, `node` (minus `JobCustody`), `fs`, `behavior`, `scheduler`, `www`, `aws`, the platform worker-process protocol (today's `CodingAgentJobWorker`/`ContainerWorkerResult`, generalised, moved to `io.flowtree.node`), and the `cli`/`ui` client tools over the platform, once the CLI's Jython import is resolved (B1 step 3, B5 question 2); `test/SubmitJobMain` moves to the jobs module | `ar-flowtreeapi`, `ar-flowtree-base`, `ar-graphpersist`, `ar-utils-http`, third-party (no Slack SDK, no YAML) |
| `ar-flowtree-agents` (runners) | `flowtree/agents` (existing) | Unchanged: the `AgentRunner` SPI, `ClaudeCodeRunner`, `OpencodeRunner`, the inactivity watchdog and the heartbeat sender. | Unchanged: `ar-flowtree-base`, `ar-meta`, `ar-utils` (`flowtree/agents/pom.xml:20,26,32`) |
| **`ar-flowtree-jobs` (new)** | `flowtree/jobs` | `io.flowtree.jobs` (coding-agent jobs, enforcement rules, codecs, events; the package stays split with the agents module, as it is today), `io.flowtree.git`, the job-visible records extracted at step 1d, `CodingAgentClient`, `Manager`, `airflow`, `test/SubmitJobMain`. `ar-flowtree-python` stays a separate job module. | `ar-flowtree-runtime`, `ar-flowtree-agents`, `ar-flowtree-base`, `ar-flowtreeapi`, `jackson-databind`, `jetty-server` |
| **`ar-flowtree-controller` (new)** | `flowtree/controller` | `io.flowtree.controller`, `api`, `slack`, `workstream`, `channel`, `submission`, `tracker`, `github`, `JobCustody`, and the 7 controller classes now in `io.flowtree.jobs`. Also the controller's deploy assets (`flowtree/runtime/controller/` Dockerfile, compose and `grafana/`, `flowtree/runtime/bin/start-controller.sh`), in step 2 or later (B5 question 1). | `ar-flowtree-runtime`, `ar-flowtree-agents` (its handlers import runner types, e.g. `api/PhaseConfigQueryHandler`), from step 3 `ar-flowtree-jobs` (it builds coding-agent job factories), Slack SDK, `jackson-dataformat-yaml` |

Dependency direction afterwards:
- `runtime ← jobs ← controller`, with `agents ← jobs`, `agents ← controller` and
  `runtime ← controller` directly;
- the runtime depends on none of the other three, and `ar-flowtree-agents` depends on none
  of them either.

Who uses what:
- A deployment with no controller (an embedding application, a non-agent cluster) uses
  `ar-flowtree-runtime` alone.
- A fleet worker host uses runtime, jobs and agents.
- Only the controller host uses `ar-flowtree-controller`.

Two new modules are created (Owner decision 1). Today's `runtime → agents` edge is
removed rather than reversed.

### Order of moves, each step building and testing green

Every step is its own pull request. Steps 0 and 1 together are the first one (Owner
decision 2). The steps are:
- **Step 0+1:** the barriers and the package moves inside the runtime.
- **Step 2:** the controller module.
- **Step 3:** the jobs module.
- **Step 4:** the platform clean-up.

Steps 2 and 3 change `pom.xml` structure, so each is made on its own `structure/` branch.
Step 0+1 changes no structure, so it may be made on any branch. B5 question R2 asks which
branch the owner wants for it.

#### Step 0+1 (one pull request): barriers as a ratchet, and the package moves

**Why it can be one pull request.**
- Neither part changes `pom.xml` structure:
  - the Enforcer rule is `maven-enforcer-plugin` configuration (B3 item 1);
  - `.claude/hooks/lib/pom_structure_check.py:61-65` counts only changed lines that
    contain `<dependenc` (an opening `<dependency>`, `<dependencies>` or
    `<dependencyManagement>` tag; the pattern needs `d` right after `<`, so it does not
    match a closing tag) or an opening or closing `<module(s)>` or `<parent>` tag. A
    `<bannedDependencies>` block and its `<exclude>` entries match none of them.
- Neither part needs a CI file:
  - the reference test sits in the runtime's test tree, which `test-flowtree` already
    runs (`.github/workflows/analysis.yaml:2954-2958`);
  - no path that `analysis.yaml` names moves. Its change-detection lists name
    `node/DockerNode.java`, `node/DockerCliContainerLauncher.java` and the agent scripts
    (`:539-544`, `:560-567`), and none of those moves.
- The moves only remove what the barriers would otherwise have to allow, so doing both at
  once shrinks the allowlists. Doing the moves first would leave the tree unprotected
  while they are made.

**The package moves** (pure move-and-update-imports, except where stated):
- **(a) `node.JobCustody` → `io.flowtree.controller`.**
  - Every member it uses is public: `NodeGroup.getServers` (`node/NodeGroup.java:672`),
    `appendHeldTaskIds` (`:1064`), `getFreeSlotCount` (`:1080`), `getHandOffs` (`:1093`);
    `NodeProxy.getStatus` (`msg/NodeProxy.java:989`), `getStatusReportedAt` (`:981`) and
    `describeStatus` (`:998`); `RelayHandOffs.get` and `HandOff` (`node/RelayHandOffs.java:52,98`);
    `NodeStatusReport.heldJobs`, `hasFreeSlot` and `canRun` (`node/NodeStatusReport.java:185,194,206`).
  - Its test is different: `node/JobCustodyTest` calls the package-private
    `NodeGroup.getRelayNode()` (`node/NodeGroup.java:1031`), and its `relay` helper calls
    the package-private `Node.relayJobToPeer(Connection)`. The cases that test custody
    decisions move with the class and build their state through the public API: a relayed
    job is recorded with the public `RelayHandOffs.record`, reached through
    `NodeGroup.getHandOffs()`. The cases that test the platform's own hand-off ledger and
    held-ids report (`groupReportsEveryJobItHolds`, `peerStatusDiagnosticsCarryReportAge`)
    stay in `io.flowtree.node` as platform tests, together with a case that keeps the
    helper's assertion that `relayJobToPeer` succeeds and records the hand-off.
  - The test fixture `node/LabeledTestJob` is package-private and becomes public, because
    the moved cases use it from another package.
  - `NodeGroup` and `RelayHandOffs` link to `JobCustody` in javadoc by its simple name,
    which stops resolving as soon as the class leaves the package. Both are reworded in
    this step.
  - Every assertion is kept. A test file that is split or moved is a rename, and an
    assertion that would be lost fails `test-integrity-check` (Pattern 2).
- **(b) The seven controller classes in `io.flowtree.jobs` → `io.flowtree.controller`.**
  - The classes are `CompletionListenerFanout`, `JobCompletionListener`,
    `JobAlertNotifier`, `BlockReportRegistry`, `CiPromptScript`,
    `PostCompletionCommandValidator` and `PromptTestInstructionLinter`.
  - Their main-code users are all controller-side (`api`, `slack`, `channel`,
    `controller`). Two job classes link to them in javadoc only:
    `jobs/JobCompletionEvent.java:46,199` and `jobs/ShellCommandJob.java:111`. Those
    links are reworded in this pull request, not fully qualified: a qualified link would
    break again when the controller leaves the runtime at step 2. `workstream/Workstream`
    links to `CompletionListenerFanout` by its old qualified name; that link is updated.
  - Their tests move with them, including `jobs/CompletionListenerWakeUpSlackThreadTest`.
    `jobs/TruncationCallSitesTest` calls the package-private
    `CompletionListenerFanout.buildWakeUpPrompt`, so at least that case moves too.
- **(c) The worker-process protocol → `io.flowtree.node`.**
  - `CodingAgentJobWorker` and `ContainerWorkerResult` become platform classes with
    platform names: a worker main and its result framing.
  - The working-directory property `flowtree.workingDirectory` (today
    `GitManagedJob.WORKING_DIRECTORY_PROPERTY`, `jobs/GitManagedJob.java:111`, used at
    `jobs/CodingAgentJobWorker.java:136`) becomes a platform constant with the same
    value. `GitManagedJob` reads the platform constant, which is the allowed direction.
  - The worker's environment variable and default root (`FLOWTREE_WORKING_DIR`,
    `/workspace/project`, `jobs/CodingAgentJobWorker.java:83,86`) keep their values.
  - **The earlier worker image's result line is not dropped.**
    - `ContainerWorkerResultTest` asserts that a line in that format still parses into a
      `CodingAgentJobOutput` (its tests at `:125`, `:147` and `:160`). Deleting those
      tests would fail `test-integrity-check`, and the compatibility they protect is
      real: an install run with `--no-build` keeps the old image
      (`jobs/ContainerWorkerResult.java:48-57`).
    - The platform parser therefore gains a general extension point: decoders for
      result-line formats it does not itself know, found through `ServiceLoader`. This
      is the mechanism `JobCodecRegistry` already uses for job codecs
      (`flowtree/api/src/main/java/io/flowtree/job/JobCodecRegistry.java:56`).
    - The legacy decoder, which builds a `CodingAgentJobOutput`, lives on the job side
      and registers through `META-INF/services`.
    - The legacy-format tests move to the job side with it. The platform tests keep the
      current format.
    - Four of the current-format tests in `ContainerWorkerResultTest` also build a
      `CodingAgentJobOutput` (one pins its wire encoding), and so do the worker's own test
      and three cases of `DockerNodeTest`. They compile until step 3, which says what
      happens to them.
  - The two launch scripts that run the worker class by name change in the same pull
    request: `flowtree/runtime/agent/entrypoint.sh:136-138` and
    `flowtree/runtime/agent/host/account-worker.sh:95-98`. So do the class-name mentions
    in their comments and in `agent/Dockerfile:2`. Both scripts are inside the
    `host_install_changed` path list (`analysis.yaml:539-544`), so CI's shellcheck lint
    runs on them.
  - The image and the host Server are built together (`ContainerWorkerResult.java:55-57`),
    so the renamed main class reaches a host and its image at the same time.
- **(d) The records jobs read from controller packages → `io.flowtree.jobs`.**
  - `github.PullRequest` and `github.ReviewThread` move. `WorkstreamMailbox.Message` is a
    record nested in the controller's `workstream.WorkstreamMailbox`, and
    `ConversationCatchUp` reads it through `WorkstreamMailbox.Message.fromJson`. It is
    extracted into a top-level record rather than moved with its enclosing class. Its
    `provenance` component has the type `WorkstreamMailbox.Provenance`, another nested
    record, which is extracted with it. `jobs/ConversationCatchUpTest` names
    `WorkstreamMailbox.Message` through its own import of `workstream.WorkstreamMailbox`,
    so it switches to the extracted record in the same pull request; otherwise it is a
    job-side test that cannot compile in the runtime after step 2.
  - **Two methods stay on the controller side.** Moved as they are, `PullRequest` and
    `ReviewThread` would take controller references into the job package, so the
    job-to-controller allowlist below would not be empty and step 2 would be a dependency
    cycle. Each method has only controller callers, so it moves to the controller type that
    needs it:
    - `PullRequest.slackLink()` (uses `slack.SlackText`), called only by
      `github.GitHubWebhookEvent`;
    - `ReviewThread.toFinding()` (returns `github.PullRequestEscalation.Finding`), called
      only by `github.ReviewThreadListing`. The natural home is a factory on `Finding`,
      beside its existing `reviewComment`.
  - The controller classes that name these records import them from the job side, which
    is the allowed direction.
- **(e) Javadoc links from job classes to controller classes are reworded.**
  - Remove the javadoc-only import of `workstream.Workstream` in
    `jobs/CodingAgentJobFactory.java:27`. The import is what resolves the short
    `{@link Workstream#newJobFactory(String, String)}` at `:908`, so that link is reworded
    in the same edit.
  - Remove the import of `workstream.WorkstreamMailbox` in `jobs/ConversationCatchUp.java:21`.
    Today it serves both code and javadoc. Once (d) makes `Message` a top-level job-side
    record, the code (`missedMessages()` and `render()`) names that record instead, and the
    import is left resolving only the class javadoc's `{@link WorkstreamMailbox}` (`:41`)
    and `@see WorkstreamMailbox` (`:54`). The check below sees imports even though it
    strips comments, so a kept import would make its allowlist non-empty, and step 2 would
    break it. Reword both links in terms of the workstream conversation the class reads
    over HTTP (it already reads it through the job's workstream URL, not through the
    class), and drop the `@see`.
  - Four job classes that stay in `io.flowtree.jobs` also carry fully qualified links to
    controller classes, which no import shows:
    - `jobs/McpConfigBuilder.java:76,202,271,401,563` (`workstream.Workstream`'s
      `getTrackerCapabilities()` and `isDispatchCapable()`);
    - `jobs/CodingAgentJobFactory.java:559,597` (`Workstream#isDispatchCapable()`,
      `Workstream#permitsAgentPermissionBypass(String)`);
    - `jobs/CodingAgentJob.java:593` (`Workstream#permitsAgentPermissionBypass(String)`);
    - `jobs/McpToolDiscovery.java:48` (`controller.FlowTreeController`).
  - They do not stop the job-to-controller check below from starting with an empty
    allowlist, because that check strips comments and string literals before it resolves
    names, as the A1 reference graph did. They are reworded here anyway (in terms of the
    configuration value the job receives, not the controller class that sets it), because
    once step 2 moves `Workstream` and `FlowTreeController` out of the module they no longer
    resolve and the javadoc build reports them, exactly as for move (b).
  - The other fully qualified links in `io.flowtree.jobs` to controller packages are in
    `CompletionListenerFanout` (`workstream.ListenerCycleChecker`,
    `api.FlowTreeApiEndpoint`), which move (b) takes to the controller, so they stay valid.
- **(f)** Reword the javadoc links from platform classes to classes that moved:
  `node/ColimaNode.java:25`, the `@see`/`{@link}` tags in `WorkerProcessNode` and
  `DockerNode`, and the links to `JobCustody` in `NodeGroup` and `RelayHandOffs` (move (a)).
  Update the `{@code CodingAgentJobWorker}` mentions in `AccountNode`,
  `AccountProcessLauncher` and `DockerCliContainerLauncher`, which nothing checks. Reword
  `fs/OutputServer.java:78` (`CodingAgentJobOutput`) in platform terms as well.

**Checked by compiling.** A docs review applied the class moves of (a) to (d) to a scratch
copy of the runtime's sources, adjusting only packages and imports, and compiled it:
- With all moves made in one module, the main sources compile. No main class loses access to
  a package-private member.
- With the eight controller packages then removed, the only main-code errors left are the
  ones (d) and (e) name (`slackLink`, `toFinding`, `WorkstreamMailbox.Message`, the
  `Workstream` import) and links in javadoc. The `WorkstreamMailbox` import in
  `ConversationCatchUp` is among those errors; (e) removes it.
- With the job packages removed as well, and `ar-flowtree-agents` off the class path, the
  only main-code errors left are `ServerLauncher`'s default factory, the working-directory
  constant and the legacy result decoder, which (c) and step 3 handle, and links in javadoc.
- The tests do not split as cleanly. Steps 2 and 3 list the ones that need work.
- `ServiceLoader` registration, scripts and run-time behaviour were not exercised.

**The barriers (B3 items 1 and 2) and their initial allowlists, recomputed for the tree
after the moves:**
- **Item 1, the dependency ban (Enforcer, `flowtree/runtime/pom.xml`).**
  - Banned from the start: `ar-flowtree-controller` and `ar-flowtree-jobs`, which do not
    exist yet.
  - Not yet banned, because the runtime still declares them (`flowtree/runtime/pom.xml:33,39,179,183,193`):
    `ar-flowtree-agents`, `ar-flowtree-python`, `slack-api-client`, `bolt-socket-mode`
    and `jackson-dataformat-yaml`.
  - Step 1 moves no dependency, so this list is the same as the first draft's.
  - Each artifact joins the ban in the pull request that removes it from the runtime:
    Slack, Bolt and YAML at step 2; agents, and python subject to B5 question 2, at
    step 3.
- **Item 2, the reference ban (`PlatformIndependenceTest` in the runtime's tests).**
  Four checks:
  - **Platform → job or controller.** Sources: the platform packages `io.flowtree`
    (`Server*`), `msg`, `node`, `fs`, `behavior`, `scheduler`, `www` and `aws`. Targets:
    the packages listed in B3 item 2. **Allowlist: one edge,** `ServerLauncher` →
    `airflow.AirflowJobFactory`.
    - The edge is the default factory when `Server` is started with one argument
      (`ServerLauncher.java:76-77`). The fleet's host Servers are started exactly that
      way (`flowtree/runtime/agent/linux/run.sh:119-122`), so the default is in use and
      is not cut until step 3 decides where `airflow` goes.
    - The first draft's four other entries (`WorkerProcessNode` and `DockerNode` →
      `CodingAgentJobWorker` and `ContainerWorkerResult`, and `JobCustody` as a source)
      are gone, because moves (a) and (c) removed them.
  - **Job → controller.** Sources: `io.flowtree.jobs`, `git` and `airflow`. Targets:
    `controller`, `api`, `slack`, `workstream`, `channel`, `submission`, `tracker` and
    `github`. Like the A1 reference graph, it strips comments and string literals before
    resolving names, so javadoc links are not references to it; move (e) rewords them for
    the javadoc build. **Allowlist: empty,** after moves (b), (d) and (e). This check is new in
    this revision. It keeps steps 2 and 3 possible: a job class that reached into the
    controller again would recreate the cycle step 2 must avoid.
  - **Strings and HTTP clients in the platform packages,** as B3 item 2 lists them.
    - The allowlist is the five `new URL(...).openStream()` loads and the AWS SDK clients,
      plus the two class-path resource reads unless the check tells them apart (B3 item 2).
    - These entries are permanent and not part of the ratchet: none of them names a
      controller.
  - **Names.** No field or method declared in the platform packages or in
    `ar-flowtreeapi`'s `io.flowtree.job` contains `controller` or `workstream`
    (case-insensitive). **Allowlist: empty.** In both, code (not comments) mentions those
    words only in `node/JobCustody.java` (for example `Place.CONTROLLER_QUEUE`, `:67`),
    which move (a) takes out of the platform. This is what catches a `Job.getWorkstreamUrl()`, which the first check cannot
    see because it is a method, not a reference.
  - Out of scope until step 3: the client-tool packages `cli` and `ui` (`test/SubmitJobMain`,
    `CodingAgentClient` and `Manager` move to the jobs module at step 3). After step 3
    the first check widens to every class in the runtime module, with no allowlist.
- The allowlists live in the barrier itself: the Enforcer configuration and a constant in
  the test. A pull request may delete entries and never add one. One that adds an entry
  is the review signal of B3 item 5.

**Checks this pull request must pass.**
- `mvn clean install -DskipTests`, including both Enforcer executions.
- `test-flowtree`, with every moved test still asserting what it asserted.
- The build validator's `checkstyle`, `code_policy`, `test_timeouts` and `duplicate_code`.
- The branch checks of the `changes` job. No structural pom change and no CI file, so
  the pom-structure lock and the CI-file lock both pass on any branch name.
- `test-integrity-check` and `agent-commit-validation`.

**What the barriers protect against after Step 0+1 merges, when the halt lifts.**

Protected:
- The runtime gaining a dependency on `ar-flowtree-controller`, `ar-flowtree-jobs`, or
  any new artifact added to the ban.
- A platform class gaining a reference to a job or controller class, an HTTP client, a
  controller path, port or environment name, or a field or method named for a
  controller or workstream. This covers the shapes #1466 had at the audit (`StartClaim`'s
  `HttpURLConnection` and `/api/jobs/…/claim` route in `node`, and
  `Job.getWorkstreamUrl()`). #1466's rework has since removed those from the platform
  itself; what it keeps there (A3 "#1466 since the audit") is the kind listed next.
- A job class gaining a reference to a controller package.

Not protected until the later steps:
- **New controller or job code added inside `ar-flowtree-runtime`.** It is still the
  module where that code lives. It cannot be referenced from the platform packages, but
  the module keeps growing until steps 2 and 3 move it out.
- **Controller-shaped data and behaviour written in platform terms.** Examples are a
  peer-status field that only the controller reads (like `NodeStatusReport`'s held ids,
  P4), a `claims` boolean, or a generic `Job` hook whose only non-default answer comes
  from the controller (#1466's `Job.claimStart`). Nothing in it names a controller. Only
  review (B3 item 5) and the owner as code owner (B3 item 7) catch it, until B5 questions
  3, 4 and 7 decide what peer status and the `Job` interface may carry.
- **The client tools** (`cli`, `ui`, `test/SubmitJobMain`, `CodingAgentClient`,
  `Manager`), until step 3.
- **The runtime's existing dependencies on `ar-flowtree-agents` and
  `ar-flowtree-python`.** They remain usable from job code in the runtime until step 3,
  and from the platform packages only through the reference check (agents and python
  classes are in the banned target set).
- **Documentation and comments** that call the controller central (B3 item 4). These
  are rewritten with the moves of steps 2 and 3.
- **Anything outside `flowtree/`.**

#### What #1445 permits and requires (read from master)

#1445 merged as `ee2e5825d9`. The `pom.xml` edits of steps 2 and 3 are governed by these
rules:
- **Where structure may change.** The root `CLAUDE.md` ("Maven Modules Change Only on a
  `structure/` Branch" and "The `structure/` Branch Prefix") now lets an agent add modules
  and add, remove or rewrite `<dependency>` entries on a branch named `structure/...`. It
  must carry only the code changes the structural change requires. It may not change CI
  files (`.github/workflows/`, `.github/actions/`, `tools/ci/`, `.claude/hooks/`); only a
  `ci/` branch may, and a `ci/` branch may not change pom structure.
- **What "structure" is.** It is defined once, in `.claude/hooks/lib/pom_structure_check.py`:
  - a changed line matching `<dependenc`, `</?modules?\b` or `</?parent\b` (`:61-65`);
  - versions, properties, exclusions and plugin configuration are not structure.
  The branch is read from the repository that holds the pom. For a new pom it is read
  from the nearest existing directory (`:119-137`). An unknown branch is never a
  `structure/` branch (`:25-30`).
- **Edit-time enforcement.** `.claude/hooks/block-pom-write.sh` runs the classifier on
  every Write, Edit and MultiEdit of a `pom.xml`, and allows a structural edit only on a
  `structure/` branch (`decide`, `:194-217`). A pom changed by a shell command is reported
  afterwards by `source_write_check.py` (`:13-14` of the classifier's docstring), so the
  pom edits are made with the edit tools.
- **CI enforcement.** `tools/ci/agent-protection/check-pom-structure.sh` runs in the
  `changes` job (`.github/workflows/analysis.yaml:627-651`) against `origin/master`.
  - It reads the classifier from the branch's merge base, so a branch cannot exempt
    itself (`check-pom-structure.sh:17-21,54-60`).
  - It exits 0 on a `structure/` branch and lists the structural changes
    (`pom_structure_check.py:271-275`). It exits 4 on any other branch.
- **Harness enforcement.** `MavenDependencyProtectionRule` never flags a job whose target
  branch is a `structure/` branch
  (`flowtree/runtime/src/main/java/io/flowtree/jobs/MavenDependencyProtectionRule.java:35-37,50`).

So steps 2 and 3 are each made on a `structure/` branch by an agent. Their CI edits go on
`ci/flowtree-controller-module` (below), which carries no pom edit.

#### Step 2: create `ar-flowtree-controller` (a `structure/` branch)

Preconditions:
- Step 0+1 has merged.
- `ci/flowtree-controller-module` has merged, with its step-2 part (below).
- The locked detector accepts the new path of `SlackApiWorkstreamTest` (below, "The locked
  detector's path list").
- B5 question 1 (the deploy assets) is answered.

**`pom.xml` edits, exactly:**
1. Root `pom.xml`: add `<module>flowtree/controller</module>` beside the six `flowtree/*`
   entries (`pom.xml:81-86`).
2. New `flowtree/controller/pom.xml`:
   - `<parent>`: the root `common` artifact, as `flowtree/agents/pom.xml:6` does.
   - Artifact id `ar-flowtree-controller`. No version number is written beyond what the
     parent supplies.
   - `<dependency>` entries:
     - `ar-flowtree-runtime` and `ar-flowtree-agents`;
     - `slack-api-client` and `bolt-socket-mode`;
     - `jackson-databind` and `jackson-dataformat-yaml`;
     - NanoHTTPD (the `api` handlers import it directly);
     - `junit` (test);
     - `ar-flowtree-runtime` with `<type>test-jar</type>` (test). The controller's tests
       use the runtime's test fixtures: the custody tests moved by step 1(a), whose helpers
       `controller/LostJobRecoveryTest` calls, use `test/HeaderOnlySocket` and
       `node/LabeledTestJob`, and the moved job tests below use
       `jobs/GitManagedJobSerializationTest`.
     The list is confirmed with `mvn dependency:analyze` on the step-2 tree, so every
     directly imported artifact is declared.
   - Plugin configuration: the `ban-gson-transitive` skip, moved from the runtime
     (`flowtree/runtime/pom.xml:222-234`), and the same Surefire `reuseForks=false` as
     the runtime (`:205-217`) for the tests that open sockets.
3. `flowtree/runtime/pom.xml`:
   - Remove the `slack-api-client` and `bolt-socket-mode` entries (`:177-184`) and
     `jackson-dataformat-yaml` (`:191-194`). These are structural.
   - Remove the `ban-gson-transitive` skip. Add `slack-api-client`, `bolt-socket-mode`
     and `jackson-dataformat-yaml` to the Step 0+1 dependency ban. Add a
     `maven-jar-plugin` `test-jar` execution. All three are plugin configuration, not
     structure.
   - No module in the repository builds a `test-jar` today, so this is the first. The
     alternative, copying the fixtures, would fail the `duplicate_code` check.

**Code moves:**
- The controller packages (`controller`, `api`, `slack`, `workstream`, `channel`,
  `submission`, `tracker`, `github`), including `JobCustody` and the seven classes from
  step 1(b).
- Their tests (`flowtree/runtime/src/test/java/io/flowtree/{api,controller,slack,workstream,channel,submission,tracker,github}`)
  and the custody-decision tests split off in step 1(a).
- **Tests in `io.flowtree.jobs` that use controller classes.** They no longer compile in the
  runtime once the controller leaves it:
  - `CodingAgentJobControlDefaultsTest`, `CodingAgentJobPermissionBypassWireTest` and
    `WorkstreamDefaultUseTmuxFallbackTest` (`Workstream`);
  - `CodingAgentJobMixedPhaseConfigTest` (`PhaseConfigResolver`);
  - `TruncationCallSitesTest` (`JobStatsStore`, `SlackText`, `Workstream`);
  - `QuotedCiOutputBlockTest` (`PromptTestInstructionLinter`) and two cases of
    `CodingAgentJobBlockedExitTest` (`BlockReportRegistry`).

  Each moves to the controller module's test tree, whole or only the cases that need the
  controller. They keep the package `io.flowtree.jobs` there, because some call
  package-private job methods (for example `CodingAgentJob.resolveRunner`).
- **Tests that read controller sources by path.** `McpToolDiscoveryTest.locateModuleSource`
  looks under `flowtree/runtime`, and `WorkstreamConfigSchemaAlignmentTest` names
  `flowtree/runtime/src/main/java/io/flowtree/{api,submission}/…`. Both assert that the file
  is found, so they fail rather than skip. Their locators look in the controller module.
- The controller's resources in `flowtree/runtime/src/main/resources`
  (`workstreams-example.yaml`, `slack-app-manifest.json`, `slack-tokens-example.json` with
  the `.gitignore` that covers its filled-in copy, `signalwire-example.properties`), each
  confirmed by its reader before it moves. `SlackIntegrationTest` reads the manifest from
  the class path. The documents and comments that give the examples' paths are found with
  `git grep 'runtime/src/main/resources'`.
- The barrier gains a fifth check: no class of those eight packages may exist in the
  runtime module. Without it, a pull request still open at this point could add a new
  file under the runtime's old `controller` directory that references only platform
  classes. It would compile there and land silently.

**Files outside the module that change in the same pull request** (none is CI-locked):
- `flowtree/runtime/controller/Dockerfile:14-17` copies the controller module's JAR and
  dependencies instead of the runtime's.
- `flowtree/runtime/rebuild.sh:630-637` and `flowtree/runtime/bin/start-controller.sh:82,89`
  build `-pl flowtree/controller`.
- The main class keeps its name (`io.flowtree.controller.FlowTreeController`), because
  the packages move unchanged.
- Documentation: the module graph and critical facts in `.github/CLAUDE.md`; the module
  map in the root `CLAUDE.md`; `flowtree/CLAUDE.md` "Where things live"; and the B3 item 4
  passages that describe the moved code. `docs/ci/analysis-jobs.md` needs no edit once the
  companion has merged, because its audit list is derived too.
- Documents that give the path of a moved source file. `git grep 'runtime/src/main/java'`
  lists them; the main one is the table in `flowtree/README.md`.
- `docs/mcp/server.py`: its `flowtree` module points only at `flowtree/runtime`, and its
  `STANDALONE_MD_ROOTS` list (kept in step by hand with the one in
  `tools/mcp/common/docs_retriever.py`) names only the runtime's documents. The controller
  module's README is added to both lists, or documentation search will not find it.
- The deploy assets move only if B5 question 1 says so. The files that name them are
  listed under question 1.

**Checks:**
- `block-pom-write.sh` at edit time.
- `check-pom-structure.sh` in `changes`, which passes and lists the structural lines.
- The CI-file lock: the pull request carries no CI file.
- Both Enforcer executions in both modules.
- `mvn clean install -DskipTests`.
- `test-flowtree` over seven modules, through the derived list (below).
- `test-integrity-check`. Moved test files are renames, and any edited test keeps its
  assertions.
- `agent-commit-validation`, the build validator, and `deploy-rehearsal`, which runs
  `rebuild.sh` (`analysis.yaml:2799-2840`).

#### Step 3: create `ar-flowtree-jobs` and remove `runtime → agents` (a `structure/` branch)

Preconditions:
- Step 2 has merged.
- `ci/flowtree-controller-module`'s step-3 part has merged.
- The locked detector accepts the new paths of `OrganizationalPlacementRule` and its test
  ("The locked detector's path list").
- B5 question 2 (the Jython CLI) is answered.

**`pom.xml` edits, exactly:**
1. Root `pom.xml`: add `<module>flowtree/jobs</module>`.
2. New `flowtree/jobs/pom.xml`:
   - `<parent>`: the root `common` artifact. Artifact id `ar-flowtree-jobs`.
   - `<dependency>` entries:
     - `ar-flowtree-runtime`, `ar-flowtree-agents`, `ar-flowtree-base` and
       `ar-flowtreeapi`;
     - `jackson-databind`;
     - `jetty-server`, moved from `flowtree/runtime/pom.xml:111`. Its only importer is
       `airflow/AirflowJobFactory` (A1);
     - `junit` (test);
     - `ar-flowtree-runtime` `test-jar` (test), only if the cases moved out of platform
       tests (below) need its fixtures. Today's job tests need none.
     Confirmed with `mvn dependency:analyze`, as in step 2.
3. `flowtree/runtime/pom.xml`:
   - Remove `ar-flowtree-agents` (`:33`) and `jetty-server`.
   - Remove `ar-flowtree-python` (`:39`) unless B5 question 2 keeps the CLI's Jython
     feature in the runtime.
   - Add the removed artifacts to the dependency ban (plugin configuration).
4. `flowtree/controller/pom.xml`: add `ar-flowtree-jobs`, and its `test-jar` (test) for the
   job test helpers that step 2 took from the runtime's. `flowtree/jobs/pom.xml` gets the
   same `maven-jar-plugin` execution as the runtime.

**Code moves:**
- `io.flowtree.jobs` (the runtime's part), `io.flowtree.git`, `airflow`,
  `CodingAgentClient`, `Manager`, `test/SubmitJobMain`, the step-1(c) legacy
  result-line decoder and its `META-INF/services` entry, and the job tests. The job tests
  include `jobs/AgentJobEndToEndTest`, which the CI fault catalogue runs (below).
- The job resources: `io/flowtree/jobs/hpc-design-rules.md`, which
  `HpcDesignRuleCatalogue` loads from its own package, and the test fixtures in
  `io/flowtree/jobs/hpc-calibration/`.
- **Platform tests that use job classes.** They do not compile in the runtime without the
  jobs:
  - `fs/OutputServerTest`, `node/DockerNodeTest`, and the tests of the worker and its result
    framing (`CodingAgentJobOutput`);
  - `test/ServerTest` (`ExternalProcessJob`), and `CodingAgentClientTest`, which moves with
    its class.

  The cases about a coding-agent type (the wire encoding of `CodingAgentJobOutput`, for
  example) move to `flowtree/jobs`. The cases about platform behaviour stay and use a
  neutral test job or output, with every assertion kept.
- `McpToolClassificationParityTest` reads `McpConfigBuilder` by its `flowtree/runtime` path;
  its locator changes.
- `ServerLauncher` stops naming `AirflowJobFactory`. A one-argument start becomes the
  same as `-p` (no factory). The three fleet launch scripts that start a Server with one
  argument now pass the factory class explicitly, so the fleet's behaviour does not
  change: `flowtree/runtime/agent/linux/run.sh:119-122`, `agent/macos/run.sh:114` and
  `bin/start-agent.sh:25`.
- The barrier: the first reference check widens to every class in the runtime, with an
  empty allowlist. The package-existence check of step 2 adds `jobs`, `git` and
  `airflow`.

**Files outside the module that change in the same pull request:**
- The worker image and host installs need the jobs module's JAR and dependencies (which
  include the runtime). They no longer need only the runtime's:
  - `flowtree/runtime/agent/Dockerfile:8-9,139-140`;
  - `flowtree/runtime/rebuild.sh:630-637`;
  - `flowtree/runtime/agent/host/install-lib.sh:121-122,142`;
  - `flowtree/runtime/bin/start-agent.sh:38,45`;
  - the comments in `agent/docker-compose.yml:18-19`.
- Documentation:
  - `.github/CLAUDE.md` states the reverse of this step's result. Its graph lists
    `flowtree/runtime → … flowtree/agents …`, and its critical facts say the runtime
    depends on `flowtree/agents` "(not the reverse)". Both change, and so does the root
    `CLAUDE.md` module map.
  - `flowtree/docs/architecture/AGENT_RUNNERS.md:19-24` changes "runtime → agents" to
    "jobs → agents". Its statement that agents depends only on base and meta stays true.
  - `.github/CLAUDE.md` is outside the CI-file lock, so a `structure/` branch may edit it.
- The javadoc links of A1 from platform classes to job classes that remain after step
  1(f) are reworded.

What `ar-flowtree-runtime` depends on after step 3:
- `ar-flowtreeapi`, `ar-flowtree-base`, `ar-graphpersist`, `ar-utils-http`;
- NanoHTTPD (`www/WebServerNode`), Tomcat (`www/TomcatNode`), HSQLDB (`fs/OutputServer`),
  the AWS SDK (`Server`, `aws/*`), commons-lang3/io, `jackson-databind` (if
  `NodeStatusReport` keeps JSON; otherwise not), `aesh` (CLI).

The libraries with no import anywhere in the runtime (`netty-all`, `leveldb`,
`leveldbjni-all`, `jopt-simple`, `httpclient`, `tyrus-standalone-client`,
`commons-collections4`, `commons-codec`) should be confirmed unused at run time before
removal. Classes loaded only by name were not covered by this audit.

**Checks:** as step 2. `test-flowtree` now covers eight modules, and the fault catalogue
finds `AgentJobEndToEndTest` in `flowtree/jobs`.

#### Step 4: platform clean-up and fixes

- B2 items M1-M7 and M10, then M9 (the A6 fixes).
- B5 questions 3 to 6 gate the items named in them. Each item is its own pull request,
  on any branch, unless it changes `pom.xml` structure.

#### Step 5: documentation

- The documentation and instructions (B3 item 4) are rewritten in the same pull request
  as each move they describe, and in full at step 2.

#### The locked detector's path list

`PlanningDocumentReferenceDetector` (`engine/utils`) fails the code-policy check when a Java
source contains the path of the plans directory. It exempts a few files by their full path,
and three of those are files this plan moves:

| File | Path exempted today | Moves at |
|---|---|---|
| `SlackApiWorkstreamTest` | `flowtree/runtime/src/test/java/io/flowtree/slack/` | step 2, to `flowtree/controller` |
| `OrganizationalPlacementRule` | `flowtree/runtime/src/main/java/io/flowtree/jobs/` | step 3, to `flowtree/jobs` |
| `OrganizationalPlacementRulePromptTest` | `flowtree/runtime/src/test/java/io/flowtree/jobs/` | step 3, to `flowtree/jobs` |

- At its new path each file is a violation, so steps 2 and 3 fail as soon as they move it.
- No agent can fix this. The detector is one of the protected files of
  `test-integrity-check`, and neither a `structure/` nor a `ci/` branch lifts that lock.
  Rewriting the three files to hide the path from the detector would be circumvention.
- **What it needs:** one small pull request by the owner, run with the workflow's
  `override_integrity_checks` input, that adds the three new paths beside the old ones. It is
  correct before and after each move, so it can merge at any time before step 2. The old
  entries can be dropped in any later change to the detector.
- The same list has a fourth FlowTree entry,
  `flowtree/runtime/src/main/java/io/flowtree/slack/FlowTreeApiEndpoint.java`, that is
  already dead: the class now lives in `io.flowtree.api`, and `api/FlowTreeApiEndpoint.java`
  no longer contains the plans-directory path. The same owner pull request can drop it. No
  new entry is needed for the class at step 2.

#### The companion `ci/flowtree-controller-module` change

It is open as #1515. Items 1, 2, 4 and 5 below are in it; item 3 is not, because question 1 is
unanswered.

Steps 2 and 3 need CI changes. A `structure/` branch may not make them (CI-file lock), and
the `ci/` branch may not make the pom edits (pom-structure lock), so they are separate
pull requests. The companion is written so that it is correct **both before and after**
each step. It therefore merges first and leaves nothing to coordinate on the day a step
merges.

**What it contains:**
- **For Step 0+1: nothing.** Step 0+1 adds no module and moves no path that a CI file
  names (see "Why it can be one pull request"). It does not wait for the companion.
- **For step 2:**
  1. `test-flowtree` (`analysis.yaml:2950-2958`) stops naming its modules. It runs
     `mvn test` over the list of `flowtree/*` entries read from the root `pom.xml`'s
     `<modules>`.
     - An explicit list cannot be right on both sides of the merge. Maven refuses a
       `-pl` entry that is not in the reactor, so a list that names `flowtree/controller`
       breaks master until step 2 merges.
     - A list that leaves it out stops running the controller's tests the moment step 2
       moves them out of the runtime, and nothing turns red.
     - In #1515 this is `tools/ci/flowtree-modules.py`. It fails if one of today's six
       modules leaves the reactor, or if a `flowtree/*/pom.xml` exists that the root pom does
       not list.
     - #1515 also adds a step that requires a clean Surefire report for
       `PlatformIndependenceTest` as soon as a class of that name exists: at least one case,
       none skipped or failed. Step 0+1 must therefore use exactly that name, and a barrier
       test added later under another name needs a `ci/` change to be covered.
  2. `docs/ci/analysis-jobs.md` describes the derived list. The `CI_RUN` audit snippet
     there derives its FlowTree entries from the same script, so the steps do not edit it.
  3. Only if B5 question 1 moves the deploy assets in step 2:
     - `deploy.yaml`'s `COMPOSE_FILE` (`:217`, `:276`) and its `docker compose -f`
       (`:259`) use whichever of the old and new compose paths exists;
     - the image-input list (`analysis.yaml:581-585`) names both paths.
     Otherwise this part is empty.
- **For step 3:**
  4. The fault catalogue stops naming the runtime.
     - Seven `tools/ci/agent-e2e/faults/*/expect.txt` files say `module=flowtree/runtime`.
       `run-fault-catalogue.sh` runs `mvn test -pl "$module"` with that value
       (`:250`, `:281`, `:299-302`).
     - `check-seam.sh:35` names `flowtree/runtime/src/test/java/io/flowtree/jobs/AgentJobEndToEndTest.java`.
     - Both instead find the module and the file by locating the test class under
       `*/src/test/java`. `module=` is no longer needed (#1515 removes it).
  5. Nothing else is required. The derived list of item 1 already includes `flowtree/jobs`,
     and the agent-isolation path list (`analysis.yaml:560-567`) names `DockerNode` and
     `DockerCliContainerLauncher`, which stay in the runtime (B2, worker Node kinds). #1515
     still matches those two by file name in any FlowTree module, which is harmless.
- Items 1-5 can be one pull request merged before step 2, or items 4-5 can follow before
  step 3. In either case each part merges before the step that needs it.

**Order:**
1. Step 0+1. It has no CI dependency.
2. The companion, items 1-3, and the owner's detector change (above), in either order.
3. Step 2.
4. The companion, items 4-5, if not already merged.
5. Step 3.

If a step is ready before its companion part, the step waits. Merging it first would
either fail on master or, worse, silently stop running tests.

#### Open pull requests at each step

No step waits for an open pull request. A pull request still open when a step merges
rebases onto it:
- git's rename detection carries edits to a moved file whose body did not otherwise
  change;
- the conflicts are in import lines and in files that both sides change;
- a new file such a pull request adds in a package that has moved must be moved on rebase.
  If it is not, the build fails (from step 2, the package-existence check) rather than
  landing silently.

Files are from the remote-tracking refs available to this revision; recheck each before
acting.

| PR | FlowTree main files it changes | At Step 0+1 | At step 2 | At step 3 |
|---|---|---|---|---|
| #1466 | `Job.java`, new `job/StartVerdict`, `Server`, `msg/*`, `node/*` (incl. `JobCustody`, `RelayDispatch`, `NodeJobQueue`, `NodePeers`), `api/*`, `controller/*`, `jobs/GitManagedJob`, new `jobs/StartClaim`, `McpConfigBuilder` | Conflicts with move (a): it edits `node/JobCustody.java`. At the audit its `node/StartClaim` and `Job.getWorkstreamUrl()` would have failed `PlatformIndependenceTest` by design; the reworked head has neither (A3 "#1466 since the audit"), and its `claims` flag and `Job.claimStart` hook are not caught by any check, only by review. B4: close and rework, subject to B5 question 7. | Its controller files move. | Its job edits move. |
| #1503 | `controller/QueueWaitStats`, `WindowStatsAggregator` | None | Both files move; rebase follows the rename | None |
| #1488 | `github/ReviewThread`, `jobs/BranchPullRequests` | Conflicts with move (d): `ReviewThread` moves to `io.flowtree.jobs`, and `BranchPullRequests`' import changes | None | `BranchPullRequests` moves |
| #1484 | `api/*`, `github/PullRequest` and three other `github` classes, `workstream/*`, `tracker/TaskCloseOutReconciler`, `controller/RemediationOutcomeReporter`, `jobs/PullRequestDetector` | Conflicts with move (d): `PullRequest` moves, and `PullRequestDetector`'s import changes | The controller files move | `PullRequestDetector` moves |
| #1478 | `api/*`, `controller/*`, `github/GitHubProxyHandler`, `slack/{NotifierRegistry,SlackListener,SlackNotifier,StandardJob,StandardJobs}`, `workstream/*`, `jobs/DeduplicationSpawner` | Import conflicts with move (b) (`CiPromptScript` in the `slack` files; `JobCompletionListener`, `JobAlertNotifier` in `NotifierRegistry`/`SlackNotifier`; `JobCompletionListener` in `api/BranchQueue`; three imports in `FlowTreeApiEndpoint`) | The controller files move | `DeduplicationSpawner` moves |
| #1457 | `api/{BranchQueue,CompanionDispatch,FlowTreeApiEndpoint,SettledCiHandler,WorkstreamRegistrationHandler}`, `controller/RemediationBudgetGuard`, `slack/{NotifierRegistry,SlackNotifier}`, `submission/*`, `workstream/*`, `jobs/PullRequestDetector` | Import conflicts with move (b), and with move (d) in `PullRequestDetector`, whose `PullRequest` import changes | The controller files move | `PullRequestDetector` moves |
| #1456 | `api/*` handlers and `FlowTreeApiEndpoint`, `flowtree/base/.../JsonFieldExtractor` | Import conflicts with move (b) in `FlowTreeApiEndpoint` | The `api` files move | None |
| #1437 | `api/FlowTreeApiEndpoint`, `InFlightSubmissionGuard` | Import conflicts with move (b) in `FlowTreeApiEndpoint` | Both move | None |
| #1386 | `jobs/McpConfigBuilder` | None | None | It moves |
| #1334 | `flowtree/base/.../FtignoreMatcher`, `jobs/JobCompletionEvent`, `McpConfigBuilder` | Conflict with move (b)'s rewording of `JobCompletionEvent`'s javadoc | None | Both job files move |

## B2. Moving every controller communication out of the platform

Items from A2 (P*) and A5, in order:

| # | Change | Risk |
|---|---|---|
| M1 | Move `JobCustody` to the controller (B1 step 1a). Keep the general read API it uses (`NodeGroup.appendHeldTaskIds`, `getFreeSlotCount`, `getHandOffs`), documented in platform terms. Delete `Node.hasJob`/`NodeGroup.holdsJob` (no main callers) or keep them as general queries. | Low: a mechanical move; its tests move with it. |
| M2 | Move `NodeProxy.toJson`/`describeStatus` and `NodeStatusReport.toJson` (`/api/agents` rendering) into the controller as a renderer over the public `NodeStatusReport` accessors. The platform drops its Jackson use for this. | Low. |
| M3 | Decide which `NodeStatusReport` fields are platform (busy, labels, slots: yes, A6 needs them; held task ids: B5 question 3). Rewrite its javadoc as peer status for relay decisions, not "so the controller can tell". | Low for the code; medium if held ids are removed, because the controller's custody then loses its view of peers' queues and must rely on hand-off acknowledgement. |
| M4 | `WorkerProcessNode.FORWARDED_ENV` (P2) becomes Node configuration (a forward list per Node in the typed node config), with the fleet's host configuration listing today's variables. `DockerNode`'s "controller's address must be reachable" wording goes. | Medium: a misconfigured host would start workers without credentials. Mitigate by changing the fleet host config in the same pull request, plus a startup log of what each Node forwards. |
| M5 | Platform worker-process protocol leaves the job package (B1 step 1c). | Medium: two launch scripts run `io.flowtree.jobs.CodingAgentJobWorker` by name, so both must change in step: the agent worker image's entrypoint (`flowtree/runtime/agent/entrypoint.sh`) and the account-worker launcher (`flowtree/runtime/agent/host/account-worker.sh`, `run`). Their comments, and those in `agent/Dockerfile`, `agent/docker-compose.yml` and `rebuild.sh`, name the class too. |
| M6 | `FLOWTREE_ROOT_HOST` (P1) stays the platform's root-peer setting, documented as "a peer this Server keeps connected", never as "the controller". Jobs stop reading it to find the controller's HTTP host and use the URL they carry (`workstreamUrl`) or a job-specific variable (B5 question 5). Tests stay offline by default. | Medium: the `0.0.0.0` placeholder substitution in `WorkspaceResolver` and `ManagedToolsDownloader` exists because jobs carry a controller-relative URL. A job-specific variable must be set on every worker host before the jobs stop reading the old one. |
| M7 | Reword P6/P7 comments and javadoc in platform terms. | None. |
| M8 | **Start claim, if the owner wants re-offers:** a first step in `CodingAgentJob.run` (or a `GitManagedJob` hook), with the controller endpoint and `JobStartDecisions` from #1466 on the controller side. The Node, `Job` interface and peer status learn nothing. #1466's rework took the other route: a `Job.claimStart` hook the Node calls, overridden by `GitManagedJob` (A3 "#1466 since the audit"); which one is wanted is B5 question 7. | Medium: a job refused at start must end cleanly as a no-op and report that it did so. The policy when the controller is unreachable must be decided (B5 question 6). |
| M9 | Platform A6 fixes 1-6, salvaged from #1466 where noted, each with tests in the no-controller suite. | Medium to high: relay behaviour changes for every consumer. Land behind the existing fallback (no reports ⇒ today's behaviour) and measure with the A4 scenario 2 harness turned into a test. |
| M10 | `DockerNode`'s mounts become Node configuration: the per-job writable directory (today always `/agent-transcripts`, rooted at `TRANSCRIPT_DIR_HOST`) and the read-only key directory (today `SSH_KEY_DIR` mounted at `/home/agent/.ssh`). The fleet's host configuration sets today's values. Its javadoc describes "an image whose entrypoint runs the platform worker" instead of "the agent image". | Medium, like M4: a host whose configuration is not updated would start containers without the transcript mount, and the agent image's entrypoint guard would still pass, because it allows that one writable mount but does not require it (`agent/entrypoint.sh:67-72`). Mitigate in the same way as M4: change the fleet host configuration in the same pull request and log each Node's mounts at startup. |

### The worker Node kinds (Owner decision 4)

The question was whether each of these Node kinds can run any `Job` and assume nothing
about coding-agent jobs, their credentials, their environment variables or a controller.
Every such assumption on master is listed here.

**`WorkerProcessNode`** (`node/WorkerProcessNode.java`):
- Assumptions:
  - It imports the job-package worker protocol, `jobs.CodingAgentJobWorker` and
    `jobs.ContainerWorkerResult` (`:20-21`, used at `:260`, `:366-380`, `:442`), and
    names it in javadoc (`:45-47`, `:82`).
  - `FORWARDED_ENV` (`:94-99`), documented at `:86-93` and `:53-58`, forwards into every
    worker:
    - the controller's address, `FLOWTREE_ROOT_HOST`/`PORT` ("resolves the job's
      workstream and tool URLs", `:88-89`);
    - the coding agent's credentials, `CLAUDE_CODE_OAUTH_TOKEN` and `ANTHROPIC_API_KEY`
      (`:96`);
    - the fallback git identity (`:97`);
    - the alternative runner's endpoint, `OPENCODE_*` (`:98`);
    - the consultant's endpoint, `AR_CONSULTANT_LLAMACPP_URL` (`:99`).
  - It reads the worker's JVM options from `AGENT_JVM_OPTS` (`:101-106`) and passes them
    as `MAVEN_OPTS` (`:108-114`), the variable the agent launch scripts read
    (`agent/entrypoint.sh:131`, `agent/host/account-worker.sh:93`).
  - The silence-guard javadoc refers to the agent's `AgentInactivityMonitor`
    (`:120-125`). The guard itself is general: it watches for any output or heartbeat.
- What is already general:
  - It encodes any `Job` with `toWire()`. The worker decodes it with `Job.decode`
    (`jobs/CodingAgentJobWorker.java:130`), runs it, and returns any `JobOutput`
    (`:138-156`).
  - Cancellation, the silence guard and per-launch naming (`:117`, `:303-317`,
    `:465-480`) name no job type.
- **Decision: platform feature.** Removing the assumptions is small: B1 step 1(c) (the
  protocol moves to `node`, and the working-directory property becomes the platform's),
  then M4. M4 makes the forwarded variables and the JVM-options source variable Node
  configuration, which the fleet's host configuration fills with today's names.

**`DockerNode`** (`node/DockerNode.java`):
- Assumptions:
  - It uses the job-package worker's constants: its import (`:20`), the container root
    `DEFAULT_CONTAINER_ROOT` (`:165`) and `CONTAINER_ROOT_ENV` (`:186`).
  - Its javadoc says the image's entrypoint "in the agent image is the worker", and that
    "the controller's address must be reachable" from the container (`:42-47`).
  - It always adds a per-job writable mount at `/agent-transcripts` (`:57-58`, `:190`).
    The mount is rooted at `TRANSCRIPT_DIR_HOST`, "the variable the agent deployment has
    always used" (`:70-76`), and defaults to `~/.flowtree/agent-transcripts` (`:86-88`).
  - It mounts `SSH_KEY_DIR` read-only at `/home/agent/.ssh` (`:60-68`, `:188`), the home
    of the agent image's `agent` user (`agent/Dockerfile:89-97`).
  - It forwards the same `FORWARDED_ENV` (`:187`).
- What is already general: any image whose entrypoint runs the platform worker and
  contains the classes of the jobs it is sent. The only such image in the repository is
  the coding-agent image, which installs the Claude Code and opencode CLIs
  (`agent/Dockerfile:104-113`). That image is fleet deployment, not the Node kind.
- **Decision: platform feature.** Step 1(c) and M4 apply. M10 (above) makes the two
  mounts configuration. That is two settings in the typed Node configuration
  (`NodeConfig`) and the fleet's host configuration, which is small. The
  `agent-volume-isolation` CI job keeps validating `DockerNode`
  (`analysis.yaml:560-567`), because the class does not move.

**`AccountNode`** (`node/AccountNode.java`, `AccountProcessLauncher.java`):
- Assumptions in the Java code:
  - Javadoc only: it names `CodingAgentJobWorker` (`AccountNode.java:26`,
    `AccountProcessLauncher.java:29`).
  - It forwards `FORWARDED_ENV` (`AccountNode.java:124`), inherited from
    `WorkerProcessNode`.
  - It requires `FLOWTREE_ACCOUNT_WORKER` to name the installed `account-worker.sh`
    (`:49-50`, `:151-157`).
  - The launcher runs that script through `sudo` and names no job type
    (`AccountProcessLauncher.java:74-117`).
- The coding-agent assumptions are in the script, `agent/host/account-worker.sh`, which
  is fleet deployment:
  - its `run` mode starts `io.flowtree.jobs.CodingAgentJobWorker` (`:95-98`);
  - its `PATH` is set for `claude` and `node` (`:55-57`);
  - its workspace is `${HOME}/flowtree-agent/workspace` (`:75-77`);
  - it configures the git identity (`:86-91`);
  - `check` warns when `claude` is missing (`:156-158`);
  - its `mcp` mode provisions the agent's MCP servers (`:165-189`);
  - its header lists the coding-agent variables it keeps (`:41-44`).
- **Decision: platform feature.** The Java class needs only step 1(c) and M4.
  - The script stays a fleet deployment asset in `flowtree/runtime/agent/host/`.
  - Step 1(c) changes its `run` mode to the platform worker's class name.
  - Its coding-agent provisioning stays where it is, because a platform `AccountNode`
    runs whatever script its host configures.

None of the three moves out of the core platform modules, so nothing has to be brought
back later. The ordering question of the first draft's question 8 is settled the same way:
- [PLAN-20261126-flowtree-host-nodes.md](PLAN-20261126-flowtree-host-nodes.md) marks all
  five of its stages implemented in the repository.
- What remains of it is CI-locked changes and the host cutover (its Stage 5).
- Neither touches the Java this plan changes. Its cutover must use the renamed worker
  class if Step 0+1 merges first.

## B3. Barriers

The owner asked for much more substantial barriers than exist now. Proposed, each with
where it runs:

1. **Dependency ban at build time.** In `flowtree/runtime/pom.xml`, a Maven Enforcer
   `bannedDependencies` rule (the same plugin that already runs `ban-gson-transitive`)
   that fails `mvn validate` if the runtime's dependency tree contains
   `ar-flowtree-controller`, `ar-flowtree-jobs`, `ar-flowtree-agents`,
   `ar-flowtree-python`, the Slack SDK, `bolt-socket-mode` or `jackson-dataformat-yaml`.
   It runs in every build: locally, in the CI build job and in the agent build validator.
   The artifacts the runtime still declares join the ban at the step that removes them
   (B1 "Step 0+1").
2. **Reference ban at build time.** A test in `ar-flowtree-runtime`
   (`PlatformIndependenceTest`, extending `TestSuiteBase`). Flowtree tests are not
   sharded: `test-flowtree` runs every test of every flowtree module in one `mvn test`
   under the `pipeline` profile, so any package of the runtime's test tree is run, and
   the test must not carry a `@TestProperties` flag that the pipeline profile skips. It
   walks every compiled runtime class with the JDK's
   `javap` and every runtime main source file, and fails on any of:
   - a reference to a class in `io.flowtree.{controller,api,slack,workstream,channel,submission,tracker,github,jobs,git,airflow,python}`
     (from Step 0+1 checked for the platform packages with the one-edge allowlist of
     B1 "Step 0+1", and for the job packages against the controller packages with
     none; widened to the whole module after step 3);
   - a field or method declared in the platform packages or in `io.flowtree.job` whose
     name contains `controller` or `workstream` (from Step 0+1, no allowlist);
   - from step 2, any class of the controller packages in the runtime module, and from
     step 3, any class of `jobs`, `git` or `airflow`;
   - a string constant containing `/api/`, `/workstreams/`, `:7780`, `claim` routes, or
     the names `AR_CONTROLLER_URL`, `AR_WORKSTREAM_ID`, `AR_WORKSTREAM_URL`;
   - use of `HttpURLConnection`, `java.net.http.*` or any HTTP client library outside an
     explicit, reviewed allowlist. In the platform packages that allowlist starts with
     five `new URL(...).openStream()` resource loads (two in `Server`, one each in
     `node/Client.main`, `cli/FlowTreeCliServer.main` and `fs/DistributedResource`) and
     the AWS SDK clients (`Server`,
     `aws/Encryptor`, `aws/KMSEngine`, `aws/CognitoLogin`). None of them names a
     controller, and without them on the allowlist the check would fail on the Step 0+1
     tree. Two more calls of `URL.openStream` read class-path resources
     (`getResource("node.conf")` in `cli/FlowTreeCliCommands.configHelp` and
     `getResource(internalConfig)` in `cli/FlowTreeCliServer.main`). In `javap` output
     they look like the five above, so either they join the allowlist or the check
     tells a class-loader `getResource(...)` URL apart from one built with `new URL(...)`.
     Step 0+1 scans only the packages `msg`, `node`, `fs`, `behavior`, `scheduler`,
     `www` and `aws` plus the `Server*` classes, so `cli` is not checked yet: of the five
     loads, the four outside `cli` are allowed there, and the allowlist is keyed by class
     (`Server`, `node/Client`, `fs/DistributedResource`), one entry each. The
     `cli/FlowTreeCliServer.main` load and the two `cli` class-path reads join the
     allowlist (or are told apart) when step 3 widens the check to the whole module.
     The HTTP-client ban includes the client the runtime receives through `ar-utils-http`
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
   there is the owner's choice (B5 question 8).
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

State rechecked for the owner-decision revision through the GitHub API. Merged since the
audit: #1445, #1444 and #1452 (A0). For what each open one must rebase at each step, see B1
"Open pull requests at each step". The owner merges the ones in good shape when he
chooses; no step waits for any of them (Owner decision 3).

| PR | State | Recommendation | Reason |
|---|---|---|---|
| #1466 Dispatch waiting jobs first-come… | Open | **Close, and rework as three pull requests.** (1) Platform: `NodeJobQueue`, `NodePeers`, least-load placement, `acceptJob`, `RelayDispatch` without the claims filter, `RelayHandOffs` acknowledgement and slots, `NodeGroup.publishStatus` without `claims`, local `withdraw`. Delivered as step 4's M9, with B3's no-controller suite. (2) Job: the start claim inside `CodingAgentJob` (M8), if the owner wants re-offers (B5 question 6). (3) Controller: claim/withdraw endpoints, dispatch view, re-offer, free-worker escalation, `JobStartDecisions`, in `ar-flowtree-controller`. Drop from the platform the `claims` field, the re-offer filter, `NodeStartClaimTest` and the start-claim section of `node-relay.md`; `jobs/StartClaim` goes with part (2). Whether `Job.claimStart`/`StartVerdict` and `Node`'s retry loop are dropped too, or kept as part (2)'s platform hook with a bounded retry, is B5 question 7. | At the audit it made the platform depend on the controller (A3), and the owner's review rejected `Job.getWorkstreamUrl()`. The rework since then (A3 "#1466 since the audit") removed that method and moved the HTTP claim into job code, but left the claim's hook, retry loop, `claims` flag and re-offer filter in the platform. If it stays open, it conflicts with Step 0+1 move (a). Its reworked platform pieces would pass the barriers, so only review stops them merging as they are. More than half of it is platform-general and valuable (A6). |
| #1503, #1456, #1437 | Open | **Keep; merge whenever ready.** | Controller code, plus a `flowtree/base` helper in #1456. #1456 and #1437 have import conflicts with Step 0+1 move (b); the controller files of all three move at step 2. |
| #1478, #1457 | Open | **Keep; merge whenever ready.** | Controller code plus one job class each (`DeduplicationSpawner`; `PullRequestDetector`). Both have import conflicts with Step 0+1 move (b), and #1457 also with move (d). #1457 and #1484 both edit `PullRequestDetector`, so whichever merges second rebases onto the other as well. |
| #1484 | Open | **Keep; merge whenever ready.** | Controller plus a job-side change (`PullRequestDetector`). It also edits `github/PullRequest`, which Step 0+1 move (d) relocates, so whichever merges second rebases onto the move. |
| #1488 | Open | **Keep; merge whenever ready.** | It edits `github/ReviewThread`, which Step 0+1 move (d) relocates. |
| #1386, #1334 | Open | **Keep; merge whenever ready.** | Job-side and `base` helpers. No platform change; their job files move at step 3. |
| #1445 | **Merged** | — | It gives `structure/` branches the right to change modules and dependencies (B1 "What #1445 permits and requires"). |
| #1444 | **Merged** | — | Controller remediation and job events; moved with their packages at steps 2 and 3. |
| #1452 | **Merged** | — | It holds jobs on the controller before dispatch (`api/BranchQueue`, `RegistrationGate`), which is the controller's own business, and changed the job-side `McpConfigBuilder`. Its F7 status fields are not in it: no platform file changed (A0). |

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
  owner's rule that is the shape that M3 and B5 question 3 call into question: platform peer status that
  grows fields only the controller reads. If F7 goes ahead, its controller side reads the
  embedded Server's peer statuses in process (the allowed direction, as
  `api/AgentsQueryHandler` does today), and whatever extra fields it needs must be
  justified as general peer status, not as controller reporting (B5 question 4).
- **Host admission** (a clone self-test before a Server accepts jobs) is a coding-agent
  fleet concern. In platform terms it is a Node that does not advertise free slots until a
  configured readiness check passes; the clone itself belongs to fleet configuration or a
  job, not to the runtime.

## B5. Questions for the owner

The owner has answered the first draft's questions 1, 5, 6, 8, 9 and 10 (Owner decisions):
- Question 9 (whether `ar-flowtree-agents` should stay a small runner library) is no
  longer a question. The answer to first-draft question 1 decides it: it stays one.
- Question 6 (who makes the module, dependency and CI changes) is settled by #1445 and the
  companion branch.

The questions still open are below, ordered by the step each one blocks, so that the next
step's questions come first. **None of them blocks Step 0+1.** The first draft's number is
given for each.

**Readings of the owner's words, to confirm** (none blocks Step 0+1):

- **R1.** "if it's possible to put them in the agents module without creating dependency
  cycles then that's fine."
  - My reading: "possible" means possible without making the runner library carry the
    platform, as the task put it: "without making that module depend on things its other
    consumers should not need". So the plan creates `ar-flowtree-jobs` (Owner decision 1).
  - If he meant only "no cycle", the agents module is also acceptable. Then step 3 moves
    the jobs to `flowtree/agents` instead, adds `ar-flowtree-runtime` to its `pom.xml`,
    and rewrites `AGENT_RUNNERS.md:19-24`.
  - Nothing before step 3 changes.
- **R2.** "I prefer to try and do step 0 and step 1 in a single PR anyway if we can." That
  pull request needs a branch, and two readings are possible:
  - it is this branch (`structure/flowtree-controller-separation`, pull request #1504),
    implemented after the owner approves the plan by marking #1504 ready;
  - or #1504 merges as the plan alone and Step 0+1 is a new branch.

  Which one?

**Blocking step 2:**

1. *(First draft 13.)* Should the controller's deploy assets move to `flowtree/controller`
   in step 2, or stay where they are until a later pull request? The assets are
   `flowtree/runtime/controller/` (Dockerfile, compose, `grafana/`) and
   `bin/start-controller.sh`.
   - If they move in step 2:
     - the companion branch carries item 3 (`deploy.yaml` and the `analysis.yaml`
       image-input list accept either path);
     - step 2 also edits `flowtree/runtime/rebuild.sh` (its `COMPOSE_ENV_FILE` default
       and `CONTROLLER_COMPOSE` name the compose directory; the `-pl` edit listed under
       step 2 is needed either way), `flowtree/runtime/test-rebuild.sh`,
       `tools/mcp/manager/setup.sh`, `tools/tests/test_native_access_launchers.py`,
       `.gitignore`, a `FlowTreeController` error message, the `CiPromptScript` javadoc,
       a `tools/mcp/memory/Dockerfile` comment, and the deployment documentation
       (`docs/ci/deployment.md`, `docs/tutorials/08-flowtree-stack-setup.html` and
       `09-workspace-secrets.html`, `flowtree/docs/operations/`, the runtime README,
       `flowtree/runtime/docs/coding-agent.md` and `memory-channels.md`, READMEs under
       `tools/`).
       `git grep -e 'flowtree/runtime/controller' -e 'start-controller'` lists them.
   - If they stay, step 2 is a Java-and-pom move, and the controller module's deploy
     files live in the runtime's directory for a while.

   Not a question but an action only the owner can take, also needed before step 2: the
   detector change in B1 "The locked detector's path list".

**Blocking step 3:**

2. *(First draft 11.)* The FlowTree CLI (`cli/FlowTreeCliServer`,
   `cli/FlowTreeCliCommands`) embeds a Jython interpreter through `ar-flowtree-python`'s
   `JythonJob` (A1). Options:
   - Python scripting remains a CLI feature of the platform. The `runtime → python` edge
     stays, and the dependency ban never bans `ar-flowtree-python`.
   - It becomes an optional feature, loaded by name when the python module is present.
   - It leaves the CLI.

**Blocking step 4 (the platform clean-up):**

3. *(First draft 2.)* Should peers keep advertising the **task ids of the jobs they hold**
   in peer status (M3)?
   - It is general information, but its only consumer is the controller's custody view.
   - Without it, the controller knows custody only through its own Server's hand-off
     acknowledgements.
4. *(First draft 12.)* The orchestrator-guardrails plan's item F7 (see "Other open plans
   that touch the platform", after B4) proposes two things:
   - per-node `currentJobId`/`queuedJobIds` in peer status, for a controller
     `fleet_status` tool;
   - its own busy-aware relay.
   #1452 has merged from that plan's branch without F7 (A0). Should F7's relay work be
   folded into this plan's M9, and should its status fields be decided together with
   question 3?
5. *(First draft 4.)* Should coding-agent jobs stop reusing the platform's
   `FLOWTREE_ROOT_HOST` to find the controller's HTTP host (M6)? The alternatives are a
   job-specific variable, or only the URL the job carries. This also decides which
   variable names the fleet's host configuration lists under M4.
6. *(First draft 3.)* Do you want controller **re-offers** of possibly-lost jobs at all
   (M8, and part (2) of the #1466 rework)? If yes, the exactly-once start is a claim made
   by `CodingAgentJob`. When the controller cannot be reached at start, should the job
   proceed or end?
7. *(New; raised by #1466's rework, A3 "#1466 since the audit".)* Is a generic
   start-claim hook acceptable in the platform? #1466 now adds `Job.claimStart(String
   worker)` and the `StartVerdict` enum to `ar-flowtreeapi`, and `Node` loops on
   `StartVerdict.RETRY` every 15 s with no limit while the worker holds its slot. Nothing
   in that names a controller, and `Job.claimStart` grants by default. M8 as written
   keeps the claim inside the job's own `run` instead, so that "the Node, `Job` interface
   and peer status learn nothing".
   - For the hook: a dispatcher that can offer a job twice is not specific to the
     controller, and a hook that the Node calls lets the worker drop a refused job
     without running any of it.
   - Against it: every consumer's Node now asks the job before running it, and the only
     override is `GitManagedJob.claimStart` (inherited by `CodingAgentJob` and
     `ShellCommandJob`), which asks the controller. A job that answers `RETRY` forever blocks
     a worker slot forever, with no limit in the platform. The `claims` peer-status flag
     and `RelayDispatch`'s re-offer filter exist only for that implementation.
   - If the hook is kept, the plan's M8 and B4 #1466 row change: part (2) of the
     rework keeps `Job.claimStart` and `StartVerdict`, the Node's retry needs a bound
     or a configured policy, and `claims` becomes a general peer-status field to be
     decided with question 3. If not, M8 stands and the hook is dropped with the rest.

**Blocking no step:**

8. *(First draft 7.)* Should a FlowTree platform-independence rule be added to the locked
   `CodePolicyViolationDetector` family as well? It would come on top of the Enforcer
   rule, the reference test and the Checkstyle `ImportControl` proposed in B3.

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
