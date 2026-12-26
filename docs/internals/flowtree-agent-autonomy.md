# FlowTree Agent Autonomy over Compute Allocation

This is the vision document for the **agent-autonomy round**, the recurring QA round
(`autonomy-qa` in `.github/workflows/master-agent-dispatch.yaml`, prompt
`tools/ci/prompts/agent-autonomy.txt`) that moves FlowTree one step a round toward agents
that allocate compute for themselves. Every round reads this document, and every round extends
it: it adds rungs to the ladder, updates what exists today, and records the manual interventions
it found. Each round's own evidence (job ids, branch names, the improvement it chose and how it
was demonstrated) goes in its dated report and ledger row under
`docs/qa/retrospectives/autonomy/`, not here. This document is permanent, so it names classes,
MCP tools, controller endpoints and pull request numbers, never ephemeral ids.

## Goal

FlowTree is the compute-allocation substrate for a team of agents that collaborate across
sessions and across hardware. The lab already offers several kinds of Node: Linux containers,
isolated macOS user accounts, Macs with Metal, and machines with CUDA. Deciding which of them a
piece of work runs on, when it runs again and what runs after it is still mostly done by the
owner, by hand, one job at a time. The goal is for the agents to make those decisions
themselves, to meet their own needs, within guardrails the owner sets.

**Out of scope for now:** changing the composition of Nodes on a Server, meaning adding,
removing, re-kinding or re-labelling the Nodes a machine hosts. The owner decides which machines
run which Nodes. An agent decides only which of the Nodes that exist its own work runs on.

## The owner's sketch

The owner's illustrative best case, nearly as written. It is a sketch, not a spec.

1. An agent designs a new model on a Linux container. It realises it needs a GPU, so it ends its
   job with a request to be woken once auto-review is done.
2. When woken, it reads the plan, retargets its workstream to a Mac (for Metal), and asks for a
   new job. The controller launches that job on a Mac, and the agent experiments.
3. After another review cycle it decides it needs large-scale training on CUDA. It launches a
   shell job on a CUDA node that runs the training and attaches the artifacts to a tracker task.
4. It is woken again, reviews the results and iterates.
5. When the model is done, the tracker task is closed. That automatically spawns a job on the
   other workstream that originally needed the model, which now has what it needs to continue.

Every step of the sketch appears on the ladder below. Steps 1 and 2 are rungs 2 and 3, step 3 is
rung 10, step 4 is rungs 4 and 5, and step 5 is rung 12. When the job itself finds out it needs
other hardware, rung 1 is the shortest form of step 2.

## What the platform offers today

A summary of the allocation-related surface, so each rung below can refer to it briefly.
Paths under `…/` are in `flowtree/runtime/src/main/java/io/flowtree/`. MCP tools are in
`tools/mcp/manager/`. Every controller route is dispatched from `FlowTreeApiEndpoint.serve`.

- **Node labels.** `node/AutomaticLabel` sets `platform` (`macos` or `linux`), `hostname`, and
  `gpu` (`metal` on a Mac, `cuda` where the NVIDIA driver is readable). Further labels come from
  `FLOWTREE_NODE_LABELS` or per-node entries in `nodes.properties`. A job runs only on a Node for
  which `Node.satisfies` (through `NodeLabelMatcher`) finds every required key and value. There
  is no way to require a label to be absent.
- **Required labels.** Per job, the `required_labels` parameter of `workstream_submit_task`
  (`workstream_submit_tools.py`, `POST /api/submit`). Per workstream, `requiredLabels` on
  `WorkstreamConfig`, merged with the job's by `Workstream.requiredLabelsWith`, and set with
  `workstream_register` or `workstream_update_config` (`workstream_config_tools.py`,
  `POST /api/workstreams/{id}/update`).
- **Who may call what.** `McpConfigBuilder` decides which ar-manager tools a coding agent may
  call. `workstream_submit_task`, `tracker_add_artifact`, `tracker_update_task`, `await_message`,
  `job_report_blocked`, `agent_options`, `throughput_window` and `workstream_get_status` are
  granted. `workstream_register` and `workstream_update_config` are granted only on a workstream
  with `dispatchCapable=true` (`DISPATCH_AR_MANAGER_TOOLS`, re-checked server-side by
  `_require_dispatch_capable`). `controller_update_config` is never granted.
- **No self-submission.** `workstream_submit_task` refuses a job token's submission to the
  caller's own workstream, because two agent sessions would commit to the same branch at once.
  The collision guard also refuses a target that has a job in flight, and the controller's
  `BranchSubmissionGate` refuses the same atomically for every source that submits through
  `/api/submit`, so two submissions made close together cannot both pass; only
  `concurrent_on_branch` waives it. A person's channel message and a completion-listener
  wake-up queue their jobs without passing the gate. The `queue_behind_inflight`
  flag, which lifted that guard without ordering anything, has been removed and is refused
  (`submit_preflight.removed_queue_flag_refusal`). `queue_on_branch` replaces it: the controller
  queues the job behind the branch's in-flight work (`io.flowtree.api.BranchQueue`).
- **Shell jobs.** `workstream_submit_task(job_type="shell", command=...)` runs a command on a
  Node that satisfies the required labels (`ShellCommandJob`, `ShellCommandSubmissionHandler`),
  posts its output as a workstream message and never commits. With `self_notify`, the shell
  job's own workstream is woken with a coding job when the command finishes.
- **Wake-ups.** A workstream's `completion_listeners` (`CompletionListenerFanout`, with rate,
  depth and coalescing caps, and `ListenerCycleChecker` refusing cycles) start a wake-up job on
  each listener when one of its jobs completes. `delay_seconds` (`DelayedJobQueue`) defers a
  submission. `settled_ci_trigger` (`SettledCiHandler`, `POST /api/workstreams/{id}/settled-ci`)
  starts CI when a job ends with nothing to review. It starts CI; it does not wake an agent.
- **Messages.** `send_message` and `await_message` (`messaging_tools.py`) let sessions on one
  workstream talk. `await_message` holds the session, and so its Node, while it waits.
- **Tracker.** `blocked_by` gates which task CI may claim (`POST /api/tracker/claim`). Close-out
  closes linked tasks when a pull request merges. `tracker_add_artifact` accepts text artifacts
  of type `comment`, `reference` or `memory` (up to 10,000 characters). Nothing starts a job
  when a task closes.
- **Fleet view.** `agent_options` (`GET /api/agents`) lists connected Nodes with `address`,
  `busy` and `labels`. `controller_health` (`GET /api/health`), `github_list_runners`,
  `workstream_get_status` and `throughput_window` (per-Node busy time) are the rest.
- **Lost work.** A running job silent past a threshold is labelled `UNRESPONSIVE`
  (`ActiveJob`), and `StuckJobScanner` fails it after three hours. A job that never starts is
  labelled `LOST` and `LostJobRecovery` alerts a person once. Neither re-dispatches.
- **Spend.** `max_budget_usd` per job and per workstream, clamped by `ResourceLimitOverrides`.
  `JobCostTracker` and `JobStatsStore` record model spend, and `throughput_window` breaks it down.
  Nothing accounts for GPU hours.
- **Ending a job.** `job_report_blocked` ends a job BLOCKED with a category, when the session
  ends. With category `missing_resource` it may also name, in `rerun_required_labels`, the labels
  of a Node the work should continue on. The controller then submits the job's original request
  again on those labels once the job has ended (`BlockedJobRerun`, rung 1). No tool cancels a job
  or hands its Node back early.

## The ladder

From simple to ambitious. Each rung says what it needs from the platform, what exists today and
what is missing. **Today** means it can be done now, though perhaps with effort or a person's
help. **Partly** means some of it can. **Not yet** means the platform cannot do it at all.

### 1. A job that ends by asking to be re-run on a different kind of Node — Today

*Example.* A coding job on a Linux container finds that the test it must fix only fails under
Metal, and ends asking for the same work to continue on a Mac.

- **Needs:** a way to end a job with "run this again, with these labels", and a controller that
  acts on it.
- **Today:** the agent calls `job_report_blocked(category="missing_resource",
  rerun_required_labels="platform:macos")`.
  - The tool accepts labels only for the job its token is bound to.
  - `BlockedEndpointHandler` records the request with `BlockedJobRerun`.
  - When the job ends BLOCKED, `FlowTreeApiEndpoint.completeJob` has the controller submit the
    job's original request again (kept by `PendingJobRecovery`) as a new job on the same
    workstream. That job requires exactly the named labels.
  - The re-run passes every submit-time check again. It drops the original's scheduling fields
    and operator grants, is marked automated with trigger reason `blocked_rerun`, and is never
    re-run itself.
  - Each outcome is posted to the workstream.
  - The controller submits only after the job has ended, so two sessions never share a branch.
- **Missing:**
  - The request is held in memory, so a controller restart before the job ends drops it.
  - A completion-listener wake-up has no stored submission and cannot ask.
  - A remediation pass is refused, because the per-PR remediation guard alone decides whether
    such a pass runs again.
  - The agent cannot read which labels connected Nodes carry (rung 6), and cannot say "not this
    host" (rung 7).
  - The new session sees only the original prompt, not why it moved.

### 2. A job that ends asking to be woken after auto-review — Partly (sketch step 1)

- **Needs:** "wake this workstream when the review of its pull request has settled".
- **Today:** `completion_listeners` wake a workstream when *another* workstream's job completes,
  and auto-review jobs are started by GitHub workflows (`analysis.yaml`), not by the controller.
- **Missing:** a wake-up keyed to the review settling on the job's own pull request, which the
  agent can request for itself as it ends.

### 3. A workstream retargeting itself to another kind of Node — Partly (sketch step 2)

- **Needs:** an agent changing its own workstream's `requiredLabels`, bounded to labels some
  connected Node actually carries.
- **Today:** `workstream_update_config(required_labels=...)` does exactly this, but only on a
  `dispatchCapable` workstream. Ordinary workstreams cannot. The ar-manager action log
  (`action_log.py`) records every tool call with its caller and arguments, so a change made
  through ar-manager can be traced. For a single job that finds out it needs other hardware,
  rung 1 is enough.
- **Missing:**
  - A narrower permission, "retarget my own workstream", that does not also grant registering
    workstreams.
  - Validation of the new labels against the labels connected Nodes carry. Today they are
    checked only for wire format.
  - A record, on the workstream itself, of configuration changes made outside ar-manager (over
    HTTP or Slack).

### 4. A job that schedules its own follow-up after a delay — Partly

- **Needs:** submitting the next job on the same workstream, later.
- **Today:** `delay_seconds` defers a submission, and a shell job's `self_notify` wakes its own
  workstream. A coding job cannot submit to its own workstream at all.
- **Missing:** a follow-up the controller holds until the current job has finished and pushed,
  so the no-concurrent-sessions rule is kept without forbidding the follow-up.

### 5. A job that schedules its own follow-up once CI settles — Not yet (sketch step 4)

- **Needs:** "wake me when CI on my head commit has concluded, with the result".
- **Today:** `settled_ci_trigger` starts CI, and the remediation workflows start fix jobs on
  failure. Nothing wakes the authoring agent with the result.
- **Missing:** a CI-concluded wake-up delivered to the workstream that asked for it.

### 6. Checking the fleet before choosing where to run — Partly

- **Needs:** which Nodes exist, their labels, whether they are busy, and why a job is waiting.
- **Today:** `agent_options` returns the connected Nodes, but in December 2026 it was seen
  returning `busy` and `labels` as null for every Node, on 2026-12-20 (pull request #1404) and
  again on 2026-12-22.
  - The likely cause is in the code. A Node's status starts as `NodeStatusReport.unknown()`.
    Only the message `Server.getStatusMessage()` builds replaces it, and that message is sent
    only from the periodic ping thread in `NodeProxy`. The thread gives up when no current
    `Client` is set, which workers do not appear to set.
  - In the same month, jobs bound for macOS waited up to about four hours to start, with no
    reason recorded. `PendingJob` has no field for one.
- **Missing:** a reliable fleet status and a reason recorded for every waiting job. The
  orchestrator-guardrails plan (pull request #1404) proposes both.

### 7. Avoiding a Node that is broken — Not yet

*Example.* A newly added host cannot clone the repository, and every job routed to it fails.

- **Needs:** keeping work off a Node that is failing, without changing the Node itself.
- **Today:** a person retargets the workstream to a label the broken Node does not carry, which
  works only when such a label exists.
- **Missing:** excluded labels ("not `hostname:X`"), and a controller that stops routing to a
  Node whose recent jobs all failed before doing any work.

### 8. Holding a branch until a person has acted — Not yet

*Example.* A pull request can land only after the owner does something no agent may do: sign a
bypass, change a hook, or answer a design question. Automated review and fix dispatches keep
sending jobs to the branch anyway, and each one ends BLOCKED with the same report as the last.

- **Needs:** a job that ends BLOCKED on an owner-only action holds automated work on its branch
  until the owner has acted or the branch's head has moved. The hold is visible to every agent
  and workflow that would otherwise dispatch there.
- **Today:** `job_report_blocked` records the category on the job, but nothing reads it at
  submission time.
  - `RemediationBudgetGuard` caps remediation passes per pull request and skips a repeat on an
    unchanged commit, but it never looks at how the last job ended. A BLOCKED pass is simply
    "not settled", so a new commit, review thread or kind of pass dispatches again.
  - `RemediationOutcomeReporter` labels a blocked pass `ci: needs attention`, and nothing stops
    dispatching on that label.
  - Submissions by people and orchestrators are not checked at all.
  - In December 2026, five pull requests (#1296, #1334, #1368, #1386 and #1415) drew 25 such
    dispatches in eleven days.
- **Missing:**
  - A submit-time hold keyed to the branch's last blocked job, lifted when the head moves or the
    owner acknowledges the report. The orchestrator-guardrails plan (pull request #1404) proposes
    one.
  - An exemption from that hold for the controller's own re-run of a `missing_resource` block
    (rung 1). That re-run names the job it continues, in `rerunOf`.

### 9. Reproducing a hardware-specific flaky test on the right Node — Partly

*Example.* A flaky-test round notices that a failure happens only on CUDA, and asks for a CUDA
Node to reproduce it.

- **Needs:** running a bounded test selection on a Node with given labels, from inside a job.
- **Today:** CI pins remediation of Metal and CUDA lane failures to matching Nodes
  (`tools/ci/remediation-required-labels.sh`). An agent can submit a shell job with
  `required_labels="gpu:cuda"`, but only to another workstream, which it cannot create unless its
  own is `dispatchCapable`.
- **Missing:** a shell job an agent may run for itself on a Node of a given kind, its output
  returned to the asking job.

### 10. A CUDA training run as a shell job with artifacts on a tracker task — Partly (sketch step 3)

- **Needs:** a long shell job on a CUDA Node, its outputs stored durably and linked to a task.
- **Today:** shell jobs exist and honour `required_labels`. Their output is posted as a
  workstream message. `tracker_add_artifact` takes text of up to 10,000 characters.
- **Missing:** durable storage for large or binary artifacts (checkpoints, metrics files) and a
  way for a shell job to attach them to a task when it finishes.

### 11. Releasing an expensive Node early — Not yet

*Example.* A job on a CUDA Node finishes its GPU work in ten minutes but still has an hour of
writing and review to do, or is waiting on a long-running shell job.

- **Needs:** handing the Node back while the work continues elsewhere or waits.
- **Today:** a session holds its Node until it ends. `await_message` keeps holding it while it
  waits.
- **Missing:** "continue this on a cheaper Node" and "release my Node and wake me on this
  event", as explicit operations.

### 12. A cross-workstream hand-off when a task closes — Not yet (sketch step 5)

- **Needs:** closing a tracker task starts a job on the workstream that was waiting for it.
- **Today:** `blocked_by` only gates which task CI may claim next. `completion_listeners` react
  to job completion, not to task closure.
- **Missing:** a task-closed trigger that submits a job on each workstream registered as waiting
  for that task.

### 13. Running B after A — Not yet

- **Needs:** a job that starts only when another has finished, and is cancelled if it fails.
- **Today:** nothing. In December 2026 four steps submitted with `queue_behind_inflight` ran
  concurrently (pull request #1404), because the flag lifted the collision guard without ordering
  anything. It has since been removed and is refused. A submission with `queue_on_branch` is
  now held by the controller in a per-branch queue and started when the branch is free, one at
  a time in submission order; it holds, and is reported, when the job ahead fails, unless
  `run_if_ahead_fails` was chosen. This orders work on one branch only.
- **Missing:** dependencies between jobs on different branches, and cancelling a dependent job
  when the one it waits for fails. The orchestrator-guardrails plan (pull request #1404)
  proposes them.

### 14. Fanning out a parameter sweep and gathering the results — Not yet

- **Needs:** one request that starts N shell jobs across Nodes of a kind, and one wake-up when
  all of them are done, with their outputs gathered.
- **Today:** an agent with a `dispatchCapable` workstream could register N workstreams and
  submit to each, then poll. Nothing gathers results.
- **Missing:** a job group with a single completion event and an aggregated result.

### 15. Recovering from a Node that disappears mid-job — Not yet

- **Needs:** noticing a lost Node quickly and continuing the work on another Node that satisfies
  the same labels, from the last pushed state.
- **Today:** the job becomes `UNRESPONSIVE`, is failed by `StuckJobScanner` after three hours,
  and a person re-submits it.
- **Missing:** heartbeat-loss detection that re-dispatches, with a bound on retries, and
  work-in-progress pushed often enough to resume from.

### 16. An agent budgeting its own GPU hours — Not yet

- **Needs:** a GPU-hour allowance per workstream or task, consumption recorded per Node kind,
  and the agent able to read what is left before it asks for more.
- **Today:** `max_budget_usd` bounds model spend; `throughput_window` reports per-Node busy time.
- **Missing:** accounting by Node kind and an allowance that routing honours.

### 17. Booking a Node for a window — Not yet

*Example.* An agent planning an overnight training run reserves a CUDA Node from 22:00 to 06:00
so that other work routes elsewhere.

- **Needs:** reservations the router honours, visible to every agent.
- **Missing:** everything; there is no reservation concept.

### 18. Negotiating for a scarce Node — Not yet

- **Needs:** priorities on waiting work, and agents able to see the queue and yield to more
  urgent work from another workstream.
- **Missing:** a visible queue with priorities and a yield operation.

### 19. Choosing a Node by measured fit — Not yet

- **Needs:** per-Node performance records for kinds of work (compile time, kernel time from
  operation profiles, test duration), and routing that prefers the Node that did the same work
  fastest or cheapest.
- **Missing:** the records and the routing.

## Recent manual interventions

Allocation work people did by hand, oldest first. Each round adds what it found, described by
date, pull request, class or tool.

- **2026-10-18.** Seven jobs submitted within two seconds by Master Agent Dispatch were all
  accepted, but three never started and two went silent. An operator note asked the next job on
  an unrelated branch to investigate. Lost submissions are now labelled (`LostJobRecovery`) but
  still re-dispatched by a person.
- **2026-12-10 to 2026-12-21.** At least 26 follow-up jobs were launched by hand once a review
  or an earlier job had settled. Most were worded "please resolve issues in PR comments" or
  similar, on pull requests #1268, #1297, #1298, #1323, #1324, #1328, #1346, #1348, #1363 and
  #1400. Some were reviews a person requested with a pull request comment (rung 2).
- **2026-12-11 to 2026-12-21.** Automated review and fix dispatches sent 25 jobs to five pull
  requests that could not land until the owner acted: #1296 (4), #1334 (5), #1368 (5), #1415 (6)
  and, on 2026-12-21 alone, #1386 (5). Most ended BLOCKED with the same report as the job before.
  One said "This is the sixth dispatch for this failure. Please stop re-dispatching" (rung 8).
- **2026-12-12 to 2026-12-20.** Jobs ended BLOCKED waiting for master to be fixed or for another
  pull request to merge. Two were followed up by hand once that had happened, one of them the
  review of pull request #1369 (rungs 2 and 5).
- **2026-12-16 to 2026-12-20.** Seventeen shell jobs were submitted by hand to probe Nodes
  (`whoami`, `hostname`, `java -version`, `nvidia-smi -L`, `ssh -T git@github.com`). Three of
  them found hosts that could not clone the repository. The fleet view answers none of these
  questions (rungs 6 and 7).
- **2026-12-18.** Three jobs in a row were dispatched to the branch of pull request #1386 while
  it was blocked on a guardrail no agent could lift; the third asked for the re-dispatching to
  stop (rung 8).
- **2026-12-18 to 2026-12-20.** The orchestrating session scheduled its own checks on pull
  requests #1382 and #1401 every 40 to 60 minutes and launched a fix job on almost every pass,
  because there is no completion event to wait for (rungs 2 and 5).
- **2026-12-19.** Fix jobs were launched by hand for tasks already fixed on master by pull
  requests #1378 and #1379; one turned into the test-only pull request #1393.
- **2026-12-19.** Routing an auto-resolve for a CUDA-lane failure to a CUDA Node was added to CI
  by hand ("Pin an auto-resolve for a CUDA-lane failure to a gpu=cuda Node"), after such
  failures had been sent to Nodes that could not reproduce them (rung 9). A remediation pass
  still cannot move itself: rung 1's re-run leaves remediation passes to the per-PR guard.
- **2026-12-20.** Four steps of one investigation, meant to run in sequence, were submitted with
  `queue_behind_inflight` and ran at once; the last ended BLOCKED for missing inputs, and a
  delayed re-submission by hand was refused (rung 13).
- **2026-12-20.** The orchestrator told the owner jobs were "waiting for a free Mac" while a job
  submitted later started on another Mac within seconds; the fleet view had no labels or busy
  state to go on (rung 6).
- **2026-12-20.** A probe job and two review jobs were routed to a newly added host that could
  not clone the repository; the host was fixed by hand (pull request #1401) while the work
  waited (rung 7). Another job that failed there was re-dispatched by hand with the same prompt
  and succeeded elsewhere.
- **2026-12-20.** After a job meant to merge master into pull request #1399 reported success
  without pushing, master was merged into that branch by hand, outside FlowTree.
- **2026-12-21.** A job ended BLOCKED asking to be re-run with sensitive-file protection off. A
  person re-submitted it through another workstream eight minutes later, and that produced pull
  request #1416. Granting such an exception stays the owner's decision, which is why rung 1's
  re-run never carries an operator grant.
- **2026-12-21.** The workstream of pull request #1418, whose work was FlowTree Java and
  documentation, ran seven jobs on Macs because it requires `platform:macos`. Nothing in its
  record says it needed one (inferred; rung 3).
- **Reported by the owner, not visible in the records.** Re-targeting jobs to `platform:macos`
  by hand to keep them off broken Linux Nodes, and launching follow-up jobs by hand after a job
  ended. Neither has left a trace that can be studied.
  - A survey of 143 workstreams active from 2026-12-10 to 2026-12-21 found no job that ended
    BLOCKED asking for a Mac, GPU or CUDA host, and no record of a workstream moved from Linux to
    macOS.
  - Since 2026-12-20 (pull request #1404), `workstream_submit_task` sends `submittedBy`
    (`submit_preflight.submitter_identity`), and the ar-manager action log records every tool
    call. Configuration changes made outside ar-manager are still not journaled (rung 3).

The incidents dated 2026-12-18 to 2026-12-20 are verified, with their evidence, in the
orchestrator-guardrails plan (pull request #1404). The entries spanning 2026-12-10 to 2026-12-21,
and those dated 2026-12-21, are verified in the first agent-autonomy round's report.

## Related work

- **Orchestrator guardrails** (pull request #1404): a declared deliverable contract, job
  dependencies, completion events delivered to the orchestrator, validated ids, submission
  preflight, submitter identity and an action log, a fleet-status tool with a reason for every
  waiting job, and per-session budgets. It covers rungs 6 and 13 and part of 2, 5 and 8. Built so
  far: the deliverable contract (`JobDeliverable`, the `deliverable` submission field), and in
  ar-manager id validation, submission preflight, submitter identity and the action log.
  - It also proposes refusing a submission to a branch whose last job ended BLOCKED until the
    head moves or the owner acknowledges the report. That refusal must let through the
    controller's own re-run of a `missing_resource` block (rung 1), which names the job it
    continues in `rerunOf`.
- **Fleet security hardening** (pull request #1412): per-credential label scopes, among other
  things. Once they exist, a controller re-run (rung 1) must stay within the scope of whoever
  submitted the job it continues.
- **Memory channels** (pull request #1403): workspace-scoped channels for memories and messages,
  with subscription and syndication, described in `flowtree/runtime/docs/memory-channels.md`. A
  channel is a natural place for fleet and allocation events that several workstreams must see.
- **PR dependency hold** (in `docs/plans/`): a pull request that waits for another to merge, and
  on-demand settled CI. Its settled-CI part exists as `SettledCiHandler`.

A round does not build a stage of a plan that is still open or unapproved. It may take a stage
that an approved, merged plan leaves unclaimed.

## How a round uses this document

See `tools/ci/prompts/agent-autonomy.txt` for the full procedure. In short, each round:

1. reads this document and the earlier rounds' reports and ledger in
   `docs/qa/retrospectives/autonomy/`;
2. demonstrates the previous round's improvement against the live controller, once it has
   merged and been deployed;
3. reviews the recent activity for allocation work people still do by hand;
4. walks this ladder, checks the open plans and pull requests, and picks exactly one improvement;
5. implements and tests it, writes down how to demonstrate it, files follow-ups for the next
   candidates, and extends this document.

The round never changes which Nodes a Server hosts, never moves a permission (a tool grant, a
token scope, a tracker role, a ceiling), and never weakens a safety or test-integrity guard.
