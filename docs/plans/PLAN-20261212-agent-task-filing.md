---
status: proposed
created: 2026-12-12
closed:
tracker: []
---

# Agent task filing: a job that filed nothing and reported SUCCESS

## What happened

A quality-control job on this workstream was told to verify ten defects and file
each one as a backlog task in the Common project, with a named release and no
workstream link. It verified eight defects and recorded them in branch memories.
It filed no tasks and ended `SUCCESS` after about six and a half minutes. A
person filed the tasks by hand.

## Findings

### 1. The job could file tasks, with a release

- `McpConfigBuilder.AR_MANAGER_TOOL_NAMES` grants `tracker_create_task` to every
  coding agent. No separate follow-up tool exists. `tracker_file_follow_up_task`
  is not a tool.
- In `tools/mcp/manager/tracker_tools.py`, `tracker_create_task` sends a caller
  without the `planner` role to the tracker's `/v1/follow-up-tasks` endpoint.
  The tracker (`tools/tracker/store.py`, `file_follow_up_task`) inserts the task
  with `stage='backlog'`, priority 0, no workstream link, and
  `source=follow-up:<workstream>/<job>` taken from the token. The limit is
  `MAX_FOLLOW_UP_TASKS_PER_JOB` = 20 tasks per job. A `release_id` the caller
  gives is used as given. The project must be in the caller's workspace.
- The documentation is accurate: the `McpConfigBuilder` javadoc and
  `flowtree/runtime/docs/claude-code-job.md` say any agent may file into the
  backlog.
- The tool works in practice. Other jobs filed follow-up tasks into the same
  project that morning, and an earlier job on this workstream filed two on
  2026-12-01.

### 2. Why nothing was filed

- The tracker has no task whose source names this job. The job never made a
  successful create call.
- **The evidence points to the primary session being cut off, not to a decision
  to stop.** The prompt required a closing status message. The job sent its
  opening message and no closing one. Its last memory was written 46 s before
  the job finished, and it still listed the candidates, including reserve
  candidates still to be chosen from. The job cost $12.41. The default limits
  (`JobResourceLimits`) are 50 turns and $10, and a sweep that runs many
  searches and reads uses up 50 turns in a few minutes.
- **This cannot be confirmed from the job record.** The runner parses the
  session's stop reason (`subtype`, such as `error_max_turns` or
  `error_max_budget_usd`) and `is_error`, and `JobStatsStore` saves both in
  `job_timing`. Neither `/api/jobs/{id}` nor the controller's job listing nor
  `workstream_get_job` returns them.
- **A second trap, fixed on this branch.** The prompt said "stage backlog". A
  non-planner who passed `stage="backlog"` was refused, because `stage` counted
  as a planner-only field even when it held the value the tracker forces anyway.
  `tracker_create_task` now accepts `"backlog"` from a non-planner and still
  refuses `ready` and `declined`. Tests are in
  `test_tracker_follow_up_tools.py`. The refusal message was readable and
  allowed a retry, but it cost the turns of a job that was already short of
  them.

### 3. Why the job ended SUCCESS

`CodingAgentJobEvent.statusFor` decides the outcome from:

- a worker exception
- a block report
- a signal kill
- the hard-failure flag
- the exit code
- guardrail drops
- unpublished work
- `enforceChanges`
- abandoned test runs

It never reads the stop reason or `sessionIsError`. A session that hits its turn
or budget cap still exits 0. If that job has nothing to commit and does not
require a change, it is reported `SUCCESS`.

A job can already declare that it could not proceed, through
`job_report_blocked`, which yields `BLOCKED`. A session that is cut off never
gets the turn in which it would make that call.

## Options

- **A. Grade the stop reason.** Capture the primary phase's `subtype` and
  `is_error` in `PrimaryPhaseOutcome` before later phases overwrite the
  accumulator. Then report `DEGRADED` when the stop is not `success`, with a
  reason such as "primary session stopped early: max turns reached after N
  turns". Mark the event auto-publishable when work was committed, as the
  signal-kill path already does.
- **B. Expose the stop reason.** Return `subtype`, `numTurns` and `isError` from
  `JobQueryHandler.getJob` and the job listing, and pass them through
  `workstream_get_job`. This only adds fields, and it would have answered this
  investigation directly.
- **C. Size the job.** Submitters of sweep jobs set `max_turns` and
  `max_budget_usd` to fit the work. This fixes nothing structurally, but the
  submitter should do it anyway.
- **D. Deliverable check.** Have a job declare its expected outputs, such as "N
  tracker tasks", and have the harness verify them. This is a larger design and
  is not needed if A lands.

## Recommendation

Do B now: it is low-risk and additive. Do A once the owner decides the
questions below. Use C for sweep submissions in the meantime.

## Files

None of these are CI-locked:

- `flowtree/runtime/src/main/java/io/flowtree/jobs/PrimaryPhaseOutcome.java`
- `flowtree/runtime/src/main/java/io/flowtree/jobs/CodingAgentJobEvent.java`
  (`statusFor`)
- `flowtree/runtime/src/main/java/io/flowtree/api/JobQueryHandler.java` (fields
  read from `JobStatsStore`)
- `tools/mcp/manager/workstream_tools.py` (`workstream_get_job`)
- Tests: `CodingAgentJobEventTest` and the `workstream_get_job` tests

`CodingAgentJob.java` and `FlowTreeApiEndpoint.java` are close to the
1600-line limit. Option A puts its state in `PrimaryPhaseOutcome` so that
neither file grows.

## Needs an owner decision

1. **Should a capped session be `DEGRADED`?** `DEGRADED` turns off auto-publish
   unless the event is flagged. `isSettledWithoutReview` also requires
   `SUCCESS`, so a capped job would no longer settle the review loop. The owner
   should decide whether that is wanted for review-response and CI-fix jobs,
   which sometimes stop at the cap after finishing.
2. **Is `error_max_budget_usd` treated like `error_max_turns`?**
3. **Do the default limits stay at 50 turns and $10** for investigation and
   sweep jobs submitted without explicit limits?
