---
status: completed
created: 2026-12-10
closed: 2026-12-11
tracker: [dbe985eb-8c45-496f-ba85-5c1b9b7b91d7]
---

# Refuse `workstream_submit_task` submissions that collide with in-flight or just-dispatched agents

**Tracker task:** dbe985eb-8c45-496f-ba85-5c1b9b7b91d7 — "workstream_submit_task must
surface (and by default refuse) collisions with in-flight or just-dispatched automatic
jobs" (targeted at the release under development; see the root `pom.xml` version).

Source is referenced by file and symbol name, not line number, so the references survive
edits (see `docs/CLAUDE.md`).

## Outcome

After this change, `workstream_submit_task` looks before it submits. When the target
workstream already has an active job (`RUNNING`/`UNRESPONSIVE`) or a pending job
(`SUBMITTED`), or when the branch's open pull request carries a label meaning a coding
agent is already working it (`ci: auto-review`, `ci: auto-fix`, `ci: implementing`), the
submission is **refused by default** with a message that names the in-flight job (id,
description, age) and the label, and explains the collision. A new
`queue_behind_inflight=true` argument submits anyway, for a caller who has decided the new
work must follow the in-flight job. A `LOST` pending job blocks too, because the controller
can still dispatch it. The same CI labels
(and the PR's draft status) are surfaced in the responses of `workstream_get_status`,
`workstream_context` and `workstream_list`, so the signal a human reads off the PR is in
front of the agent at the moment it decides. CI's own automated dispatch is untouched,
because it never passes through this tool.

Everything lands in the ar-manager MCP server (`tools/mcp/manager/`) plus documentation.
No FlowTree runtime (`flowtree/`) code changes and no controller changes — the guard is
built entirely from controller endpoints that already exist.

## Motivation

On 2026-12-01 an orchestrating session submitted a manual housekeeping job to a workstream
(PR #1215) while CI's auto-review job for the same branch was already pending. The PR
carried `ci: auto-review`, and `workstream_get_status` already showed the pending job, but
nothing in the submission path made the collision visible *at the moment of submitting*.
The two jobs then worked the same branch one after the other with overlapping goals:
wasted runs and churn on the branch, with commit races the likely failure if they had
overlapped in time.

A human tells this apart from the PR's CI label — `ci: auto-review` /
`ci: implementing` / `ci: auto-fix` all mean an agent was dispatched to the branch — or
from Slack. An agent calling `workstream_submit_task` gets no such signal today. The fix
puts the two existing data sources the human uses (the workstream's live job list and the
PR's CI labels) in front of the caller and refuses by default when they indicate a
collision.

## Background: how the pieces already work

All of the data this guard needs is already reachable from ar-manager; the work is to
read it at submit time and in the three read tools.

### Live job states (already consumed by `workstream_get_status`)

`workstream_get_status` in `tools/mcp/manager/workstream_tools.py` already calls two
controller endpoints and labels their entries with the controller's derived `state`:

- `GET /api/workstreams/{id}/jobs/active` → active jobs, each `state` is `RUNNING` or
  `UNRESPONSIVE` (running but silent past the controller's heartbeat threshold).
- `GET /api/workstreams/{id}/jobs/pending` → pending jobs, each `state` is `SUBMITTED`
  (accepted, no worker started it) or `LOST` (waited past the lost threshold without
  starting).

The controller is the source of truth for every derived state; the client never computes
a threshold (see the `_is_unresponsive` compatibility note in `workstream_tools.py`).

### PR CI labels (already read by `github_pr_labels`)

`github_pr_labels` in `tools/mcp/manager/github_tools.py` returns a PR's `labels`,
`label_details`, `draft` and `state`, resolving the open PR for a branch via
`server._find_open_pr_by_branch` (in `tools/mcp/manager/pr_lookup.py`) when no number is
given. The GitHub list endpoint's PR objects already carry `labels` and `draft`, so no
extra call is needed beyond the branch→PR lookup the tool already does.

### What the CI labels mean

The single writer of `ci:` labels is `tools/ci/pr-status-labels.py` (run by
`.github/workflows/pr-status-labels.yaml`); ar-manager and the controller only read them.
Its `LABELS` table and `IN_PROGRESS` set define the vocabulary. The labels that mean **a
coding agent is actively working the branch** — the collision-relevant ones — are:

| Constant (`pr-status-labels.py`) | Label | Meaning |
|---|---|---|
| `AUTO_REVIEW` | `ci: auto-review` | an agent is reviewing the branch |
| `AUTO_FIX` | `ci: auto-fix` | the full test run failed; an agent is fixing it |
| `IMPLEMENTING` | `ci: implementing` | an agent is implementing the approved plan |

The other in-progress labels (`ci: validating`, `ci: full tests`) mean CI *machinery* is
running, not an agent editing the branch, so a manual submission is not a collision with
an agent and they do **not** block. The settled labels (`ci: ready for review`,
`ci: needs attention`, `ci: review limit`, `ci: ready to launch`, `ci: stalled`) also do
not block.

### Why CI does not need to opt out

CI's automated submissions (`tools/ci/submit-agent-job.sh` and everything that routes
through `stage-submit-request.sh` / `submit-staged-request.sh`) POST directly to the
controller's `/api/submit` endpoint. They never call the `workstream_submit_task` MCP
tool. The guard therefore lives entirely on the MCP-tool path and has **no effect** on
automated dispatch — there is nothing for CI to opt out of. This mirrors the precedent set
for the pull-request-instruction linter (`PLAN-20261203-submit-pr-instruction-lint.md`),
where the same `/api/submit`-vs-MCP split meant CI prompts were never subject to the
MCP-only check. A Java mirror on `/api/submit` would be a separate controller task and is
**not** proposed here (see Deferred follow-ups).

## Scope

In scope, all under `tools/mcp/manager/`:

1. A collision-detection helper and a default refusal in `workstream_submit_task`, plus a
   new `queue_behind_inflight: bool = False` override parameter
   (`workstream_submit_tools.py`).
2. Surfacing the open PR's CI labels and draft status in the responses of
   `workstream_get_status`, `workstream_context` and `workstream_list`
   (`workstream_tools.py`).
3. Tool-description (docstring) updates on all four tools explaining the
   agent-dispatched labels and the "check before submitting" rule.
4. A short section in `tools/mcp/manager/README.md`.
5. Unit tests: the submit-path cases in a new `test_workstream_submit_collision.py`
   (see Tests for why not `test_workstream_submit.py`), the read-tool cases in
   `test_workstream_tools.py`, and neutralising the guard in the existing submit tests of
   every module that reaches `_controller_post` (listed under Tests).

Out of scope:

- **FlowTree runtime (`flowtree/`) and the controller.** Frozen outside the host-Nodes
  redesign. The guard uses only existing endpoints. No new tool is added, so
  `McpToolDiscoveryTest` / `McpConfigBuilder` need no edit; adding one parameter to an
  existing tool does not touch the curated assertions in
  `managerToolParametersAreProperlyDeclaredInSignatures`. Those Java tests may be *run*
  read-only to confirm nothing regressed, but must not be edited.
- **`tools/mcp/manager/test_dockerfile_packaging.py`.** Open PR #1259 touches this file;
  this branch must not, to avoid a merge conflict.
- **A `/api/submit` Java mirror of the guard.** Deferred follow-up.
- **Controller-side coalesced label enrichment for `workstream_list`.** Deferred
  follow-up; the client-side form is used here (see §3 and the risks).

## Approach

### 1. Collision detection and refusal in `workstream_submit_task`

**Resolving the workstream.** The check needs a resolved `workstreamId` (the active/pending
endpoints are keyed by it). `workstream_submit_task` already resolves the target to
`archived_ws` / `archived_target` for the archived-workstream check, via
`server._find_workstream` (by id) and `server._find_workstream_by_branch`
(by `repo_url`+`target_branch`). Reuse that resolved workstream dict — do not re-fetch.
When the target resolves to no existing workstream (a brand-new branch with
`create_workstream_if_missing`), there are no jobs and no PR yet, so the collision check is
skipped. The self-submission guard already refuses submitting to the caller's own
workstream, so the collision check only ever runs against another workstream or the
owner/operator's manual submissions.

**Placement in the function.** Insert the check after the archived-workstream checks and
`server._require_workstream_in_scope`, and *before* the payload is built and
`server._controller_post("/api/submit", ...)` is called — the point past which the job
is irreversibly submitted. When `queue_behind_inflight` is true, skip the check entirely:
make none of its controller or GitHub reads.

**The helper.** Add a module-level helper in `workstream_submit_tools.py`, e.g.
`_detect_submit_collision(resolved_workstream_id, repo_url, branch)`, returning a
structured descriptor (`None` when clear):

```
{
  "jobs":  [ {jobId, description, state, ageText}, ... ],   # blocking jobs only
  "labels": ["ci: auto-review", ...],                        # blocking labels only
  "pr":     {"number": ..., "url": ...} | None,
}
```

It performs:

- `server._controller_get(f"/api/workstreams/{id}/jobs/active")` — block every entry
  (states `RUNNING` and `UNRESPONSIVE`; an active job by definition holds the branch).
- `server._controller_get(f"/api/workstreams/{id}/jobs/pending")` — block entries whose
  `state == "SUBMITTED"` and entries whose `state == "LOST"`. `LOST` is a derived label,
  not a terminal status: a lost job may still be queued for a matching worker, may already
  be running on a peer that accepted it, and is re-dispatched on controller restart
  (`StatsQueryHandler`, `LostJobRecovery`), so it can still take the branch.
- Resolve the branch's open PR via `server._find_open_pr_by_branch(owner, repo, branch)`
  (the branch is `target_branch` or the resolved workstream's `defaultBranch`; owner/repo
  via `server._extract_owner_repo` / `server._resolve_github_repo` as the existing tools
  do) and intersect its label names with the blocking-label set below.
  `_find_open_pr_by_branch` returns a wrapper, not the PR:
  `{"ok": ..., "found": ..., "pr": {...}}`, with the GitHub PR
  object (whose `labels` are label objects carrying a `name`, plus `draft`, `number`,
  `html_url`) under `pr` — read it the way `github_pr_labels` does (check `ok`, then
  `found`, then use `lookup["pr"]`). A failed or missing
  PR lookup contributes no labels and is not itself an error — the job list alone can still
  block, and the override still exists.

Both controller reads degrade the way `workstream_get_status` already does: a non-list
response contributes nothing rather than raising, so a transient controller hiccup cannot
make submission impossible (the caller can still proceed; the guard is best-effort, like
`started_after`).

**The blocking-label set.** Define a module-level constant so "any future equivalent" is a
one-line edit and the set is named in one place:

```python
# PR CI labels that mean a coding agent is already working the branch, so a
# new job would collide with it. The labels themselves are written by
# tools/ci/pr-status-labels.py (AUTO_REVIEW / AUTO_FIX / IMPLEMENTING).
AGENT_DISPATCHED_PR_LABELS = ("ci: auto-review", "ci: auto-fix", "ci: implementing")
```

These strings are duplicated from `pr-status-labels.py` deliberately: that script is under
the CI-file lock and in a different package, and ar-manager already hard-codes label
strings in `github_pr_labels` docstrings. A test asserts the set matches the intent (see
Tests).

**The refusal.** When the helper returns a descriptor and `queue_behind_inflight` is
false, return a `{"ok": False, "error": ..., "next_steps": [...]}` dict in the same style
as `_operator_only_rejection` / `_pr_instruction_rejection`. Build it in a small
`_collision_rejection(descriptor)` helper. Format:

```
Submission refused: this workstream already has work in flight that the new job
would collide with. Two jobs on the same branch produce overlapping commits and
wasted runs.

In-flight jobs:
  - <jobId> (SUBMITTED, submitted 6m ago): <description>
  - <jobId> (RUNNING, running 12m ago): <description>

Pull request #1215 (https://github.com/.../pull/1215) carries agent-dispatched
label(s): ci: auto-review. This means CI already sent an agent to work this branch.

If the new work must run after the in-flight work, resubmit with
queue_behind_inflight=true. A LOST job blocks too: the controller can still dispatch it to a
worker or re-dispatch it on restart.
```

`next_steps`:
- "Wait for the in-flight job to finish, then resubmit (poll with workstream_get_status)."
- "If the new work must follow the in-flight work, resubmit with queue_behind_inflight=true."

Job age: derive a human string ("6m ago") from the entry's `ageSeconds`, which both
endpoints already return — for an active entry it is the time since the job `STARTED`
(`ActiveJob`; the entry also carries `startedAt`), for a pending entry the time since
submission (`PendingJob.toJson`; the entry also carries `submittedAt`). Do not use
`sinceHeartbeatSeconds` for age: on an active entry it measures silence since the last
heartbeat, not how long the job has held the branch (it is what makes a job
`UNRESPONSIVE`). Neither endpoint returns a `timestamp` field. Fall back to omitting age
when `ageSeconds` is absent rather than inventing one.

**The override parameter.** Add `queue_behind_inflight: bool = False` to the signature.
Append it after the existing removed-legacy-config positionals (`model`, `effort`,
`default_runner`, `runners`) and after `allow_pr_instruction`, per the signature-ordering
note already in the function — any genuinely new parameter goes last so existing positional
calls keep binding correctly. Docstring wording:

> `queue_behind_inflight`: Submit even when the workstream already has an in-flight or
> just-dispatched job (an active/pending job, or a PR labelled `ci: auto-review` /
> `ci: auto-fix` / `ci: implementing`). By default such a submission is refused, because a
> second job on the same branch collides with the first. Set this to `true` only when you
> have decided the new work must follow the in-flight job — it does not reorder or wait,
> it simply submits now, so the two will contend for the branch unless the earlier one
> finishes first. Leave it `False` (the default) to be protected from accidental
> collisions.

The override is a normal caller decision, not a capability escalation, so — unlike
`sensitive_file_protection_enabled` / `skip_agent_permission_prompts` — it is **not**
operator-only and an in-flight agent may set it.

### 2. Surfacing labels in `workstream_get_status` and `workstream_context`

**`workstream_get_status`** today only scopes the workstream by id
(`server._require_workstream_in_scope`) and reads its active/pending jobs by id — it does
**not** load the workstream record, so it has no `repoUrl` or `defaultBranch` in hand. Load
it with `server._find_workstream(workstream_id)` and take the repository and branch only
from that record — not through `server._resolve_github_repo`, whose local-git fallback
would attach the server checkout's PR to a repo-less workstream (the shared
`_open_pull_request` helper in `workstream_tools.py` does this for both
`workstream_list` and `workstream_get_status`). Then, after the job reads, do an open-PR
label lookup for that branch: call `server._find_open_pr_by_branch(owner, repo, branch)` and
attach to the result:

```
"pull_request": {"number": ..., "url": ..., "draft": <bool>,
                 "labels": [...], "agent_dispatched_labels": [...]}
```

where `agent_dispatched_labels` is the intersection with `AGENT_DISPATCHED_PR_LABELS`.
Omit the key entirely when there is no open PR. Guard it behind the existing
`include_active_jobs` flag (the PR read is the same class of extra controller/GitHub work
the flag already gates) so a caller that turned the extra reads off still pays nothing.

**`workstream_context`** already builds a `pull_request` dict from
`server._find_recent_pr_by_branch`. Add `labels`, `draft` and `agent_dispatched_labels`
keys to that dict, read from the raw PR object it already has (`raw_pr.get("labels")`,
`raw_pr.get("draft")`) — no extra GitHub call. Note that `raw_pr.get("labels")` is a list
of label *objects* (each with a `name`), as the GitHub PR payload returns them, so extract
the names the way `github_pr_labels` does (`[label["name"] for label in ...]`) before
exposing `labels` and before intersecting with `AGENT_DISPATCHED_PR_LABELS` for
`agent_dispatched_labels`. Because `_find_recent_pr_by_branch` returns the latest PR in any
state, `agent_dispatched_labels` is empty unless that PR is open: a closed or merged PR's
labels stay in `labels` but no longer mean an agent is working the branch. Update the
docstring's `pull_request` field list accordingly.

### 3. Surfacing labels in `workstream_list`

`workstream_list`'s PR state (`include_pull_request_state`) is enriched **by the
controller** (`includePullRequestState=true`, coalesced and cached controller-side). Adding
labels to that controller path is a controller change and is frozen. So for `list`, do the
label lookup **client-side** after the controller returns, gated behind a new opt-in flag
`include_pull_request_labels: bool = False` to keep the default listing cheap:

- When the flag is set, for each returned entry that resolves to an owner/repo and branch,
  call `server._find_open_pr_by_branch` and attach `pullRequestLabels`,
  `pullRequestDraft` and `agentDispatchedLabels`. This is one GitHub call per entry with an
  open PR — document the cost in the docstring exactly as `include_pull_request_state`
  documents its own, and tell callers to narrow with the existing filters first.
- The controller-coalesced, cached version is the better long-term shape; it is listed as
  a Deferred follow-up because it needs a controller change.

(Keeping the field naming camelCase here matches `workstream_list`'s existing
controller-sourced fields like `pullRequestState`; the other two tools use snake_case to
match their existing `pull_request` / `active_jobs` keys.)

### 4. Docstrings and docs

- Add one sentence to each of the four tools' docstrings naming the agent-dispatched labels
  (`ci: auto-review` / `ci: auto-fix` / `ci: implementing`) and what they mean, and — for
  `workstream_submit_task` — the default refusal and the `queue_behind_inflight` override.
- Add a short **"Collision guard"** section to `tools/mcp/manager/README.md` near the
  existing "Starting deliberate work" / "Pull-Request Instructions" sections: submit looks
  at in-flight jobs and PR labels first and refuses a collision by default; the labels are
  now shown in the status/context/list responses; CI dispatch is unaffected because it does
  not use this tool.

## Tests

All in `tools/mcp/manager/`, following the existing patterns (helpers in
`manager_test_support`, `server` helpers patched by name). Do **not** touch
`test_dockerfile_packaging.py`.

In a new `test_workstream_submit_collision.py`. `test_workstream_submit.py` is already
about 1,520 lines, and `scripts/check-python-file-lengths.sh` caps every Python file at
1,600 with no exemptions, so the ten cases below would push it over the cap. A separate
file, importing the same fixtures from `manager_test_support`, follows the precedent of
`test_workstream_context_loops.py` beside `test_workstream_tools.py`. Existing tests in
`test_workstream_submit.py` that resolve a workstream (patched `_find_workstream` /
`_find_workstream_by_branch`) and reach `_controller_post` will now also hit the collision
reads; only a handful of them patch `_controller_get` today, and none patch
`_find_open_pr_by_branch`, so unpatched calls would try the real controller and GitHub.
The file has eleven test classes, so neutralise the guard once per affected class (for
example a `setUp` patch of `_detect_submit_collision` returning `None`, shared through
`manager_test_support`) rather than editing each test, so they keep
exercising what they were written for.

`test_workstream_submit.py` is not the only module affected. Ten other test modules call
`workstream_submit_task`: `test_dispatch_capable_matrix.py`, `test_prompt_pr_lint.py`,
`test_server.py`, `test_submit_resource_limits.py`, `test_workspace_tools.py`,
`test_workstream_tools.py`, and under `tests/`, `test_accepted_merge_resolutions.py`,
`test_agent_permission_bypass.py`, `test_job_controls.py` and
`test_sensitive_file_protection.py`. Any of them whose workstream resolves (by a patched
`_find_workstream` / `_find_workstream_by_branch`, or through a patched `_controller_get`
that answers the workstream-list read) and that reaches `_controller_post` will now run
the collision reads too. For example, `test_workspace_tools.py`'s
`test_submit_allowed_for_live` patches `_find_workstream` and `_controller_post` but not
`_controller_get` or `_find_open_pr_by_branch`. Two failure modes follow:

- **Unpatched reads** go to the real controller and GitHub, as described above.
- **A blanket `_controller_get` mock** (one `return_value` for every path) would answer
  `/jobs/active` with whatever it returns for the workstream list. If that is a non-empty
  list, the guard reads its entries as active jobs and refuses a submission the test
  expected to succeed.

Before the guard lands, grep each of these modules for tests that reach `_controller_post`
and apply the same shared neutraliser to them. Tests that are refused before the
workstream resolves (archived, operator-only, self-submission, PR-instruction, removed
legacy parameters) never reach the guard and need nothing.

1. **Refuses on a pending `SUBMITTED` job.** Patch the active endpoint to `[]` and pending
   to one `SUBMITTED` entry; assert `ok is False`, the error names the job id and
   description, and `queue_behind_inflight` is suggested.
2. **Refuses on a running job.** Active endpoint returns one `RUNNING` entry.
3. **Refuses on label only.** No active/pending jobs, but the open-PR lookup returns a PR
   carrying `ci: auto-review`; assert the error names the label and PR number.
4. **`ci: implementing` and `ci: auto-fix` also block** (parameterised over the label set).
5. **A `LOST` pending job blocks.** Pending returns one `LOST` entry, no active jobs, no
   blocking label → submission is refused and names the lost job; with
   `queue_behind_inflight=true` it proceeds.
6. **A non-blocking label does not block.** PR carries only `ci: validating` /
   `ci: ready for review` → proceeds.
7. **Override submits anyway.** With a blocking job present and
   `queue_behind_inflight=true`, assert `_controller_post` is called and the collision
   check is bypassed.
8. **New-workstream path skips the check.** `create_workstream_if_missing=true` on an
   unresolved branch → no active/pending reads attempted, submission proceeds.
9. **Degradation.** Active/pending endpoints returning a non-list (controller error) do not
   raise and do not, on their own, block submission.
10. **A constant-intent test** asserting `AGENT_DISPATCHED_PR_LABELS` equals the three
    agent-working labels, so a future label rename is a conscious edit.

In `test_workstream_tools.py` (extend the existing active/pending job fixtures):

11. `workstream_get_status` includes `pull_request` with `labels`, `draft` and
    `agent_dispatched_labels` when an open PR exists, and omits the key when none does.
12. `workstream_context` adds `labels` / `draft` / `agent_dispatched_labels` to its
    `pull_request` dict.
13. `workstream_list` with `include_pull_request_labels=true` attaches the per-entry label
    fields, and without it does not (and makes no PR call).

Run: `python -m pytest tools/mcp/manager/test_workstream_submit_collision.py
tools/mcp/manager/test_workstream_submit.py tools/mcp/manager/test_workstream_tools.py`
(bounded selection; three files is within the five-file cap), then the other affected
modules listed above in further invocations of at most five files each, and
`scripts/check-python-file-lengths.sh` to confirm no file crossed 1,600 lines
(`test_workstream_tools.py` is about 1,350 before the three new cases). Optionally run the Java
`McpToolDiscoveryTest` read-only to confirm the added parameter did not regress tool
discovery — but do not edit it.

## Commit breakdown

The harness commits the whole working tree as one commit; these are logical phases, to be
all present together at the end:

1. **Guard core.** `_detect_submit_collision`, `_collision_rejection`,
   `AGENT_DISPATCHED_PR_LABELS`, the `queue_behind_inflight` parameter and the refusal wired
   into `workstream_submit_task` (`workstream_submit_tools.py`).
2. **Label surfacing.** `pull_request` label/draft fields in `workstream_get_status` and
   `workstream_context`; `include_pull_request_labels` and client-side enrichment in
   `workstream_list` (`workstream_tools.py`).
3. **Docs.** Four docstrings + `tools/mcp/manager/README.md` collision-guard section.
4. **Tests.** The cases above in the new `test_workstream_submit_collision.py` and in
   `test_workstream_tools.py`, plus the shared guard neutraliser applied to the existing
   submit tests that reach `_controller_post`.

Suggested `commit.txt` subject: `Refuse workstream submissions colliding with in-flight agents`.

## Risks and open questions

Each is listed with a recommended answer.

1. **Does `ci: auto-fix` block, when the task names only `auto-review` and `implementing`?**
   *Recommend: yes.* `ci: auto-fix` means "an agent is fixing the failed test run" — a
   coding agent actively editing the branch, the exact collision the guard is for. The task
   says "and any future equivalent"; `auto-fix` is a present equivalent, not a future one.
   Including it is the safer reading and is captured in `AGENT_DISPATCHED_PR_LABELS`.

2. **Does `UNRESPONSIVE` block, when the task lists only `SUBMITTED` and `RUNNING`?**
   *Recommend: yes.* `UNRESPONSIVE` is a running job that has gone silent; a worker still
   holds the branch until the stuck-job scanner fails it. Blocking it avoids a collision
   with work that may still be live. The override is the escape hatch when the caller knows
   it is truly dead. (If the owner prefers the literal task wording, this is a one-line
   change to treat `UNRESPONSIVE` as non-blocking.)

3. **`workstream_list` label enrichment is client-side (N GitHub calls).** *Recommend:*
   gate it behind an explicit `include_pull_request_labels` flag (default off) and document
   the cost, exactly as `include_pull_request_state` does. The coalesced, cached
   controller-side version is better but needs a frozen controller change — defer it.

4. **Label staleness / lag.** `pr-status-labels.py` derives labels from scratch each run but
   can lag a real state change (events arriving late). A label is therefore a heuristic, not
   ground truth — which is precisely why the refusal is overridable and why the job list
   (authoritative, controller-derived) is checked alongside it. No mitigation beyond the
   override is needed.

5. **TOCTOU between the check and the submit.** A job could start in the gap between the
   guard's reads and `_controller_post`. *Recommend: accept it.* The guard is best-effort,
   like the existing `started_after` timestamp guard; closing the race fully would require
   the controller to perform the check atomically at `/api/submit` (frozen). The existing
   `started_after` mechanism remains available for CI's stale-job case.

6. **Duplicated label strings between ar-manager and `pr-status-labels.py`.** The CI script
   is under the CI-file lock and in a separate package, so importing its constants is not
   available. *Recommend:* duplicate the three strings in `AGENT_DISPATCHED_PR_LABELS` with
   a comment pointing at the CI constants, and pin them with the constant-intent test
   (Tests §10), matching how `github_pr_labels` already hard-codes label strings.

7. **`workstream_get_status` gates the PR-label lookup behind `include_active_jobs`
   (§2).** That flag's name is about *jobs*, but the new lookup is a GitHub PR call, so
   reusing the flag overloads it: a caller that sets `include_active_jobs=false` to skip the
   job reads also, and silently, loses the PR labels. *Recommend:* keep the existing flag,
   as §2 proposes — the PR read is the same class of extra controller/GitHub work the flag
   already gates, so a caller turning the extra reads off pays nothing either way, and no
   new flag means no new surface. The alternative, a dedicated flag (e.g.
   `include_pull_request_labels`, mirroring the one §3 adds to `workstream_list`), keeps the
   two concerns separate at the cost of a second flag on `workstream_get_status`. This is a
   naming/ergonomics call for the implementer, not a correctness one; it is recorded here so
   the choice is explicit rather than implied by the flag reuse.

## Deferred follow-ups (not planned into this branch)

- **A `/api/submit` Java mirror of the guard**, so direct controller submissions (not just
  the MCP tool) are also protected. Requires controller work; file as a separate task if
  the owner wants it.
- **Controller-side coalesced, cached label enrichment for `workstream_list`**, replacing
  the client-side per-entry lookup. Requires controller work.
