---
status: proposed
created: 2026-12-20
closed:
tracker: []
---

# Orchestrator guardrails: making the orchestrating agent's operational failures impossible

## 0. Scope and method

The "orchestrator" is the Claude session that drives FlowTree through the ar-manager MCP tools:
it submits jobs, links tracker tasks, watches pull requests and reports to the owner. Between
2026-12-18 and 2026-12-20 it failed repeatedly in ways that cost money, broke master and misled
the owner. This plan does three things:

1. It verifies each reported incident against records the orchestrator cannot edit: controller
   job records (`workstream_get_job`, `workstream_context`, `throughput_window`), git history of
   `origin/master`, the tracker, and the code under `tools/mcp/manager/` and `flowtree/`. The
   orchestrator's own account of each incident is treated as unverified. Each incident is marked
   **confirmed**, **partly confirmed** or **unconfirmed**, and the missing evidence is named.
2. For each incident it separates the **platform root cause** (what the tools allowed, encouraged
   or hid) from the **judgement error** (what the orchestrator should have done anyway). The plan
   targets the first. A judgement error that the platform cannot make impossible is listed
   as such, not papered over with a prompt rule.
3. It proposes structural fixes ranked by how much failure each removes, a staged delivery with
   live acceptance criteria, and an observability layer so the next round of failures can be
   studied from records rather than from the orchestrator's recollection.

The investigation (§1-§2) describes `origin/master` before any of this plan landed. The branch
also carries a first increment of production code, listed in §6.1, which only partly delivers
Stages 0, 1, 3 and 6; every other stage is still unimplemented. Code references in §1-§2 name the
class and method (or the Python function) and were checked against `origin/master` at
`e89d826f52`; following
`docs/CLAUDE.md`, they carry no line numbers. Paths abbreviated `…/` are under
`flowtree/runtime/src/main/java/io/flowtree/`.
Times are UTC. The dependent application repository is referred to only by that description.
The two Mac agent hosts seen in the records are called **Mac host A** and **Mac host B**.

### What could not be studied, and why

The investigation itself ran into the observability gap the owner describes:

- **Nothing records who submitted a job.** The controller has a `submittedBy` column
  (`JobStatsStore.recordJobSubmitted`, `PendingJob.toJson`), but
  `workstream_submit_task` never sends it (no `submittedBy` anywhere in
  `tools/mcp/manager/*.py`). Only Slack submissions fill it (`…/slack/StandardJob.request`).
  An orchestrator job and a CI auto-review job cannot be told apart, except by guessing from the
  prompt text.
- **Refused calls leave no record.** A submission refused by the collision guard
  (`_collision_rejection` in `workstream_submit_tools.py`) returns an error to the caller and nothing else. So the
  refused HPC resubmission in incident 2 cannot be seen anywhere.
- **Tool calls are logged only to stderr, before the call runs, and without the outcome.**
  `_audit` (`tools/mcp/manager/auth.py`) writes `tool=… token=… params=…` with strings cut
  at 80 characters. It goes to a `StreamHandler(sys.stderr)` (the `ar-manager.audit` logger in
  `tools/mcp/manager/config.py`) and is called by hand in each tool. Submit logs `prompt_len`,
  not the prompt (the `_audit` call in `workstream_submit_task`).
- **Calls made inside the client are invisible to the server.** The orchestrator's
  self-scheduled wake-ups (incident 4) are scheduled by the client session and never reach
  ar-manager.
- **Tracker history is not kept.** A task's current record shows its present `workstream_id`
  only, so a bad link that was later cleared (incident 5a) cannot be seen.
- **Job records omit what you need for diagnosis:** the node that ran the job, its
  `requiredLabels`, `enforceChanges`, a prompt hash, and the submitter. Where a job ran is
  reported only as free text in its first phase-entry status message
  (`GitManagedJob.describePlacement`, built from `AutomaticLabel.describeMachine`). That message
  is how the hosts in incident 2 were identified, but it is not a queryable job field.

---

## 1. Incident table

"Evidence" points at durable records. Job ids are given in full so `workstream_get_job` can
fetch them. PR links are to the public repository.

| # | Date | Incident | Verdict | Evidence |
|---|------|----------|---------|----------|
| 1 | 12-20 | HPC inventory job ran 79 min and cost $32.68. It kept its findings in gitignored `target/`, committed nothing and opened no PR, yet was recorded as **SUCCESS**. `enforce_changes` was not set. | **Confirmed** | Job `11c08598-9e0a-41ae-8c89-b238a75497de`: started 07:10:34, finished 08:29:52, `totalCostUsd` 32.68, `state` SUCCESS, no `commitHash` or `pullRequestUrl`. Harness status at 08:29:48: "Review phase skipped: the primary phase made no changes". Its own memory: scratch in `target/hpc-inventory/` (gitignored). |
| 1a | 12-20 | The "`commit_error` 404, `pr_error` 503" the owner was shown are not job outcomes. | **Clarified** | They come from `workstream_context` (`tools/mcp/manager/workstream_tools.py`): `commit_error` is the GitHub Compare call failing with 404 because the branch never reached origin. The 503 is a `github_pr_find` failure the job recorded in its own memory. Neither has any effect on job status. |
| 2 | 12-20 | Four HPC steps were submitted in sequence with `queue_behind_inflight=true`, intended to run one after another. Steps 1 and 2 ran concurrently on the same branch. Step 4 started at once, found no inputs and BLOCKED. A later delayed resubmission was refused by the collision guard, whose suggested fix was the same flag. | **Confirmed** (the refused resubmission is **unconfirmed**: refusals are not recorded) | `30e4ec54-d5b2-4fc3-8743-617b76f1393c` submitted 11:29:16, started 11:29:21. `0ca66c48-38d4-4513-8d3f-cf1fcf7d5dd4` submitted 11:29:23, started 11:29:31. `b66084b6-0cbe-4717-8b01-f1816dab47bc` submitted 11:29:28, started 11:33:57. `86a7849d-57fc-4f56-9e12-1dbd4e5b7f13` submitted 11:29:42, started 11:29:45, BLOCKED 11:30:27 (`missing_resource`, $0.69). Steps 1-3 ran on Mac host B (agent accounts 0, 2 and 1); step 4 ran on Mac host A. |
| 3 | 12-20 | The orchestrator told the owner jobs were "waiting for a free Mac" and running "on the same Mac". `b66084b6` stayed SUBMITTED for 4.5 minutes while step 4, submitted 14 s later, started on another Mac within 3 s. | **Partly confirmed** | Timings as in row 2. `agent_options` (the only fleet view) returned, at 11:50 on 12-20, three nodes, all with address `/192.168.65.1`, `busy: null` and `labels: null`. The owner's figure of 8 Mac nodes cannot be checked from any tool. The routing decision behind the 4.5-minute wait is not recorded (§2.3). |
| 4 | 12-18..20 | Eight self-scheduled checks on a pair of PRs, 40-60 minutes apart and not requested by the owner, launched a fix job on almost every pass. There is no completion notification to the orchestrator. | **Partly confirmed** | The self-scheduling happens inside the client and is not recorded anywhere the investigation can read. Candidate PRs: [#1382](https://github.com/almostrealism/common/pull/1382) (36 jobs from 12-18 00:09 to 12-19 23:14) and [#1401](https://github.com/almostrealism/common/pull/1401) (10 jobs from 12-20 00:22 to 06:51). Most of those are CI auto-review jobs; because MCP submissions carry no `submittedBy`, the orchestrator's share cannot be separated. That there is no completion path to an interactive session is **confirmed in code** (§2.4). |
| 5a | 12-18 | Tracker task `63e9232d-58e8-4284-9ab9-63be55e31635` was linked to an invented workstream id (`ec1b32f1-ad87-…`), and `tracker_create_task` accepted it. | **Partly confirmed** | The task now has `workstream_id: null` (last updated 12-19 07:37:16, the same second as a bulk triage update to ~10 other tasks), so the bad value cannot be seen. A real workstream `ec1b32f1-5bc8-4c38-976f-601e4383a680` (`ci/companion-auto-review`) exists, and the task's description says it "closes with the companion auto-review work on this workstream". That fits an id built by extending a real 8-character prefix with invented digits. **Confirmed in code** that an unknown workstream id is accepted (§2.5). |
| 5b | 12-19 | Guessed task UUIDs were put into job prompts. | **Confirmed** | Job `7e4e87ac-9462-499d-92ed-830df06d9ad0`'s prompt begins "Fix tracker task b9ca3b6b-c95f-4a73-b4c7-1f9e2e…"; the real id is `b9ca3b6b-f48b-4f31-9ffd-0fe00d0f70b6`. Job `3568db26-21fc-473c-9060-abad673ecbfc`'s prompt begins "Fix tracker task 47020850-0a3d-4d6c-9a3e-2c5f8d…"; the real id is `47020850-6b40-4fb7-ae57-f994cc608a60`. Both prompts kept the real 8-character prefix and invented the rest. |
| 6 | 12-19 | Fix jobs were launched for tasks `b9ca3b6b` and `47020850`, both already fixed on master, without checking first. | **Confirmed** | `7e4e87ac` BLOCKED `already_done` after 3 min ($1.23): the test "already passes on master", fixed by [#1378](https://github.com/almostrealism/common/pull/1378) and [#1379](https://github.com/almostrealism/common/pull/1379). `3568db26` ($4.23) found the optimizer fix "ALREADY landed on master in 28d9188c6e" (its memory, 05:37) and turned the job into a test-only PR, [#1393](https://github.com/almostrealism/common/pull/1393). Four more review passes followed (06:08-07:15), three of them changing nothing of substance. |
| 7 | 12-20 | Job `97de4eaf` on [#1399](https://github.com/almostrealism/common/pull/1399) merged master locally, wrote no commit, reported SUCCESS, and left the PR on its old failing head. | **Confirmed** | `97de4eaf-82b4-4e98-816d-c243490f2f0d`: SUCCESS, $1.69, no `commitHash`. The follow-up `492d3aaa-75ee-490c-b086-4911f51c2c99` ("PR #1399's head is still 9fe91100") FAILED: "Nothing was committed or pushed … The work is still in the working directory on the agent host". Master was finally merged into the branch by hand (`7f5088986b`, 12-20 05:09), outside FlowTree. |
| 8 | 12-20 | The HPC inventory needs ~1,100 PRs × 3 calls through the rate-limited ar-manager GitHub proxy, because jobs have no GitHub token. Nineteen concurrent subagents tripped a shared limit that blocked every caller for ~10 minutes. | **Confirmed** for the job's own calls; **unconfirmed** for "every caller" | The job's memory (07:23) and harness feedback (07:24) report it. In code, the limiter is per bearer-token prefix (§2.8), so all 19 subagents of one job shared one 60-per-minute bucket, and `memory_store` (same server) was throttled with them. Nothing in the code throttles *other* tokens, and no record shows another caller being refused. |
| 9 | 12-18/19 | A change the orchestrator requested, [#1394](https://github.com/almostrealism/common/pull/1394), added a test that clashed with [#1350](https://github.com/almostrealism/common/pull/1350) and broke master's `python-tests` for every branch. | **Confirmed** | #1394 merged 12-19 07:32 (`c24ece6fec`). #1350 merged 07:46 (`be5694d307`). #1394's `AcceptAnyReplyTest` mocks `gather()` to return `{}`, while #1350's `main()` reads `facts["pr"]`, which raises `KeyError`. The fix (`01a5a505d3`, `facts.get("pr", pr)`) was written at 08:37 on a `ci/` branch but reached master only when [#1382](https://github.com/almostrealism/common/pull/1382) merged at 23:37, so master was red for about 16 hours. Job `c9cf8182-874d-412e-aaaa-cd4c4403a824` on #1399 diagnosed it and BLOCKED (`guardrail`: `tools/ci/` is CI-file-locked). |
| 10 | 12-18 | **(new)** Three jobs in a row were dispatched into a branch already BLOCKED on a guardrail no agent can lift. The third said "please stop re-dispatching". | **Confirmed**; the dispatcher is **unconfirmed** | Workstream `db594dfc` ([#1386](https://github.com/almostrealism/common/pull/1386)): jobs `638b1325-8fa4-4d7d-b4d5-aba6ad995840` (16:25), `909ee501-d77c-4008-90e0-1bd966bdc893` (16:33) and `028bb896-5ab9-499e-be64-2a98e12ff4b5` (16:40) all BLOCKED on the same `**/secrets/**` staging exclusion. The prompts start with the CI auto-resolve header, but with no `submittedBy` the dispatcher cannot be proven. |
| 11 | 12-18 | **(new)** Two jobs ran concurrently on one branch and the push failed. | **Confirmed** | On `project/mcp-schema-bound-arguments`, `e9da374b-6c85-4830-ba6d-463d15fba529` ("The owner has rejected this branch. Independent…", an orchestrator-style prompt) finished 16:15:35. `0a269348-0375-43c1-9f95-a676270dba90` FAILED at 16:17:02: "Unresolved conflicts remain after onPushConflict()". Its work was pushed to a `rescue/` branch. Same root cause as incident 2. |
| 12 | 12-20 | **(new)** A probe job and two review jobs were routed to a newly added fleet host that could not clone the repository. | **Confirmed**; the submitter of the probe is **unconfirmed** | `129a6506-d720-42ad-84da-747acfea335f` (description `hostname; id -un; nvidia-smi -L; …`) at 00:50, `a9493387-641f-4a04-bb4b-ab317cccabfb` at 01:38 and `3121d03e-dc01-45d1-b5f9-45965f743de1` at 02:33 all FAILED with `Permission denied (publickey)`. A node is given jobs before it has proved it can clone. |
| 13 | 12-20 | **(new)** An implementation job was dispatched against a plan whose status was `proposed`, whose owner questions were unanswered and whose required Maven modules did not exist. | **Confirmed** | `1ed29329-d682-4132-9e23-426ec25d3e3e` (`project/java-mcp-servers`) BLOCKED `missing_resource` after 1 min ($1.24), citing the plan's `status: proposed` and unanswered §8 questions. |
| 14 | 12-20 | **(new, observability)** The harness status line reports the wrong duration, and the token totals cannot be reconciled with the cost. | **Confirmed** (cause unconfirmed) | `11c08598` ran 79 minutes, yet its harness message reads "PRIMARY complete — success in 3s" (08:29:47). `throughput_window` for its workstream reports `coverage: full` but `output: 3221` tokens and 13 turns for $33.37 of spend. The duration is taken from the `duration_ms` of the last `result` object in the CLI output (`ClaudeCodeRunner.parseClaudeNdjson` in `flowtree/agents`); a long session that ends with a short resumed segment, or a subagent's `result` object, would explain it. Not verified. The completed plan `PLAN-20261123-killed-primary-degraded-not-failed.md` added a measured wall-clock fallback there, but only for a signal-like exit with no reported duration, so it does not cover a clean exit that reports a short one. |

Not counted as orchestrator incidents, but they share platform causes: CI auto-review re-ran
on #1382 in loops of 4, 9 and 4 "No quality gate reported a finding" jobs (`workstream_context`
loop summaries), and on #1393 it ran four passes in a row over a test-only branch.

---

## 2. Root causes

Each subsection separates the **platform cause** from the **judgement error**.

### 2.1 SUCCESS means "the process exited cleanly", not "the job delivered" (incidents 1, 6, 7)

**Platform.** The job's status is decided in `CodingAgentJobEvent.statusFor`
(`…/jobs/CodingAgentJobEvent.java`):

- A job that committed nothing and left nothing uncommitted is SUCCESS unless `enforceChanges` was
  set. `GitCommitHandler.handle` logs "Nothing committed in the primary repository" and sets
  `successful = true`.
- `enforce_changes` defaults to `False` in the tool (`workstream_submit_task`'s signature) and to
  off in the controller (`EnforceChangesConfig`). Even when it is set, a job that never commits
  ends DEGRADED, not FAILED (the `isEnforceChanges() && workOutcome().publishedNothing()` branch of
  `statusFor`).
- Change detection uses `git status --porcelain -uall` without `--ignored`
  (`GitOperations.getChangedFiles` → `queryChangedFiles` in `flowtree/base`), so gitignored
  output is never listed. `GitOperations.isExcludedPath` also drops the repository-root
  `target/` explicitly (it matches by prefix, so a module's `target/` is hidden only by
  `.gitignore`). Eighty minutes of output under `target/` cannot be seen.
- A failed PR creation never changes status. `AutoPullRequestPublisher.openPrimaryPullRequest`
  logs a missing token or repository and returns; when `createPullRequestFromCommit` returns no
  URL it simply records none. Nothing it does reaches the job's status.
- The harness knew the job had produced nothing: it said so ("primary phase made no changes") and
  skipped review. It still recorded SUCCESS.
- No submission parameter says what the job is supposed to deliver. A research job, a fix job and
  a probe are judged by the same rule.

**Judgement.** The orchestrator did not set `enforce_changes`, did not tell the job where its
output had to go, and then reported the SUCCESS to the owner without reading what the job had
produced.

### 2.2 No way to say "run B after A", and a flag whose name and refusal text imply one (incidents 2, 11)

**Platform.**

- `queue_behind_inflight` does exactly one thing: it skips the MCP-side collision guard
  (the `if not queue_behind_inflight:` branch of `workstream_submit_task`). It is not sent to the
  controller and causes no waiting anywhere. Its docstring entry says so ("it does not reorder or
  wait, it simply submits now"). Its **name** says "queue", though, and the **collision refusal**
  (`_collision_rejection`) tells the caller: "If the new work must run after the in-flight work,
  resubmit with queue_behind_inflight=true", and repeats it in `next_steps`. The tool's own error
  message points to the wrong fix. That is a platform defect, not just a misreading. The wording
  was specified by the completed plan `PLAN-20261210-submit-collision-guard.md`, which introduced
  both the guard and the flag; F2 reverses that part of it.
- **The controller has no job dependencies.** There is no `after_job_ids`/`depends_on` field. The
  alternatives each fall short:
  - `delay_seconds` is an in-memory timer (`…/api/DelayedJobQueue.submit`, backed by a map of
    `ScheduledFuture`s). It knows nothing about other jobs and is lost on a restart.
  - Tracker `blocked_by` gates only which task a CI planning round may claim (the `_CLAIMABLE`
    predicate and `count_claimable` in `tools/tracker/store.py`). It never gates or submits a job.
  - `completion_listeners` submit a "wake-up" coding job into another *workstream* on every
    terminal status (`CompletionListenerFanout.fanout` → `dispatchToListener`). They are
    workstream-wide, persistent and fire on failure too, so they cannot express "this job, after
    that job succeeded".
  - `self_notify` (`CompletionListenerFanout.fanoutSelf`) wakes the job's *own* workstream once
    when that job finishes, but `workstream_submit_task` accepts it only for shell jobs, and it
    submits a wake-up job rather than releasing a held one.
  - `started_after` skips a submission; it does not wait for anything.
  - What *does* exist is controller-side cancellation. `PullRequestEventHandler` cancels a
    branch's in-flight and pending jobs when its pull request is merged or closed: each job is
    moved to `CANCELLED` by `JobStatsStore.cancelIfInFlight` and then sent through
    `FlowTreeApiEndpoint.completeJob` as a `JobCompletionEvent` with status `CANCELLED`. That
    cancels superseded work; it never holds a job back until another one finishes.
- **There is no per-branch serialization.** `NodeGroup.routeJob` → `findNodeForJob`
  (`…/node/NodeGroup.java`) knows nothing of branches. The only lock is `WorkspaceLock`, an OS
  file lock on the host's clone directory (`…/jobs/WorkspaceLock.java`). Jobs on different hosts
  or accounts are not serialized at all, and if the lock cannot be taken the job runs unlocked
  anyway (its class javadoc: "failures are logged but never abort the job"). Steps 1 and 2 ran under different accounts on
  Mac host B, so the lock never applied. Collisions surface only at push time
  (`GitPushReconciler`), which is how incident 11 ended on a `rescue/` branch.
- On 12-18 the owner also found that `queue_behind_inflight` was accepted while missing from the
  tool's published schema. That is the trigger for the schema-bound-arguments work on #1386.

**Judgement.** The orchestrator believed the flag's name over its docstring, never checked
whether step 4's inputs existed, and resubmitted step 4 on a timer rather than on completion.

### 2.3 The fleet is opaque, and the relay ignores load (incident 3, 12)

**Platform.**

- **The only fleet view is `agent_options`.** It reads `/api/agents` (`…/api/AgentsQueryHandler.handle`)
  and returns one entry per connected *server*, rendered by `…/msg/NodeProxy.toJson`: `address` is the
  peer connection's own address (`NodeProxy.toString`), which is why every server behind the NAT
  shows the same one, and `{busy, labels}` are what the server last reported
  (`…/node/NodeStatusReport.toJson`). `busy` is true if any child node is
  working (`NodeGroup.isWorking`). `labels` are the host group's labels only
  (`NodeGroup.applyHostLabelsToGroup`), not the child nodes'. There are no slots, no queue depth and no
  per-node state. On 12-20 it showed three entries, all at the same NAT address with `null` busy
  and labels, so it could not answer "how many Macs, and which are free".
- `controller_health` returns only `{status, server_time}` (the `/api/health` case of
  `FlowTreeApiEndpoint.serve`).
  `github_list_runners` lists GitHub Actions runners, not FlowTree nodes. `throughput_window`'s
  `busyMsByNode` is history, not current load. There is no `/api/nodes`.
- **Routing:**
  - The controller runs no worker nodes (`FlowTreeController.start` sets `nodes.initial=0`), so a
    job goes to the relay node.
  - The relay forwards it to `Node.getRandomPeer()`. That choice is random and always ignores
    labels. The `Node.weightPeers` field (off by default) would weight the choice by each
    connection's reported activity rating, but no default configuration sets it.
  - The receiving host picks a matching child node (`NodeGroupMetrics.findNodeForJob`). If all of
    its children are busy, the job **waits in that host's queue** while other hosts sit idle.
  - Each node runs one job at a time (the `Node` class javadoc, and the single worker thread its
    constructor starts). `nodes.jobs.max` is queue depth, not concurrency.
- This explains incident 3. The pattern fits steps 1-3 landing on Mac host B: steps 1 and 2 took
  two of its nodes and step 3 waited behind the third. Step 4 meanwhile landed on the idle Mac
  host A. The controller records no routing decision, so this is **consistent with the code but
  not proven by a record**.
- `PendingJob` has no reason field (see `…/controller/PendingJob.toJson`). "Why is this job not
  running?" has no answer anywhere. The javadoc of `AutomaticLabel.describeMachine` says: "The
  controller never sees a worker's labels" (and `flowtree/runtime/docs/node-relay.md` repeats it).
- Nothing checks that a new host can clone the repository before it accepts jobs (incident 12).

**Judgement.** The orchestrator described the fleet to the owner ("waiting for a free Mac", "on
the same Mac") without any tool that could have told it that.

### 2.4 Completion is something the orchestrator has to poll for (incident 4)

**Platform.**

- A job's completion is written to Slack notifiers and to completion-listener wake-up jobs
  (`CompletionListenerFanout.fanout`, and `fanoutSelf` for a shell job submitted with
  `self_notify`). It is never written to the mailbox (`FlowTreeApiEndpoint.completeJob`).
  Both wake-up paths start a new *job*; neither can reach a session that is already running.
- `await_message` (`tools/mcp/manager/messaging_tools.py`) blocks on a workstream mailbox, but
  nothing posts a completion there. The completed plan
  `PLAN-20261127-mailbox-stream-json-delivery.md` delivers mailbox messages into a *job's*
  running session; it does not apply to an interactive client.
- An interactive session cannot be pushed to at all, so its only options are to poll or to
  schedule its own wake-ups. Both happen in the client, where the server can neither see nor
  limit them.
- Nothing ties a fix job to the PR head it is meant to fix. The MCP layer cannot refuse a second
  fix job for a head whose last fix job just finished with no change.

**Judgement.** The orchestrator set up an open-ended polling loop the owner had not asked for, and
on each pass launched work without checking whether the previous pass's job had changed anything.

### 2.5 Ids are accepted on faith (incident 5)

**Platform.**

- `tracker_create_task`/`tracker_update_task` check a `workstream_id` only for workspace *scope*:
  `_require_workstream_in_scope` (called from both tools in `tracker_tools.py`). For an unscoped
  token that is a no-op (its early return in `workspace_map.py`).
- `_merged_branch_refusal` (`tracker_tools.py`) explicitly lets an unknown workstream through:
  `if not ws … return None`.
- The tracker service does not check it either. `_task_field_error` in `tools/tracker/api.py`
  checks only the type, and `workstream_id` is not a foreign key in `tools/tracker/migrate.py`. By
  contrast, `blocked_by` *is* checked (the `blocked_by` loop of `_task_field_error`, with a foreign
  key on the `task_blockers` table).
- On the controller, `WorkstreamRegistrationHandler.resolveOrRegister` silently ignores an unknown
  body `workstreamId` and falls through to `targetBranch`.
- `send_message` (`messaging_tools.py`) puts `job_id` into the URL without checking it.
- `workstream_get_job` forwards any string.
- Prompts are free text. No linter looks for task UUIDs (`prompt_linting.py`,
  `prompt_test_lint.py`). `workstream_submit_task` has no `task_id` parameter, so the link between
  a job and the task it serves lives only inside the prompt.
- `tracker_get_task` refuses an 8-character prefix ("Task not found"). The orchestrator therefore
  holds prefixes from listings but needs full ids to act, and it filled the gap by inventing the
  rest of the id.

**Judgement.** The orchestrator wrote ids from memory instead of copying them from a tool result.

### 2.6 Submissions tied to a task never check whether the task still needs doing (incidents 6, 10, 13)

**Platform.**

- `workstream_submit_task` takes no `task_id`. It cannot see that a task is closed, that its PR
  has merged, that the same task's last job ended BLOCKED `already_done`, or that the target
  branch's last job ended BLOCKED on a guardrail no agent can lift (incident 10).
- The guards that do exist do not cover this case:
  - the archived-workstream refusal (in `workstream_submit_task`);
  - the in-flight collision guard;
  - tracker `_merged_branch_refusal`, which applies only to ready-slot links;
  - `TaskCloseOutReconciler`, which closes tasks *after* a merge.
- Nothing reads a plan document's `status:` before dispatching an implementation (incident 13).

**Judgement.** The orchestrator did not check master before launching. A "does it still
reproduce" check needs judgement only in part; most of it is a mechanical lookup.

### 2.7 A "merge master into the PR" job is structurally a no-op (incident 7)

**Platform.**

- Job setup merges `origin/<base>` *before* the pre-work HEAD is recorded
  (`GitRepositorySetup.synchronize`, called from `prepare`, runs before
  `GitTamperingDetector.recordPreWorkState` in `GitManagedJob.run`), so the merge is part of the
  baseline.
- `GitCommitHandler.handle` pushes only when the agent's staged work produced a commit. A job
  whose only effect is "bring master in" therefore pushes nothing and reports SUCCESS.
- If the agent runs `git merge` itself, `GitTamperingDetector` reverts it as unauthorised commits
  (its `detect` and `revert` methods).
- Dependent repositories are the one place where a base-sync merge *is* pushed
  (`GitCommitHandler.recordSyncedDependent`).
- So an operation the orchestrator needs often ("refresh this PR against master") cannot be
  expressed through a job, and when it is attempted it is reported as success.

**Judgement.** The orchestrator relayed the SUCCESS without checking the PR head.

### 2.8 Bulk GitHub reads go through a per-PR proxy with one shared credential (incident 8)

**Platform.**

- **Jobs have no GitHub token.** Nothing injects `GH_TOKEN`/`GITHUB_TOKEN` into a job, and the
  per-job GitHub App installation tokens are still a proposal (`docs/plans/GITHUB_APP_CREDENTIALS.md`).
- **Every GitHub read goes through the controller.** It holds one personal access token per org
  (`GitHubProxyHandler`), so a single research job's 3,300 calls draw on the same GitHub quota as
  CI tooling and every other agent.
- **The proxy handles GitHub's limits poorly:**
  - It has no GitHub-aware backoff. A 403 or 429 is passed back as text
    (`_github_proxy_request` in `tools/mcp/manager/github_api.py`).
  - It has no bulk endpoint. `github_list_open_prs` (`github_tools.py`) makes one unpaged call,
    and reviews and comments are per-PR only. The controller's own
    `listPullRequestsByRepo` (`state=all&per_page=100`) is not exposed as a tool.
- **ar-manager's only limiter is inbound.** `RateLimitMiddleware` (`tools/mcp/manager/auth.py`) allows
  `RATE_LIMIT` requests a minute per key (`tools/mcp/manager/config.py`: the `AR_MANAGER_RATE_LIMIT`
  environment variable, default 60), where the key is the first 16 characters of the bearer
  token. Every subagent of one job shares that job's token, so 19 subagents shared one
  60-per-minute bucket, and the same bucket throttled the job's `memory_store` and
  `send_message` calls. A refused request already gets HTTP 429 with a `retry-after` header.
- **That key is already per job.** A job token has the form `armt_tmp_<hmac>:<payload>`, and the
  HMAC covers the workstream id, job id and expiry (minted by the controller in
  `…/api/SecretsRequestHandler`, and by ar-manager's `_mint_temp_token` in the same format), so its
  first 16 characters (`armt_tmp_` plus 7 HMAC characters) differ from job to job. One job's
  burst therefore cannot throttle another job. Static tokens are the exception: every caller
  holding the same static token, for example every orchestrator session, shares one bucket.
- **Nothing durable survives a job except commits, memories, mailbox messages and tracker
  artifacts.** The clone is stashed or `clean -fd`'d on reuse (`GitRepositorySetup.prepare` and
  `wipeWorkingTree`). A long research job has nowhere to put intermediate results except the git tree.

**Judgement.** The orchestrator scoped a job that needed thousands of GitHub reads without
checking how those reads would be served, and the job then fanned out to 19 subagents.

### 2.9 PRs merge without being re-validated against the master they land on (incident 9)

**Platform.**

- #1394 and #1350 each passed CI against the master of their last run. They merged 14 minutes
  apart, and neither was re-run on top of the other.
- There is no merge queue or "re-validate on current master" requirement.
- The fix sat on a `ci/` branch for 15 hours behind an unrelated PR (#1382). The CI-file lock
  meant no agent on another branch could carry it, which is correct, but nothing escalated "master
  is red" as its own fix-and-merge task.

**Judgement.** The orchestrator asked for #1394 while #1350, which touched the same script, was
still open, and did not flag the overlap. This root cause belongs mainly to CI. The fix is listed
for completeness and would land on a `ci/` branch.

### 2.10 Nothing bounds what one orchestrator session can spend (incidents 1, 4, 8)

**Platform.** Per-job `max_turns`/`max_budget_usd` are capped by the workstream's ceiling
(`ResourceLimitOverrides.applyTo`). There is no per-caller or per-session budget, no limit on jobs
in flight per caller, and no submission-rate cap. `RateLimitMiddleware` (60 requests a minute per
key by default, §2.8) is the only throttle, and it counts every tool call alike rather than
submissions or spend. The other submit-time checks limit what a single job may run, not how many jobs a
caller may start: `execution_limits.py` refuses broad test runs in `post_completion_command` and
the prompt, and `test_submit_resource_limits.py` covers forwarding of the per-job `maxTurns` and
inactivity-timeout values and the controller's report of clamped limits (`maxBudgetUsd` is
clamped too, but only the module docstring mentions it; no test exercises it).

### 2.11 Existing plans this one builds on or overlaps

Read these before implementing any stage. Each one already decided something this plan touches:

| Plan | Status | Relation to this plan |
|------|--------|-----------------------|
| `PLAN-20261210-submit-collision-guard.md` | completed | Introduced the collision guard and `queue_behind_inflight`, including the refusal text §2.2 objects to. F2 removes the flag and rewrites the text, so it partly reverses that plan's decision. |
| `PLAN-20261204-pr-dependency-hold.md` | in-progress | Lets a PR declare that it depends on another open PR, holds auto-review dispatch while it waits, and re-runs it when the dependency merges. It overlaps F3's "do not re-dispatch into a known block" rule and F11's re-validation. The two should share one hold mechanism rather than add two. |
| `PLAN-20261126-flowtree-host-nodes.md` | in-progress | Makes containers a node kind inside one host server. That changes what a "node" and a "host" are, which F7's per-node status, host identity and admission test are defined in terms of. F7 should be designed against that plan's node model, not today's one-server-per-container layout. |
| `PLAN-20261123-killed-primary-degraded-not-failed.md` | completed | Grades a killed primary by what it delivered, and added the measured wall-clock fallback in `ClaudeCodeRunner.parseClaudeNdjson` (incident 14). F1 extends the same principle ("grade by what was delivered") to every job. |
| `AGENT_JOB_END_TO_END_VERIFICATION.md` | in-progress | Specifies live, unmocked verification for agent jobs. The live acceptance criteria in §6 belong in the same harness, not in a second one. |
| `PLAN-20261127-mailbox-stream-json-delivery.md` | completed | Delivers mailbox messages into a running *job* session. F3's inbox for interactive sessions is separate from it (§2.4). |
| `GITHUB_APP_CREDENTIALS.md` | proposed | Per-job GitHub App tokens, the long-term answer to incident 8 (F10). |
| `RUNNER_FLEET_MONITORING.md` | in-progress | Covers GitHub Actions runners, not FlowTree nodes. It is not a substitute for F7, despite the similar name. |
| PR [#1386](https://github.com/almostrealism/common/pull/1386) (`project/mcp-schema-bound-arguments`) | open, not merged | Binds every MCP tool's arguments to its published schema (`tools/mcp/common/schema_bound.py` on that branch; absent from master). F2 (refusing `queue_behind_inflight` at the boundary), F4 (wiring `require_existing` into the boundary), §5.1 (the action-log wrapper) and the Stage 0 and Stage 2 acceptance criteria all assume it has landed. See open question 15. |

---

## 3. Structural fixes, ranked by failure removed

The ranking counts the incidents each fix makes impossible (not merely less likely) and weighs
them by cost: incident 1 at $32.68, incident 9 at 16 hours of red master for every branch.
Each fix states what becomes **impossible**, what it only **discourages**, and how the
owner's suggested example holds up.

### F1. Declared deliverable contract, with SUCCESS earned rather than defaulted (incidents 1, 7; part of 2 and 6)

**Owner example evaluated:** "`enforce_changes` or a declared-deliverable contract, required for
planning and research jobs; mark a job that produced none as failed." Adopt the contract, not the
flag. `enforce_changes` only re-runs the job and ends DEGRADED. It cannot say *what* was supposed
to come out, and making a boolean mandatory just teaches callers to pass `true`.

**Design.**

- `workstream_submit_task` gains a **required** `deliverable` argument. It is a closed enum that
  becomes a field on `CodingAgentJob`/`CodingAgentJobFactory`/`CodingAgentJobCodec`, and it is
  threaded through every layer per `flowtree/CLAUDE.md`:
  - `commit` — at least one commit pushed to the target branch.
  - `commit:<path-glob>` — a pushed commit that touches files matching the glob. This is how a
    research or planning job is told that its output is
    `docs/plans/hpc-enforcement/**`.
  - `artifact:<task-id>` — a tracker artifact added to that task during the job. The task id is
    validated (F4).
  - `pr` — a pushed commit *and* an open PR. PR-creation failure then fails the job.
  - `base-sync` — the branch's remote head must contain the base head (F8).
  - `report` — the job is expected to change nothing. Its deliverable is its `job_report_blocked`
    or `send_message` result. This is the one deliverable the controller cannot check against the
    remote, so it is a weaker contract: a job that declares `report` is never FAILED for
    publishing nothing. The submit API has no job-kind field, so nothing yet restricts `report` to
    probe jobs; any submission may declare it. What bounds it is visibility: the deliverable is
    recorded on the job and in the action log (§5), and the weekly audit (§5.4) counts `report`
    jobs per submitter. Whether `report` should be refused for orchestrator tokens, or reserved
    for an explicit probe permission, is open question 3; until it is answered, declaring
    `report` is how a submitter opts out of the check, and the audit is how that is seen.
- The controller checks the deliverable **after publishing**, against the remote, not the agent's
  word:
  - A job that exits cleanly without its deliverable is **FAILED** with
    `deliverableMissing=<kind>`. It is never SUCCESS or DEGRADED.
  - `JobWorkOutcome` gains a check for files written under ignored paths (`git status --ignored`
    restricted to the job's run). Its failure message names them, so an 80-minute `target/`-only
    job says so.
- The deliverable is shown in `workstream_get_job` and in the action log.

**Makes impossible:**

- a research job that wrote only to `target/` being reported as SUCCESS;
- a "merge master" job that pushed nothing being reported as SUCCESS;
- a PR-required job whose PR failed to open being reported as SUCCESS.

**Does not make impossible:** a job that commits *something* useless. That remains a review
question.

### F2. Job dependencies as a first-class submit parameter, branch serialization by default, and the misleading flag removed (incidents 2, 11)

**Owner example evaluated:** `after_job_ids`. Adopt it, with the semantics stated precisely.

**Design.**

- `after_job_ids: str` (comma-separated full job ids) plus
  `after_condition: "success" | "terminal"` (default `"success"`).
  - The controller holds the job in a new **WAITING** state, persisted in `JobStatsStore` rather
    than in memory as `DelayedJobQueue` is.
  - It releases the job when every predecessor reaches the condition.
  - If a predecessor ends in a status that does not satisfy the condition, it cancels the job
    with `dependencyFailed=<jobId>:<status>`. The cancellation reuses the existing path
    (`JobStatsStore.cancelIfInFlight`, then `completeJob` with `CANCELLED`, as
    `PullRequestEventHandler` does) rather than adding a second one, so completion listeners and
    F3's inbox see it like any other terminal status. A WAITING job was never dispatched, so the
    fact that this path sends no signal to a worker does not matter here.
  - **Reusing that path needs `JobStatsStore` changes, not just a new status value.** Every
    "not finished" query in the store names `SUBMITTED` and `STARTED` explicitly, so a new
    `WAITING` value is invisible to all of them unless each is widened:
    - `cancelIfInFlight` updates only `WHERE … completed_at IS NULL AND status IN ('SUBMITTED',
      'STARTED')`. A WAITING row would not match, the call would return `false`, and no
      CANCELLED event would be sent. The predicate has to include `WAITING`.
    - `PullRequestEventHandler` finds the jobs to cancel through `getActiveJobs` (`status =
      'STARTED'`) and `getPendingJobs` (`status = 'SUBMITTED'`). A job WAITING on a branch whose
      PR merges would be left behind and later released onto a merged branch. One of those
      listings (or a new `getWaitingJobs`) has to return it; the same listings feed the Slack
      and `StatsQueryHandler` views of a workstream's queue.
    - `getActiveWorkstreams` and the `WeeklyStatsAggregator` queries treat any status `NOT IN
      ('STARTED', 'SUBMITTED')` as finished, so they would count a WAITING job as completed.
    - The alternative, storing a WAITING job as `SUBMITTED` with a separate hold column, avoids
      those edits but is worse: `FlowTreeApiEndpoint.recoverPendingJobs` re-dispatches every
      `SUBMITTED` row after a restart, which would release held jobs early (the exact failure
      the persisted state is meant to prevent), and `LostJobRecovery` would escalate a long wait
      as a lost job. Either both of those learn to skip held rows or a distinct status is used;
      the plan prefers the distinct status. See open question 16.
  - Cycles are impossible, because a job can only depend on jobs that already exist.
  - The release check runs in `completeJob`, next to `CompletionListenerFanout`.
- `after_job_ids` combines with F1: step 4 of the HPC work would have declared
  `after_job_ids=<1,2,3>` and `after_condition=success`, and each of steps 1-3 would have had to
  deliver `commit:docs/plans/hpc-enforcement/**`. The step-4 BLOCKED and its $0.69 could not have
  happened.
- **One active job per branch, enforced by the controller.**
  - Dispatch refuses to start a job whose target branch already has a non-terminal job
    (SUBMITTED, WAITING or STARTED) that was submitted earlier, anywhere in the fleet. Jobs on one
    branch start in submission order (FIFO), so a later job cannot overtake a queued earlier one.
    A held job is stored in the same persisted WAITING state as an `after_job_ids` job, with
    `waitReason=branch-busy:<jobId>` (see F7), so `recoverPendingJobs` does not re-dispatch it
    after a restart. It is released when that job reaches a terminal status.
  - This replaces the host-local `WorkspaceLock` as the correctness mechanism; the lock stays as a
    local safety net.
  - An explicit `concurrent_on_branch=true` exists for the rare case of jobs that are known to
    touch disjoint files. It appears in the action log, and the controller records it.
- **Remove `queue_behind_inflight`.** Its replacements are `after_job_ids` (sequence after
  in-flight work) and `concurrent_on_branch` (run alongside it). The collision refusal text names
  `after_job_ids=<the in-flight ids>` and nothing else. With the schema-bound arguments from #1386,
  a caller still passing the old name is refused at the boundary.
- `delay_seconds` stays as a plain timer, renamed in its docstring to make clear that it is not a
  dependency, and is persisted.

**Makes impossible:**

- "sequential" jobs running in parallel;
- a dependent step starting before its inputs exist;
- two jobs racing to push one branch (unless `concurrent_on_branch` is set explicitly and
  recorded);
- the guard's own error message recommending the wrong flag.

### F3. Completion events delivered to the orchestrator, and fix jobs keyed to a PR head (incidents 4, 10)

**Owner example evaluated:** "event-driven completion notifications instead of polling". Adopt it,
noting that an interactive client session cannot be pushed to. The fix is a blocking receive the
session waits on, plus a server-side rule that makes repeated launches pointless.

**Design.**

- **Every terminal job status is posted to the submitter's mailbox.** The *submitter* is the
  `submittedBy` identity from F6.
  - Events are stored durably **per job id**, not in a consumable per-submitter inbox. The MCP
    session id in `submittedBy` cannot isolate sessions: ar-manager runs stateless HTTP
    (`startup.py` sets `stateless_http`), so the transport neither issues nor validates that
    header, a client may omit it or reuse another session's value, and every session that omits
    it collapses to one identity. Reading an event therefore never consumes it: each
    `await_job_events` call names the job ids it waits on and returns their events, so sessions
    sharing one static token (F9) cannot take each other's events.
  - **Reading an event is bound to job ownership.** Not consuming events only stops sessions
    taking each other's events; on its own it would let any valid token read any job whose id it
    learns. Each job record therefore stores `submitterLabel`, the verified token label of the
    credential that submitted it: set by ar-manager from the token it authenticated, or by the
    controller from the credential that authenticated a direct `/api/submit`, never from the
    body's `submittedBy`. `await_job_events` returns events only for named jobs whose
    `submitterLabel` equals the caller's verified token label; a job token may read only jobs of
    its own workstream; only a token with an explicit operator scope reads any job. A named job
    the caller may not read is reported as `unknown-id`, exactly like a job that does not exist,
    so the answer does not reveal that the id is real. The session id plays no part in the check.
    The message carries
    `{jobId, status, deliverable, deliverableMet, commitHash, prUrl, blockedCategory, cost}`.
  - It is posted from `completeJob`, next to `CompletionListenerFanout`.
- **A new tool, `await_job_events(job_ids, timeout_seconds)`, blocks on that inbox.** It is built
  like `await_message` (short controller long-polls, `timed_out=true`, and a 1500 s cap for job
  sessions). It returns when any named job finishes. The orchestrator's loop becomes "submit, then
  await", with no self-scheduled polling.
- **Fix jobs are keyed to a PR head.**
  - A submission that names `pr_head_sha` (required when the prompt is a fix or review of a PR,
    detected by a `kind=pr-fix` argument) is refused when a job for the same `(branch, head)`
    already finished without moving the head. The refusal reads: "the last fix job for this head
    changed nothing; investigate before re-launching".
  - A submission to a branch whose latest job ended BLOCKED with `guardrail` or
    `missing_resource` is refused until the head moves or the owner acknowledges, via an
    `acknowledge_blocked_job_id` argument that is recorded. This closes incident 10.
- **A limit on self-scheduled checks** is applied in the client and is covered under F9, because
  the server cannot see wake-ups.

**Makes impossible:** a third job on the same head after two that changed nothing, and
dispatching into a known guardrail block without an explicit, recorded acknowledgement.

**Only discourages:** an orchestrator that polls anyway. F9's client hook can cap it.

### F4. Every id argument validated against a real record (incidents 5a, 5b; protects F2 and F3)

**Owner example evaluated:** adopt in full, extended to ids inside prompts.

**Design.**

- **One `require_existing(kind, id)` helper in ar-manager** for `workstream`, `job`, `task`,
  `project`, `release` and `pr`. It refuses unknown ids with "unknown <kind> id <value>; copy ids
  from a tool result". It refuses **prefixes** with "ambiguous prefix" and lists the matches.
  - It applies to every argument whose name ends in `_id`/`_ids`, and is wired into the
    schema-bound boundary (#1386) so a new tool cannot forget it.
  - Since an argument named `*_id` without a declared kind fails startup, as the schema-binding
    rule does, a new tool cannot leave its ids unchecked.
- **The tracker service refuses an unknown `workstream_id`**: `api.py` and the store check it
  against the controller's workstream list. This catches callers that bypass ar-manager.
  `_merged_branch_refusal`'s `if not ws: return None` becomes a refusal.
- **The controller's `resolveOrRegister` refuses an unknown body `workstreamId`** instead of
  falling through to `targetBranch`.
- **The submit tool checks ids the prompt names beside the words "task", "job" or
  "workstream"** (`id_guard.prompt_references`). A UUID elsewhere in the prompt (a test fixture,
  an external id, data under analysis) is left alone.
  - Each such full id must resolve to a record of that kind. An unresolved one is refused with
    the nearest real id that shares its prefix.
  - Each such prefix is refused with the full id it expands to, or with the matches if it is
    ambiguous. The prompt is never rewritten: the submitter corrects it.
  - The `task_id` argument (F5) makes the job's task explicit, so the prompt no longer has to
    carry it.
- `tracker_get_task` accepts a unique prefix, so tools stop forcing callers to invent the rest of
  an id.

**Makes impossible:** a task linked to a non-existent workstream, and a job prompt that names a
non-existent task id.

### F5. Preflight for submissions tied to a task (incidents 6, 10, 13)

**Owner example evaluated:** "check whether this is already done". This can be made mechanical for
the lookups, but not for "is the defect still present", which needs a run. The design splits the
two.

**Design.**

- **A `task_id` argument on `workstream_submit_task`.** It becomes a job field, threaded through
  every layer. A prompt that mentions a tracker task (detected as in F4) without `task_id` is
  refused.
- **Mechanical preflight**, run by the MCP layer and again by the controller. The job is refused
  when any of these holds:
  - the task is closed;
  - the task's linked workstream has a merged PR newer than the task's last update;
  - the task's last job ended BLOCKED `already_done`;
  - the task carries a `plan` artifact or names a plan document whose header is not `approved` or
    `in-progress` (incident 13).

  Each refusal names the record that caused it.
- **A reproduce-first phase for `kind=fix` jobs.**
  - If the task carries a `reproduction` artifact (a test selector within the existing caps, or a
    command), the job's first phase runs it on the base branch before the primary phase.
  - If it passes, the job ends `ALREADY_DONE` (a terminal status distinct from SUCCESS and
    BLOCKED) for the price of one test run rather than a primary session.
  - The tracker gains the `reproduction` artifact type. Tasks created by auto-resolve already
    name their failing test, so they can carry it.

**Makes impossible:** launching against a closed or already-resolved task, or against an
unapproved plan.

**Makes cheap but not impossible:** launching a fix for a defect master has already fixed when the
task has no reproduction.

### F6. Orchestrator action log, submitter identity, and recorded refusals (observability; all incidents)

See §5 for the full design. In short, every ar-manager tool call is recorded server-side with its
arguments and outcome, every job carries `submittedBy`, and every refusal is a record. This ranks
sixth because it *prevents* nothing by itself. It is still a prerequisite for measuring whether
F1-F5 work, and for the weekly audit.

### F7. A fleet-status tool, a reason for every waiting job, busy-aware routing, and host admission (incidents 3, 12)

**Owner example evaluated:** "a fleet-status tool". Adopt it. A tool alone does not fix the routing
that caused the wait, so the design also changes routing.

**Design.**

- **Servers report per child node:** `{nodeId, host, kind, labels (including automatic and
  container labels), state: idle|busy|draining, currentJobId, queuedJobIds}`. This extends
  `NodeStatusReport` and the `Message.ServerStatus` peer message. The controller keeps the last report per node with its age,
  and identifies each server by a host identity, not by the connection's source address. Today
  every server behind the NAT shows as `/192.168.65.1`.
- **A new tool, `fleet_status()`** (read-only, safe for agents), lists hosts → nodes with labels,
  state, current job, queue and report age. For each SUBMITTED or WAITING job it gives
  `waitReason`, one of:
  - `no-node-matches-labels:<labels>`
  - `all-matching-nodes-busy:<nodes>`
  - `queued-on:<node>-behind:<jobId>`
  - `branch-busy:<jobId>` (F2)
  - `waiting-for:<jobIds>` (F2)
  - `delayed-until:<t>`
- **`waitReason` is also returned by `workstream_get_job`** for a SUBMITTED or WAITING job.
- **Busy-aware relay.** The relay forwards to a peer that has an idle node matching the job's
  labels, falling back to the shortest queue. Today it picks a uniformly random peer (§2.3).
  Turning on the existing `weightPeers` is not enough by itself, because it weights by a
  per-connection activity rating and still ignores labels; the per-node reports above are what
  the choice has to read. A job must never wait on one host while a matching node elsewhere is
  idle.
- **Note (later plan).** The owner has since ruled that the FlowTree platform must not depend on
  the controller. [PLAN-20261224-flowtree-controller-separation.md](PLAN-20261224-flowtree-controller-separation.md)
  proposes the busy-aware relay as a platform fix (its A6 and M9) and questions peer-status
  fields that only the controller reads (its M3 and B5 questions 2 and 12). Settle this item
  against that plan before implementing either.
- **Host admission.** A server joins the dispatchable pool only after a self-test: clone the
  primary repository read-only, then report the result. A host that fails it reports
  `state: quarantined` with the error, and is never sent jobs.

**Makes impossible:**

- a job waiting behind a busy host while a matching node is idle elsewhere;
- jobs being sent to a host that cannot clone;
- the orchestrator having no tool from which to state the fleet's state. Its description can then
  be checked against `fleet_status` in the action log.

### F8. Base-sync as an operation that publishes (incident 7)

**Design.**

- **A new tool, `branch_sync_with_base(workstream_id)`**, performed by the controller,
  not by an agent job. It takes a workstream id only: the id is validated (F4), scope-checked
  and refused for an archived workstream exactly as the other branch-writing tools are, and the
  branch is that workstream's default branch, so the tool cannot publish to a branch outside the
  caller's scope. It merges `origin/<base>` into the branch using the existing
  `GitPushReconciler` merge path.
  - If the merge is clean, it pushes and returns the new head.
  - If it conflicts, it submits a `push-conflict-resolution` job with `deliverable=base-sync`.
- **Inside a job**, a clean setup merge that the agent leaves untouched is pushed when the job's
  deliverable is `base-sync`. Dependent repositories already do this in `recordSyncedDependent`,
  and that path is reused for the primary repository.

**Makes impossible:** "merged master locally, pushed nothing, SUCCESS".

### F9. Per-session budget, concurrency and rate guardrails (incidents 1, 4, 8)

**Owner example evaluated:** adopt it. It applies to the token that identifies an orchestrator
session, not to individual jobs, which already have caps.

**Design.**

- **Controller-side limits per authenticated submitter**, set by the owner in workspace config.
  The `submittedBy` body field is attribution only and is never an enforcement key: `/api/submit`
  stores whatever the body carries without authenticating it, and the MCP session id inside it
  is chosen by the client. Limits key on the identity the controller derives from the request's
  own credential (the verified token label behind ar-manager, or the direct submitter's
  credential); a body value that disagrees with it is recorded, not trusted. The defaults
  are open questions (§7):
  - a rolling 24-hour spend ceiling, computed from job costs in `JobStatsStore`;
  - the most jobs in flight at once;
  - the most submissions per hour;
  - the most jobs per PR head (F3).

  `/api/submit` refuses with the exact limit and the current value. Exceeding a limit needs a
  short-lived approval token that only the owner can mint, through Slack or the operator
  endpoint, and the approval is logged.
- **Per-caller inbound rate.** The ar-manager limiter keys on the authenticated caller (the job id
  for a job token whose signature verifies; for a configured static token, its digest plus the
  MCP session id that §5.1 records as part of `caller`) rather than a token
  prefix. The session id is chosen by the client, so each session request also counts against a
  token-wide bucket of four times the per-caller limit, which rotating session ids cannot exceed.
  Every other request (an unknown token, a forged job token, no token) is keyed by source
  address, because a key taken from unverified input lets a token guesser open a fresh bucket per
  request. For job tokens this changes little, because the prefix is already unique per job
  (§2.8); what it adds is a separate bucket per orchestrator session instead of one per shared
  static token, and a key that does not depend on the token's encoding. The 429 and its
  `retry-after` header already exist; the change is that the MCP tool result the agent sees
  carries them as a structured `rate_limited` result. A job's subagents share the job's budget
  by design.
- **Per-job outbound GitHub budget, enforced by the proxy.** The proxy honours GitHub's
  `x-ratelimit-remaining`/`retry-after` and returns a structured `rate_limited` result instead of
  an error string.
- **Client-side cap on self-scheduled wake-ups.** An orchestrator-environment hook on the client's
  scheduling tool refuses more than N wake-ups per owner instruction. This is the one guardrail
  that must live in the client, because the server cannot see the call. The hook is a
  `.claude/hooks/` change and lands on a `ci/` branch.

**Makes impossible:** an unbounded spend or fan-out from one session without a recorded owner
approval.

### F10. Bulk GitHub history and durable scratch for research jobs (incident 8; part of 1)

**Owner examples evaluated:** both are adopted. The export removes the need for the large fan-out.
Scratch storage removes the incentive to keep work in `target/`.

**Design.**

- **A new tool, `github_history_export(repo, since, until, include=[prs, reviews, review_comments, issue_comments])`**:
  - The controller pages GitHub's repository-wide endpoints (`pulls?state=all`,
    `pulls/comments?since=`, `issues/comments?since=`) at its own pace, in the background.
  - Top-level reviews have no repository-wide REST endpoint (`GET /pulls/{pr}/reviews` needs a
    PR number). `reviews` is therefore read through GraphQL, a page of PRs with their
    `reviews` connection per query; the call-count estimate below covers the REST endpoints,
    and the GraphQL pages add roughly one call per 50 PRs.
  - The result is stored as a job-readable asset (NDJSON) and the tool returns an asset id.
  - About 1,100 PRs take roughly 30-40 paged calls instead of about 3,300 per-PR calls.
  - The export is cached per `(repo, window)`, so a second research job pays nothing.
  - It depends on the asset upload work already in the tracker ("Upload files as assets with
    identifiers that tracker artifacts and workstream memories can link to", open, stage `ready`),
    or on a controller-local store if that is not ready.
- **Durable scratch.**
  - Each job gets a controller-held, size-capped scratch store keyed by
    `(workstream, job)`. It is read and written through `scratch_put`/`scratch_get`, and later
    jobs on the same workstream can list it.
  - It is retained for 14 days, and it is **not** a deliverable: F1 still requires the declared
    output.
  - This gives a long research job somewhere other than the git tree to put partial results, and
    gives the next step something it can depend on (`after_job_ids` plus `scratch_get`).
- **Per-job GitHub App installation tokens** (the existing proposal) remain the long-term answer
  for read-heavy jobs. They are listed as a dependency, not designed again here.

### F11. Re-validate a PR on current master before merge (incident 9; CI scope, `ci/` branch)

**Design.**

- **Re-check before merge.** The `ci: ready for review` label is re-evaluated when master moves.
  A PR whose last green run predates the current master head loses the label until a run on a
  merge with the current master passes. GitHub's "require branches to be up to date", or a merge
  queue, does this natively.
- **Red master becomes its own task.** When master's own CI goes red, the controller files a
  master-blocking task, stages a job on a `ci/` branch when the failure is under the CI-file lock,
  and the orchestrator's F3 inbox receives it.

This is listed last because it is CI work, outside the MCP and controller. It would still have
prevented the most expensive incident in the period.

### Ranking summary

| Rank | Fix | Incidents made impossible | Incidents made cheaper or visible |
|------|-----|---------------------------|----------------------------------|
| 1 | F1 deliverable contract | 1, 7 | 6 |
| 2 | F2 dependencies and branch serialization | 2, 11 | — |
| 3 | F3 completion events and head-keyed fix jobs | 10 | 4 |
| 4 | F4 id validation | 5a, 5b | — |
| 5 | F5 task preflight and reproduce-first | 6 (with a reproduction), 13 | 6 |
| 6 | F6 action log and `submittedBy` | — | all; makes 3, 4, 10, 12 provable |
| 7 | F7 fleet status, busy-aware routing, admission | 3, 12 | — |
| 8 | F8 base-sync operation | 7 | — |
| 9 | F9 session budget and rate guardrails | — | 1, 4, 8 bounded |
| 10 | F10 bulk export and scratch | — | 8, 1 |
| 11 | F11 re-validate before merge | 9 | — |

---

## 4. What stays a judgement error

Some failures in the period need judgement that no tool can enforce. Each item names the record
that will expose it:

- **Describing the fleet or a job's outcome to the owner without having read it.** After F6 and
  F7, every such statement can be checked against a `fleet_status` or `workstream_get_job` call
  in the action log. The weekly audit (§5.4) flags owner-facing claims with no supporting read in
  the preceding minutes.
- **Requesting a change that overlaps an open PR** (incident 9). F11 contains the damage. The
  audit flags submissions whose prompts name files touched by another open PR.
- **Scoping a job without checking how its inputs will be served** (incident 8). F9 and F10 bound
  the cost and make the cheap path exist.

---

## 5. Observability: the orchestrator action log

### 5.1 What is recorded

**One record per ar-manager tool call**, written server-side by a single wrapper on the tool
registry (the schema-bound boundary from #1386), not by per-tool `_audit` calls. A tool that is
not wrapped fails startup. Each record has:

- `ts_start`, `ts_end`, `latency_ms`
- `caller`: the token label (`tmp:<ws>/<job>` for a job; the static token's label for an
  orchestrator), the MCP session id from the transport header, and the client address
- `tool` and `arguments`: the full arguments after schema stripping, with secret-bearing
  arguments redacted by declaration, never by pattern. Prompts are stored in full in the job
  record and in the log by hash plus a head of at most 2 KB and at most half the prompt, so a
  short prompt is never kept whole.
- `outcome`: `ok` / `refused` / `error`; for refusals, the refusal code (`collision`,
  `unknown-id`, `preflight:task-closed`, `budget`, …); the ids **created** (job id, task id,
  memory id); and the ids **read**
- `job_ids_affected`, so the log can be joined to job records

**One record per submission refusal at the controller** (`/api/submit`), so a caller that
bypasses ar-manager is still recorded.

**`submittedBy` set on every job** from the caller identity, and shown in `workstream_get_job` and
`workstream_context`. It is attribution, not authentication: its token label is verified by
ar-manager, but its session suffix is client-chosen and a direct `/api/submit` caller can write
any value, so no isolation (F3) or limit (F9) may key on it. Job records also gain `node`, `requiredLabels`, `deliverable`,
`deliverableMet`, `task_id`, `after_job_ids` and `promptSha256`.

**Client-side tool calls.** A `PostToolUse` hook in the orchestrator's environment posts every
tool the server cannot see (scheduling, local shell, file writes) to the same log through an
append-only endpoint, tagged `source=client`. Server records are authoritative. Client records
are best-effort and are marked as such.

### 5.2 Where it lives

The log is an append-only table in the controller's stats database next to `job_timing`, written
by ar-manager over the operator API. ar-manager keeps a local file buffer, so the log survives
controller restarts and records outages as gaps. Records are retained for 90 days. There is no
delete endpoint. Reading is through `action_log_query(caller, tool, since, until, outcome,
job_id)`, which is read-only and excluded from coding-agent allowlists except for the audit
workstream.

**Access and retention.** The log holds prompt excerpts and arguments that can carry sensitive
repository text, so:

- Reading is limited to people and the audit workstream: `action_log_query` refuses every job
  token. A workspace-scoped static token sees only records whose caller or affected workstream is
  in its workspaces.
- Only arguments declared secret-bearing are redacted; prompts are stored by hash plus a head of
  at most 2 KB and at most half the prompt, never in full, in the log.
- Records are kept 90 days (question 8) and then deleted by the retention sweep, the only
  deletion path.

Stage 0's acceptance includes a leakage check: a job token and a token scoped to another
workspace each call `action_log_query` and are refused or see none of the records.

### 5.3 What it makes answerable

| Question that had no answer during this investigation | Answer after §5 |
|------------------------------------------------|-----------------|
| Which of #1382's 36 jobs did the orchestrator launch? | `submittedBy` on each job |
| Was the HPC resubmission refused, and with what text? | `outcome=refused, code=collision` record |
| What workstream id did the task link carry before it was cleared? | the `tracker_create_task` arguments |
| What did the fleet look like when the orchestrator said "waiting for a free Mac"? | the `fleet_status` result logged nearest that time, or the absence of any such call |
| How many self-scheduled checks were there, and what did each launch? | client-side records, joined to the submissions that followed |

### 5.4 The weekly audit job

A standing workstream (`kind: standing`) runs a weekly job whose deliverable is
`commit:docs/qa/orchestrator-audit/**`, one dated report per week. It replays the log for the
week and evaluates **mechanical rules**, each with a count and examples:

1. **Delivered nothing.** A job that ended SUCCESS with `deliverableMet=false`. Before F1 this is
   every SUCCESS with no commit. After F1 such a job is FAILED by construction, so a non-zero
   count means the post-publish check was bypassed; the rule then also reports the count of
   `deliverableMissing` failures per caller.
2. **Concurrent jobs on one branch.** Two jobs on the same branch with overlapping
   STARTED→terminal intervals, without `concurrent_on_branch`.
3. **Ids that do not resolve.** An id in any argument or prompt that does not resolve. After F4
   this should be zero, and a non-zero count means a bypass.
4. **Submissions on stale tasks.** A submission whose `task_id` was closed, or whose last job was
   `already_done`.
5. **Repeated jobs on one head.** More than one job per `(branch, head)` that left the head
   unchanged.
6. **Unread claims.** A statement to the owner with no `workstream_get_job`/`fleet_status` read of
   the subject in the preceding 15 minutes. This needs the client-side records.
7. **Polling.** Self-scheduled wake-ups per owner instruction, and the jobs they launched.
8. **Spend.** Spend per caller per day against the F9 ceilings.
9. **Refusals.** Refusals by code. A rising count shows where callers keep hitting a guard, which
   is either a tool to fix or a misuse to report.
10. **Unchecked deliverables.** Jobs that declared `report` per caller, with their prompts' heads.
    `report` is the one deliverable F1 cannot check, so this count is what bounds its use.

The audit job has read access to the log and to job records, and no submit scope. Its report is
committed, so it can be diffed week over week.

---

## 6. Stages

Each stage has **live** acceptance criteria: probes against the deployed controller and
ar-manager, not mocked tests. Stage 0 comes first so that every later stage can be measured.

### Stage 0 — Record before changing (F6 core)

- `submittedBy` on every MCP submission. Job records gain `node`, `requiredLabels` and
  `promptSha256`.
- The server-side action log wrapper, controller table, `action_log_query`, and refusal records at
  ar-manager and `/api/submit`.

**Live acceptance:**

- Submit a trivial probe job from an orchestrator token. (The `report` deliverable does not
  exist until Stage 1, so this job is submitted without one.) `workstream_get_job` shows its
  `submittedBy` and `node`, and `action_log_query(tool="workstream_submit_task")` returns the
  call with full arguments and the created job id.
- Trigger a collision refusal. The log has `outcome=refused, code=collision` with the refusal
  text.
- Restart ar-manager mid-run. No record is lost, and any gap is marked.
- Add a dummy tool without the wrapper. ar-manager fails to start.
- A job token, and a static token scoped to another workspace, call `action_log_query`. The
  first is refused and the second sees no record of this workspace (§5.2).

### Stage 1 — Deliverables (F1) and base-sync (F8)

- The `deliverable` argument (required, closed enum), threaded through every layer per
  `flowtree/CLAUDE.md` with a serialization round-trip test.
- The controller's post-publish check, the ignored-path report, and PR failure counting as job
  failure for `pr`.
- `branch_sync_with_base`, and the `base-sync` deliverable.

**Live acceptance:**

- A probe job told to write only under `target/` with `deliverable=commit` ends **FAILED** with
  `deliverableMissing=commit`, and its message names the ignored files.
- A job with `deliverable=commit:docs/plans/x/**` that commits elsewhere ends FAILED.
- `branch_sync_with_base` on a scratch branch behind master moves the remote head to a merge
  containing master's head, verified with `github_pr_find`/the compare API.
- A submission without `deliverable` is refused, once every submitter listed under concern 11
  passes one. Until then the argument is optional (see §6.1), and this criterion is open.

### Stage 2 — Dependencies and branch serialization (F2)

- `after_job_ids`/`after_condition`, a persisted WAITING state, and cancellation on a failed
  dependency.
- The controller's one-active-job-per-branch rule with `waitReason=branch-busy`, and
  `concurrent_on_branch`.
- `queue_behind_inflight` removed, and the refusal text rewritten.

**Live acceptance:**

- Submit A (a 3-minute job) then B with `after_job_ids=A`. B's `startedAt` is at or after A's
  `finishedAt`, measured across at least three runs on a fleet with free nodes.
- Make A fail. B ends CANCELLED with `dependencyFailed=A:FAILED`.
- Submit two jobs to one branch with no dependency. The second does not start until the first
  finishes, on any combination of hosts, and the log shows its `waitReason`.
- Restart the controller while B is WAITING. B is still WAITING afterwards (it was not
  re-dispatched by `recoverPendingJobs`) and is released when A finishes. The same holds for a
  job held only by `branch-busy`: after a restart it is still WAITING and does not start before
  the earlier job on its branch finishes.
- Merge or close the pull request of B's branch while B is WAITING. B ends CANCELLED, like the
  branch's SUBMITTED and STARTED jobs.
- Pass `queue_behind_inflight`. The call is refused at the schema boundary.

### Stage 3 — Id validation (F4) and task preflight (F5)

- `require_existing` wired into the schema boundary; tracker and controller refusals; prompt UUID
  and prefix scan; `tracker_get_task` prefix lookup.
- The `task_id` argument and the mechanical preflight; the `reproduction` artifact; the
  reproduce-first phase and the `ALREADY_DONE` status.

**Live acceptance:**

- `tracker_create_task` with a workstream id made by changing the last 12 characters of a real
  one is refused with "unknown workstream". The same request sent straight to the tracker service
  is refused too.
- A submission whose prompt names `b9ca3b6b-c95f-…` is refused, and the refusal names
  `b9ca3b6b-f48b-4f31-9ffd-0fe00d0f70b6`.
- A submission with the `task_id` of a closed task is refused.
- A `kind=fix` job for a task whose reproduction passes on master ends `ALREADY_DONE` without a
  primary session (cost equal to one test run).
- An implementation submission naming a `status: proposed` plan is refused.

### Stage 4 — Completion events and head-keyed fix jobs (F3)

- Terminal-status messages to the submitter inbox; `await_job_events`.
- `pr_head_sha`, the "same head, no change" refusal, and the BLOCKED-branch refusal with
  `acknowledge_blocked_job_id`.

**Live acceptance:**

- An orchestrator token submits a 2-minute job and calls `await_job_events` with that job's id.
  The call returns with the terminal status within 10 seconds of `finishedAt`.
- Two consecutive fix jobs on an unchanged head: the second is refused.
- After a job BLOCKED `guardrail`, a new submission to the branch is refused until either the head
  moves or the acknowledgement argument is given. The acknowledgement appears in the log.

### Stage 5 — Fleet visibility and routing (F7)

- Per-node status reports with host identity; `fleet_status`; `waitReason` on pending jobs.
- Busy-aware relay; host admission self-test and quarantine.

**Live acceptance:**

- `fleet_status` lists every agent node the owner counts, each with labels and state, and no
  duplicate NAT addresses. The owner confirms the node count.
- Occupy every node on one host and leave another host idle, then submit a matching job. It
  starts on the idle host within 30 seconds, in 10 trials out of 10.
- A host whose GitHub key is removed reports `quarantined` and receives no jobs in a 1-hour
  window.
- A job held by label mismatch shows `waitReason=no-node-matches-labels`.

### Stage 6 — Budget and rate guardrails (F9)

- Per-`submittedBy` spend, in-flight, rate and per-head limits; the owner approval token.
- A per-caller inbound limiter key (the job id for a job token; the token label plus MCP session
  id for a static token, as F9 defines it); GitHub-aware backoff in the proxy.
- The client-side wake-up cap hook (on a `ci/` branch).

**Live acceptance:**

- With a test token's in-flight limit set to 2, a third submission is refused with the limit
  named. With an owner approval token it is accepted, and the approval is logged.
- Two orchestrator sessions holding the same static token are throttled separately: one session
  exceeding the limit does not refuse the other's calls in the same minute. (The equivalent check
  between two *jobs* already passes on today's code, because job-token prefixes differ, so it
  cannot serve as acceptance for this stage; keep it as a regression check.)
- A throttled call reaches the agent as a structured `rate_limited` result carrying
  `retry_after`, and the refusal is in the action log.
- Simulated GitHub 403 secondary-limit responses produce `rate_limited` results with
  `retry_after`, not error strings.

### Stage 7 — Bulk export and durable scratch (F10)

- `github_history_export`, the asset store, `scratch_put`/`scratch_get`.

**Live acceptance:**

- Export the public repository's PRs, reviews and comments for a six-month window. Fewer than 100
  GitHub calls are made, as counted in the proxy log, and the result covers every PR number in the
  window.
- A second export of the same window makes no GitHub calls.
- Scratch written by job A can be read by job B (`after_job_ids=A`) on another host.

### Stage 8 — Re-validate before merge (F11, `ci/` branch)

**Live acceptance:**

- Two PRs that pass separately but conflict semantically (a scratch pair modelled on
  #1394/#1350): after the first merges, the second loses `ci: ready for review` and its re-run on
  current master fails before it can merge.
- In a disposable staging repository wired to a test controller, turn the default branch red on
  purpose. A master-blocking task and a staged `ci/` job appear within 15 minutes, and the
  orchestrator inbox receives the event. The shared repository's master is never broken for a
  test; against it, only the webhook delivery and the task path are checked, with a replayed
  failing-run event.

### Stage 9 — Weekly audit (§5.4)

**Live acceptance:**

- The first weekly report runs on Stage 0's log and reproduces at least incidents 1, 2 and 11 of
  this plan's table from records alone, using a back-filled week if Stage 0 lands after the period.
- The second weekly report shows rule counts for a week in which F1-F4 were live.

### 6.1 What this branch already implements

A first increment, on this branch beside the plan:

- **Stage 0, in part.** The registry-level action-log wrapper with the startup check, written to a
  local JSONL file (not yet the controller table); dropped records are counted and marked by a
  `write-gap` record. `action_log_query`, refused to job tokens (the per-workspace filter is not
  built). `submittedBy` on every MCP submission.
- **Stage 1, in part.** An **optional** `deliverable` (`commit`, `commit:<path-glob>`, `report`),
  threaded through the job and its wire form; a job that ends without it, including one whose
  commit was not pushed, is FAILED with `deliverableMissing=`. Making it required waits on the
  submitter migration in concern 11. `report` is accepted from any submitter (see F1 and open
  question 3); nothing restricts it to probe jobs. `artifact:`, `pr`, `base-sync` and the
  ignored-path report are not built.
- **Stage 3, in part.** Prompt id checks beside kind words, `task_id` preflight, the
  plan-status preflight, and the tracker's refusal of an unknown `workstream_id`. The explicit
  `workstream_id` argument of `workstream_submit_task` is not yet validated.
- **Stage 2, in part.** `queue_behind_inflight` is refused by name and replaced by
  `concurrent_on_branch`; nothing waits yet.
- **Stage 6, in part.** The per-caller inbound limiter with a structured 429, and the GitHub
  proxy's rate-limit forwarding.

---

## 7. Open questions for the owner

1. **Fleet size.** Records show two Mac hosts (with agent accounts 0-2 on one) and at least one
   Linux container host, and `agent_options` shows three entries. Which nodes make up the "8 Mac
   nodes", and should `fleet_status` treat host accounts, colima containers and native nodes as
   separate dispatchable nodes?
2. **Limits for orchestrator sessions** (F9): the 24-hour spend ceiling, the most jobs in flight,
   the most submissions per hour, and the most jobs per PR head. Who besides the owner may mint
   approval tokens?
3. **`report` deliverables.** Should probe and report-only jobs be allowed for orchestrator tokens
   at all, or only for the owner? They are the one deliverable that cannot be checked from the
   remote.
4. **Default branch serialization** (F2). Is one active job per branch acceptable for CI
   auto-review and auto-resolve too? They would wait behind an orchestrator job on the same
   branch instead of racing it, which is the point, but it changes their latency.
5. **Client-side logging.** May the orchestrator environment carry a hook that posts every local
   tool call, including the scheduling tool, to the action log? Without it, rules 6 and 7 of the
   audit cannot be evaluated.
6. **Reproduction artifacts.** Should auto-resolve and backlog triage be required to attach a
   `reproduction` artifact to every defect task, so that F5's reproduce-first phase covers most
   fix jobs?
7. **Master re-validation** (F11). Should this be GitHub's "require up to date before merge" (more
   CI runs) or a merge queue (serial merges)? Both need repository settings that only the owner
   can change.
8. **Retention.** Is 90 days for the action log acceptable, and may the weekly audit report quote
   prompt excerpts, which may name private-product work, or only hashes?
9. **Removing `queue_behind_inflight`.** Is a clean break acceptable (callers passing it are
   refused), consistent with the earlier removal of `model`/`effort`/`default_runner`/`runners`?
   That removal kept the parameters in the signature, out of the published schema, and refused
   any non-empty value (`_reject_removed_config_params` in `tools/mcp/manager/phase_config.py`).
10. **Incident 5a.** Does the owner hold a copy of the original `tracker_create_task` call (for
    example in the orchestrator's transcript)? The tracker no longer shows the invented id, and
    without the call it cannot be confirmed from records.

### Concerns raised in review

These were raised by a documentation review of this plan. They do not change what it proposes;
they are for the owner to weigh before approving.

11. **A required `deliverable` is a breaking change for every submitter** (F1). Besides the
    orchestrator, CI auto-review, auto-resolve, planning rounds, completion-listener wake-ups and
    Slack all submit jobs. Stage 1 should list each submitter and the deliverable it will pass,
    or the first deploy refuses CI's own dispatches. An alternative is to require the argument
    only for orchestrator tokens (identified via F6) and give other submitters a default per
    job kind.
12. **The prompt id scan has a real false-positive risk** (F4). An 8-hex prefix is the same
    shape as a short git SHA, and job prompts routinely carry short SHAs (this plan's own
    incident table quotes several). Rewriting a prompt's text automatically is also a change to
    the job the submitter did not write. Consider scanning only strings next to the words
    "task", "job" or "workstream", and refusing on a mismatch rather than rewriting.
13. **Incident 14 has no fix.** The misreported duration and token totals are listed as
    confirmed, but no F-item addresses them, and the action log's cost figures (§5.4 rule 8)
    would inherit the error. Either add a small fix (use the measured wall-clock for every exit,
    not only signal-like exits, and sum `result` objects across resumed segments) or state that
    it is out of scope.
14. **Scope.** Ten stages that span ar-manager, the controller, the node relay, the tracker
    service, CI and a client hook are a large commitment for one plan. Stages 0-2 remove most of
    the cost measured here. Consider approving those and filing the rest as tracker tasks, as
    `docs/plans/CLAUDE.md` prefers.
15. **Dependency on an unmerged PR.** Stages 0, 2 and 3 build on the schema-bound tool boundary
    from #1386, which is open and unmerged; its last commit is from 12-18, and an orchestrator job
    on that branch the same day (`e9da374b-6c85-4830-ba6d-463d15fba529`, incident 11) was
    submitted with a prompt beginning "The owner has rejected this branch". Decide whether #1386
    lands first. If it does not, Stage 0 needs its own registry-level wrapper (and the "a tool
    without the wrapper fails startup" criterion its own mechanism), and the
    `queue_behind_inflight` refusal in Stage 2 has to be an explicit argument check. That check
    has a working precedent: `_reject_removed_config_params` already refuses the removed
    `model`/`effort`/`default_runner`/`runners` arguments without #1386 (see question 9).
16. **How a WAITING job is stored** (F2). A new `WAITING` status needs every status-filtered
    query in `JobStatsStore` (and `WeeklyStatsAggregator`) widened, or merged-PR cancellation and
    the weekly statistics silently mishandle held jobs. Keeping held jobs as `SUBMITTED` with a
    hold flag needs fewer query edits but puts restart recovery and lost-job escalation at risk
    instead. The plan proposes the distinct status; the owner should confirm before Stage 2,
    because the choice decides which existing tests (`JobStatsStoreLifecycleTest`,
    `PullRequestEventHandlerTest`) have to be extended.
