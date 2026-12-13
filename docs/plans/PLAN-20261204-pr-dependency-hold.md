---
status: in-progress
created: 2026-12-04
closed:
tracker: [1d3bdbe5-7fdc-46bd-b99b-cc51d56ebb0e, 0b2e1d50-a938-4711-b229-d109fcd7e879]
---

# Let a pull request declare that it depends on another open pull request

**Tracker task:** `1d3bdbe5-7fdc-46bd-b99b-cc51d56ebb0e`, "Let a PR declare that it depends on
another open PR: hold remediation, label it "waiting", and re-run it when the dependency merges"
**Release:** the release under development (the version in the root `pom.xml`), project "Common"
**Estimated complexity:** Medium to large. See "Splitting the work" under open questions.

## Motivation

Sometimes a pull request cannot pass CI until another open pull request in the same repository
merges. One example: a pull request that tightens the agent-isolation validator. Its
`test_real_agent_compose_is_clean` fails against master's compose file until a second pull
request, which removes the offending services, merges and the first branch is updated from master.
Every review correctly refused to weaken the validator. The pipeline still:

- labelled the pull request `ci: needs attention`, which does not tell a person why;
- kept dispatching auto-review jobs. That pull request drew four review jobs in a day, two of which
  only merged master and confirmed the same expected failure again, and each push restarted the
  cycle;
- did nothing when the dependency merged. A person had to update the dependent branch by hand.

The pipeline has no way to say "this red check is expected until #N merges". Each of these
failures costs agent spend, reviewer attention, or a manual step. This plan adds that
declaration and makes the labeller, the remediation dispatch and the conflict/resume dispatcher
respect it.

Out of scope, as the task says: transient-infrastructure retries and automatic conflict resolution
(already delivered by the pipeline-recovery work, which this plan builds on), the stuck-label task,
and dependencies on pull requests in *another* repository.

## How the pipeline works today (the parts this touches)

- **Labeller.** `tools/ci/pr-status-labels.py` derives one `ci: ` stage per open pull request
  from the API on every call (`gather` → `derive` → `wanted_labels`/`label_changes`). The taxonomy
  is the `LABELS` dict. Repository-specific behaviour is in the `Config` dataclass, read by
  `Config.from_env` from the inputs of the reusable `.github/workflows/pr-status-labels-run.yaml`.
  This repository calls that workflow from `pr-status-labels.yaml`, triggered by `workflow_run`
  of Build and Test / Auto-Resolve Submit / Verify Completion and by a 30-minute schedule.
  Its tests are `tools/tests/test_pr_status_labels.py` and `test_pr_status_labels_conflict.py`.
- **Remediation dispatch.** Every automated remediation submission ends in
  `tools/ci/submit-agent-job.sh` with `REMEDIATION_PASS=true`:
  - `auto-review-submit` and `auto-resolve-python-submit` in `analysis.yaml`, and `auto-resolve`
    through `auto-resolve-submit.yaml`. All three go through `submit-staged-request.sh`.
  - the conflict dispatcher `tools/ci/dispatch-conflict-resolution.py` (`Controller.submit`).

  `submit-agent-job.sh` already reports a non-dispatch as `submitted=false`, writes a line to
  `$GITHUB_STEP_SUMMARY`, and sets the `remediation-cap` commit status. That makes it the one
  choke point every remediation path in every repository passes through. The tracker task asks to
  cover "any controller-side remediation". The controller does not start remediation jobs of its
  own. It gates `/api/submit` (`RemediationBudgetGuard`, called from
  `FlowTreeApiEndpoint.handleSubmit` for submissions marked `remediationPass`), so blocking the
  submissions blocks the controller's part too.
- **The test run.** A pull request's test run (a `test` deployment) is started by the
  controller when a job on the workstream ends without a reviewable change
  (`JobCompletionEvent.isSettledWithoutReview` → `Workstream.startSettledCi` →
  `CiTrigger`/`GitHubProxyHandler.createDeployment`). With no review job there is no job end, so
  **holding auto-review would also stop the test run from starting**. The task needs the test run
  to keep running. That needs a way to start the settled CI without a job (see Approach §4).
- **Branch update.** `GitRepositorySetup.synchronize` merges `origin/<base>` into the target
  branch at the start of every job. A clean merge is committed, and a conflicted one is left in
  progress for the agent. So a short job submitted after the dependency merges already merges
  master in, and the harness pushes the merge.
- **Conflict dispatcher.** `conflict-resolution.yaml` → reusable `conflict-resolution-run.yaml` →
  `dispatch-conflict-resolution.py`. It runs on every push to master (which is what a
  dependency's merge is) and every 30 minutes. It already has the guards this task asks the resume
  step to respect: fork, draft, wrong base, dependent-repo workstream, the in-flight-job check
  (`workstream-idle.sh`), the remediation cap, and a per-head-SHA dedupe status. It is the natural
  home for "resume on merge".
- **Prompts.** Every remediation prompt builder under `tools/ci/prompts/` calls
  `append_branch_feedback` (in `tools/ci/prompts/prompt-render.sh`), which appends a block shared by all
  remediation routes. Agents already have `github_update_pr` (ar-manager) to edit a pull request's
  title and description. That is the "existing mechanism" the task refers to.

## Scope

1. **Declaration parsing.** A new shared module `tools/ci/pr_dependencies.py` reads `Depends-on:`
   declarations from a pull request body.
2. **Labeller state.** A new settled label `ci: waiting on dependency`, plus the
   closed-unmerged case reported as `ci: needs attention`.
3. **Remediation hold.** `submit-agent-job.sh` skips a remediation pass while a declared
   dependency is open, records why, and starts the settled test run in place of the held review.
4. **On-demand settled CI.** A controller endpoint that starts a workstream's settled CI without a
   job, used by the hold.
5. **Resume on merge.** `dispatch-conflict-resolution.py` gains a second selection that sends a
   short "merge master and re-run" job to each dependent branch once its dependencies have merged.
6. **Agent prompts.** The shared remediation block tells agents to declare a dependency rather
   than leave an unexplained red check.
7. **Reuse and docs.** The reusable workflows' inputs and header examples, `.github/CLAUDE.md`,
   `tools/ci/README.md`, and tests.

## Approach

### 1. Parsing: `tools/ci/pr_dependencies.py`

There is one parser, imported by the labeller, the submit hold and the dispatcher (the same
`importlib` pattern `pr-status-labels.py` uses for `collect-observed-flakes.py`). It also has a
small CLI for the shell caller.

- `parse_dependencies(body, own_number) -> tuple[int, ...]`: every line matching
  `^\s*Depends-on:\s*(.+)$` (case-insensitive key). It splits the value on commas and whitespace
  and accepts only tokens of the form `#<digits>`, deduplicated and in order. It ignores anything
  else: `owner/repo#N`, URLs, bare numbers, text, a `Depends-on:` inside a fenced code block, and
  `own_number`, the pull request's own number, so a self-reference can never hold a pull request
  forever. Every caller knows the number of the pull request whose body it parses and passes it.
  A `None` or empty body yields `()`.
- `dependency_states(client, numbers) -> list[Dependency]`, where `Dependency` holds
  `(number, state, merge_commit_sha)` and state is `open`, `merged`, `closed` (unmerged) or
  `missing`. It is read from `GET pulls/{n}`: `state`, `merged_at`, and `merge_commit_sha`, which is
  kept for a merged dependency (and `None` otherwise) because the resume pass (§5) compares the
  dependent head against it. A 404 means the number is an issue or does not exist, which gives
  `missing`.
- `summarise(states) -> (verdict, reason)`. The verdict is `waiting` when any dependency is open,
  `broken` when none is open but one is closed unmerged or missing, and `clear` otherwise. The
  reason names the pull requests, e.g. "waiting on #1205".
- CLI: `pr_dependencies.py hold --repo R --branch B` finds the open pull request for the branch
  (`pulls?head=owner:B&state=open`) and prints `hold=true|false` and `reason=...`, also to
  `$GITHUB_OUTPUT` when set. It fails open: an API error prints `hold=false` with a warning. The
  hold saves money, and failing closed would silently stop remediation.

### 2. Labeller: `ci: waiting on dependency`

In `tools/ci/pr-status-labels.py`:

- Add `WAITING = "ci: waiting on dependency"` to `LABELS` with hours `None`, so it never stalls.
  GitHub labels are repository-wide, so a label description cannot name one pull request's
  dependencies. The description is generic ("Held until a declared Depends-on pull request
  merges"). The per-pull-request naming goes in:
  - the step-summary reason and stdout line ("waiting on #1205, #1210"), and
  - a `pr-dependency` commit status on the head commit (`pending`, description
    "Waiting on #1205"). It shows in the pull request's checks list next to the failure it
    explains, and is set to `success` once the dependencies are clear. This needs `statuses: write`
    on the labeller caller. A commit status belongs to one head SHA, so the labeller writes it
    whenever the current head lacks a `pr-dependency` status with the wanted state and
    description, not only when the verdict changes: a push to the dependent branch while the
    dependency is open gets its own pending status. A head that already carries the matching
    status is not written again, so the schedule does not churn statuses.
- Add `WAITING` to the settled set: not in `IN_PROGRESS`, and allowed beside the ready-to-launch
  marker.
- `gather` adds `facts["dependencies"]` (the `dependency_states` of the parsed body) only when
  `Config.dependency_hold` is on and the body declares any. Pull requests with no declaration cost
  no extra request.
- A new `apply_dependencies(label, since, reason, facts)`, called in `main` after `derive` and
  before the implementing substitution, the same way that substitution is layered on:
  - verdict `waiting` and the derived stage is `NEEDS_ATTENTION` or `READY` → `WAITING`, with
    the reason naming the open pull requests. In-progress stages (`validating`, `full tests`,
    `auto-fix`, `auto-review`) are left as they are, so a running test run still reads
    `ci: full tests` until it settles. `REVIEW_LIMIT` is also left as is, because it already says
    a person must look.
  - verdict `broken` → `NEEDS_ATTENTION` with the reason "Depends-on #N was closed without
    merging" (or "is not a pull request"). This overrides `READY`, because a declared dependency
    that will never merge needs a person.
  - verdict `clear` → unchanged: the normal flow.

  `derive` stays a function of the CI facts only, as its docstring promises.
- `Config` gains `dependency_hold: bool = True` (`DEPENDENCY_HOLD` from the reusable
  workflow's new `dependency-hold` input), so a consumer can turn the state off.
- `pr-status-labels.yaml`'s header table and `.github/CLAUDE.md`'s label table get the new row.

The labeller's triggers already include the 30-minute schedule, so a newly added `Depends-on:` line
or a merged dependency is picked up within one tick. Faster reaction is an open question (below).

### 3. The remediation hold in `submit-agent-job.sh`

When `REMEDIATION_PASS=true`, `DEPENDENCY_HOLD` is not `false`, and `GH_TOKEN` and
`GITHUB_REPOSITORY` are set, `submit-agent-job.sh` runs `pr_dependencies.py hold` for `BRANCH`
before it POSTs. If the verdict is `waiting`:

- it does not submit. It emits `submitted=false` and `skip_reason=dependency`, and appends "Agent
  job for `B` was not submitted — waiting on #1205 (Depends-on)" to `$GITHUB_STEP_SUMMARY`, the
  same shape as the existing controller-skip line;
- it starts the settled CI through the new controller endpoint (§4) when `SETTLE_ON_HOLD=true`.
  The validate-run submitters (`auto-review-submit`, `auto-resolve-python-submit` in its
  validate-run role) set that flag. The test-run submitter (`auto-resolve`) does not, because the
  test run has already run. This keeps "the settled test run still runs, so a person can see the
  exact expected failures."

The hold reads `GET pulls?head=...` and `GET pulls/{n}` through `GH_TOKEN`, so every job that runs a
held submission needs `pull-requests: read` beside its existing `contents: read` and
`statuses: write`: `auto-review-submit` and `auto-resolve-python-submit` in `analysis.yaml`, the
`auto-resolve` job in `auto-resolve-submit.yaml`, and the matching jobs of the reusable workflows a
downstream repository calls. Without it the API call is refused, the hold fails open, and the
remediation is submitted anyway, so the permission is part of this change, and
`test_submit_agent_job_dependency_hold.py` is backed by a workflow-permission assertion in the
existing workflow tests.

The conflict dispatcher sets `DEPENDENCY_HOLD=false` on its conflict submissions. Resolving a
conflict with master is useful while waiting, and the resume job needs the dependency already
merged anyway.

Because the hold sits in the one script every remediation path uses, and the reusable workflows run
that script from the framework checkout, downstream repositories get the same hold with no
caller change.

`auto-resolve`'s request is staged by pull-request code and submitted by
`submit-staged-request.sh`. The hold reads only the pull request body through the API, from the
trusted default-branch checkout, so a staged request cannot turn it off. `DEPENDENCY_HOLD` and
`SETTLE_ON_HOLD` are added to the caller-only variables `submit-staged-request.sh` passes
through, next to `REMEDIATION_PASS`. Like those, a request that names them is ignored.

### 4. Start the settled CI without a job (controller)

Add `POST /api/workstreams/{id}/settled-ci` with body `{"branch": "<target>"}`. It calls
`Workstream.startSettledCi(githubProxyHandler, branch)`, the call the completion path makes. That
call returns a `CiTrigger.Outcome` or `null`, and each is reported distinctly so a failed start is
never read as a started run:

| Outcome | Status | Body |
|---|---|---|
| `STARTED` | 200 | `{"ok":true,"started":true,"outcome":"STARTED"}` |
| `ALREADY_STARTED` | 200 | `{"ok":true,"started":true,"outcome":"ALREADY_STARTED"}` |
| `null` (no trigger, the base branch, no organisation token) | 200 | `{"ok":true,"started":false,"outcome":"NOT_ATTEMPTED"}` |
| `FAILED` (head unreadable, GitHub refused) | 500 | `{"ok":false,"started":false,"outcome":"FAILED","error":"..."}` |

An unknown workstream is a 404 and a missing `branch` a 400. The submit script treats anything but
`ok:true` as a failed start: it writes "test run could not be started" to the step summary next to
the hold line, so a held pull request without its test run is visible.
`FlowTreeApiEndpoint` is at 1596 of the 1600-line limit. Following `flowtree/CLAUDE.md`, the route
goes in a focused handler next to `WorkstreamRegistrationHandler` (e.g. a `SettledCiHandler` that
owns this route and the completion path's settled-CI call), and the endpoint delegates to it. The
extraction is part of this scope, not a follow-up. The submit script resolves the workstream id
the way `dispatch-conflict-resolution.py` does (`POST /api/workstreams` find-or-create) and calls
the endpoint with the same Cloudflare Access headers.

Test: `SettledCiHandlerTest` in `flowtree/runtime` (a workstream with a deployment trigger is
started for the posted branch; an already-deployed head reports `ALREADY_STARTED`; one without a
trigger reports `started:false`; a refused deployment is a 500 with `ok:false`; an unknown id is
404; a missing branch is 400). It uses a fake GitHub proxy, following `WorkstreamTest`.

**Status:** implemented on this branch as `SettledCiHandler`, which owns both the route and the
completion path's settled-CI call. The endpoint's dead `applyValidated` pair was removed to keep
`FlowTreeApiEndpoint` under the length limit.

### 5. Resume on merge: `dispatch-conflict-resolution.py`

Add a second pass after the conflict pass, `dispatch_resumes(...)`, using the same `GitHub` and
`Controller` seams and the same per-pull-request error isolation. For each open pull request:

1. Apply the existing skip guards: fork, draft, wrong base. Skip `dirty` pull requests: the
   conflict pass has already handled them, and merging master there brings the dependency in
   anyway.
2. Parse the body. Skip when there is no declaration, or when the verdict is not `clear`.
3. "Not yet updated": for each merged dependency, `GET compare/{merge_commit_sha}...{head_sha}`.
   If any comparison is `behind` or `diverged` (the head lacks the dependency's merge commit), the
   branch needs the update. Otherwise skip `up-to-date`, which also covers a person who has
   already merged master.
4. Dedupe on a `dependency-resume` commit status on the head SHA (the `already-dispatched`
   pattern). Respect `remediation-cap`, the dependent-repo match, and `controller.idle`
   (in flight).
5. Submit through `submit-agent-job.sh` with `REMEDIATION_PASS=true` (counted against the per-PR
   cap) and `CAP_STATUS_SHA`, using a new prompt (below), then set `dependency-resume` to
   `pending`.

The harness merges `origin/master` at job start, so the job's prompt
(`tools/ci/prompts/dependency-merged.txt` with `build-dependency-merged-prompt.sh`) is short. It
says: the dependency #N has merged and the harness has merged master into this branch. Build,
run as a bounded selection the tests the branch previously expected to fail, and fix only what
the merge itself broke. Do not widen the change. If the merge left conflicts, resolve them under
the same rules as `resolve-conflicts.txt` (shared wording, not copied). Remove the `Depends-on:`
line with `github_update_pr` only when every declared dependency has merged. The pushed merge
starts the ordinary validate → review → test flow.

The labeller's `conflict_resolving` reading is generalised to an "agent in flight on this head"
reading over both the `conflict-resolution` status and the new `dependency-resume` status. Today
`derive` consults that fact only in its dirty-merge branches, and a resume job runs on a clean
pull request, so generalising the fact alone would still derive `ci: needs attention` from the
settled failed test run. `derive` therefore gains an explicit in-flight branch, checked after the
dirty-merge branches and before the test/validate result logic: a pending `dependency-resume`
status on the current head gives `ci: auto-fix` ("dependency merged; an agent is updating the
branch"). That keeps the label from inviting another remediation path while the resume job runs. The existing `conflict_status: str` field
keeps its name, type and default (`conflict-resolution`) so that every existing assertion on it in
`test_pr_status_labels_conflict.py` and `test_pr_status_labels.py` still holds; a separate
`resume_status: str = "dependency-resume"` field is added for the resume context, read from a new
`resume-status` input on the reusable workflow. `conflict_resolving` checks both `conflict_status`
and `resume_status` (each still a single context, each independently disablable by emptying it),
so no field changes type and no base-branch test needs editing.

The known pending-status lifecycle gap of the conflict dispatcher (a pending status is never moved
to a terminal state when the job blocks or fails) applies to `dependency-resume` in the same way.
It is not widened here (see open questions).

### 6. Prompts

Add one paragraph to the shared block `append_branch_feedback` appends
(`tools/ci/prompts/prompt-render.sh`), so
every remediation route (general review, build failure, policy, quality gate, docs review, Python
failure, resolve, VM crash, resolve-conflicts, verify) gets it once. It says: when you deliberately
leave a check failing because it can only pass after another open pull request in this repository
merges, add a line `Depends-on: #N` to this pull request's description with `github_update_pr`
(edit, never replace, the existing description), and say so in your summary. Do not weaken the
check, do not open a pull request, and do not reference a pull request in another repository this
way. `general-review.txt` and `pr-feedback.txt` also get a sentence telling a reviewer that a
failure explained by an open `Depends-on:` is expected and not something to chase.
`tools/tests/test_prompt_builders.py` asserts the paragraph is present in each builder's output.

### 7. Reuse and documentation

- `pr-status-labels-run.yaml`: a new `dependency-hold` input (default `true`) and a new
  `resume-status` input (default `dependency-resume`) feeding the `resume_status` field. The header
  adoption example notes `statuses: write` for the `pr-dependency` status.
  `pr-status-labels.yaml` gains `statuses: write`.
- `conflict-resolution-run.yaml`: a new `resume-dependents` input (default `true`). Its caller
  already grants `statuses: write`.
- `.github/CLAUDE.md`: the label table row, and a "Declaring a dependency on another pull request"
  subsection under the PR Status Labels and Conflict Resolution sections. `tools/ci/README.md`:
  the same under "Conflict-resolution dispatch" and "Remediation jobs".
- No private repository names or links anywhere. All examples use the `#N` form.

## Success criteria

A reviewer can confirm the work is done when:

- A pull request whose description contains `Depends-on: #N` for an open #N, and whose CI has
  settled red or green, shows `ci: waiting on dependency` and a `pr-dependency` status naming #N.
- No auto-review/auto-resolve job is submitted for it while #N is open. The run summary says
  "waiting on #N", and the test run still starts.
- When #N merges, within one dispatcher round (a push to master triggers one) a single
  dependency-resume job is submitted to the dependent branch, unless its workstream is busy or
  capped. Its push goes through the normal flow, and the label leaves `waiting`.
- When #N is closed without merging, the pull request shows `ci: needs attention` with that reason.
- A pull request with no declaration behaves exactly as before. Every existing labeller,
  dispatcher, submit and prompt test still passes unchanged.

Tests (all new; no existing test weakened):

- `tools/tests/test_pr_dependencies.py`: single, multiple (`#1, #2` and two lines), duplicate,
  self-reference (the `own_number` argument), a merged dependency carrying its `merge_commit_sha`, malformed (`#abc`, `1205`, text), cross-repository (`owner/repo#1`, URLs) and
  fenced-code forms are ignored; `summarise` verdicts for open/merged/closed/missing mixes; the CLI
  fails open on an API error.
- `tools/tests/test_pr_status_labels_dependency.py`: a new head without a `pr-dependency` status
  gets one while the dependency is open, and a head that has it is not written again; a clean pull
  request with a settled failed test run and a pending `dependency-resume` status derives
  `ci: auto-fix`; an open dependency over `NEEDS_ATTENTION`
  and over `READY` gives `WAITING`; an in-progress stage is untouched; all merged gives the
  normal flow; closed unmerged gives `NEEDS_ATTENTION` with that reason; `WAITING` never stalls;
  the ready-to-launch marker may sit beside it; `Config.from_env` reads `DEPENDENCY_HOLD` and
  `resume-status`; and a pending `dependency-resume` status makes `conflict_resolving` read in
  flight while leaving the existing `conflict-resolution` behaviour and its assertions unchanged.
- `tools/tests/test_submit_agent_job_dependency_hold.py`, following the existing
  `test_submit_agent_job_*` harness: a waiting remediation pass is not POSTed, and emits
  `submitted=false`, `skip_reason=dependency` and the summary line; `SETTLE_ON_HOLD` calls the
  settled-CI endpoint; `DEPENDENCY_HOLD=false` submits; a non-remediation submission is never
  held; an API failure submits (fails open); a staged request naming `DEPENDENCY_HOLD` does
  not change it.
- `tools/tests/test_dispatch_conflict_resolution.py` (new cases): resume is dispatched once for a
  head lacking the merged dependency's merge commit; skipped when up to date, still waiting,
  broken, dirty, already dispatched, capped, in flight, a fork, a draft or a dependent repo.
- `tools/tests/test_prompt_builders.py` (new case): every remediation builder carries the
  `Depends-on:` paragraph; the dependency-merged builder renders.
- `flowtree/runtime`: `SettledCiHandlerTest` as in §4, plus the existing settled-CI completion
  tests still passing after the extraction. (Done on this branch.)

## Dependencies

- **The CI-file lock.** Everything under `tools/ci/` and `.github/workflows/` changes only on a
  `ci/...` branch or under a controller-signed `Sensitive-File-Bypass`
  (`check-ci-file-lock.sh`). This branch is not a `ci/` branch. The controller change (§4), the
  new tests under `tools/tests/`, and the `.github/CLAUDE.md` text are not locked. Parts 1–3 and
  5–7 are. The implementation must run on a `ci/` branch, or the approver must arrange a signed
  bypass for it.
- The pipeline-recovery work (conflict dispatcher, `conflict-resolution` status, the
  labeller's `conflict_resolving`) has landed on master, and §5 builds on it.
- `github_update_pr` (ar-manager) exists and is what agents use to edit the description.
- Nothing here needs Metal or a particular node, so there is no workstream settings file.

## Open questions

1. **Splitting the work.** Settled: the split was taken. This branch carries the controller
   endpoint and its extraction (§4) with its test, which is done. §1–3 and §5–7 and their Python
   tests go on a `ci/pr-dependency-hold` branch, tracked as a follow-up task in the tracker. That
   branch depends on this one being deployed.
2. **A held auto-review and the test run.** This plan starts the settled CI when a validate-run
   pass is held (§3–4). The alternative is to not start it, and leave a held pull request with
   only its validate run. That is simpler, but it loses "see the exact expected failures" for
   test-run failures. Confirm the endpoint is wanted.
3. **Faster reaction.** The labeller and resume pass both react within one 30-minute tick or on
   the next master push. Should the labeller also run on `pull_request_target: edited`
   (description changes)? That event runs from the default branch and runs no pull-request code,
   but it is a new trigger type for a workflow that holds write permissions. The plan leaves it out
   unless the approver wants it.
4. **A `Depends-on:` number that is an issue, not a pull request.** This plan reports it as
   `ci: needs attention` ("is not a pull request") rather than ignoring it, so a typo is visible.
   Confirm.
5. **Stale `pending` statuses.** A resume or conflict job that blocks or fails without pushing
   leaves its `pending` status on the head, so that head is never re-dispatched and reads
   `ci: auto-fix` until `ci: stalled`. This already applies to `conflict-resolution`. This plan
   reuses the pattern and does not fix it. It should be fixed once, for both contexts, in its own
   task.
6. **Should the hold also stop the controller's repeat/cap accounting?** A held pass is never
   submitted, so it never counts against the per-PR cap. That seems right (holding is not a pass),
   but it means a pull request can sit in `waiting` indefinitely with no ping. `ci: waiting on
   dependency` itself is the visible signal. The approver may want a long-wait alert. It is not in
   scope.
