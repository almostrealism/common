# Planning Workflows

Goal decomposition, task planning, plan implementation, plan review, QA round
and plan-ready workflows, draft plan pull requests and `PLAN_APPROVERS`. Part of
the CI reference indexed by [`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## What the `Goal Decomposition` reusable workflow does

Lives in `.github/workflows/goal-decomposition.yaml` and is triggered only by
`workflow_call`: other repositories call it from their own workflows, so a
repository that builds on this one gets the decomposition round of goal-driven
release automation without a copy of the job-submission scripts. The caller
owns the trigger (a push to its default branch that changes its goals, release
plans or version file, plus a manual dispatch); the job itself refuses to run on
any branch but the default one, because the tasks it creates are ready to plan
at once.

It resolves the caller's next release, the framework release it pins, and its
release plan (`<plans dir>/<version>/PLAN.md`) with
`tools/ci/resolve-release-scope.sh`; with no release plan it stops before
creating anything (before that it has only read the controller's job views, to
wait out a previous round; see below). Otherwise it follows the dispatch jobs' order — intake
first, then nothing is created until intake is open — moves the standing branch
`orchestration/goal-decomposition` to the newest commit of the default branch, registers that
workstream with the tracker `planner` role and this repository as a dependent
repository, and submits the agent job. The agent changes no files; it creates
and updates tracker tasks with the general tracker tools and reports them on
the workstream. The planner role lets it create `ready` tasks and releases and
edit any task in the workspace; the prompt is what confines its updates to
tasks whose `source` carries its own `goals:<owner>/<repo>/` prefix and keeps
it off the stage and status of existing tasks.

**Never two decomposition jobs at once.** Two agents reconciling the same plan
at the same time file the same tasks twice, so no tracker project may ever have
two decomposition jobs pending or running together. A workflow run only submits
the job and ends within seconds, while the job works for many minutes, so a
concurrency group alone does not prevent this: when two merges land a few
seconds apart, the group serialises their two runs correctly, yet the second
run still submits a second job beside the first, which is running by then. The
guarantee therefore rests on three independent layers:

1. **Workflow.** The job's concurrency group is keyed on the calling repository
   (`goal-decomposition-${{ github.repository }}`) with `cancel-in-progress: false`.
   GitHub scopes concurrency groups to the repository that runs them, and each
   tracker project is decomposed from one repository, so this serialises every
   run for a project; keying on the project instead would only split one
   repository's runs into several groups that share its standing workstream.
   GitHub keeps one pending run behind the running one, and a newer trigger
   replaces the pending run instead of adding another, which is safe because a
   run that waited reconciles the newest default branch (it fetches the branch
   head after waiting, never the triggering commit), so nothing merged in between
   is missed. Inside its slot the run waits (`wait-for-idle-workstream.sh`, up to
   90 minutes) until the workstream has no job pending or running, counting an
   unreadable answer as busy; a wait that times out fails the run so the missed
   round is visible. A caller must not wrap the call in its own concurrency group
   with `cancel-in-progress: true`, which would cancel a run part-way through.
2. **Submission.** `submit-agent-job.sh` runs with `REFUSE_IF_IN_FLIGHT=true`: just
   before submitting it asks the controller again (`workstream-idle.sh` with
   `FAIL_CLOSED=true`) and, if a job is pending or running or the answer cannot be
   read, submits nothing, says so, and exits 0 with `submitted=false`. It has no
   option that bypasses the check.
3. **Controller.** The submission carries `refuseIfInFlight: true`. The controller
   checks the workstream's pending and running jobs and records the new job under
   one lock (`InFlightSubmissionGuard`), so of two submissions arriving together
   exactly one becomes a job and the other is skipped naming it. Without a job
   stats store, or with one it cannot read, it rejects the submission rather than
   accepting it unchecked. This is stricter than the controller's general rule of
   one job per repository branch (`BranchSubmissionGate`): a job in flight always
   skips the submission, which is never queued behind it, and
   `concurrentOnBranch` does not lift the refusal.

`tools/tests/test_decomposition_exclusivity.py` pins the workflow wiring and the
two scripts; `InFlightRefusalSubmitTest` (flowtree runtime) reproduces the
controller race and a retried submission.

**Trust.** A plain `actions/checkout` inside a called workflow fetches the
*caller's* repository. Every script therefore runs from an explicit checkout of
this repository at the `framework-ref` input (`persist-credentials: false`),
never from the caller's tree, and no input is interpolated into a `run:` script;
inputs reach scripts through `env`. The controller client ID and URL are inputs
(the caller passes its own `vars`); the client secret is a declared
`workflow_call` secret. Like every other submission it sends no model, runner or
effort settings.

**Keep this file generic.** This repository is public. Product-specific values
reach the workflow as inputs; its defaults describe this repository's own layout.
`tools/tests/test_goal_decomposition.py` pins the trigger, the default-branch
guard, the script trust rule, the intake ordering, the planner role, the
prompt's tool use and its variables.

## The other reusable workflows: `Task Planning`, `Implement Plan`, `Plan Review`, `QA Round`, `Plan Ready`

Together with `Goal Decomposition` these give another repository the whole
plan-then-implement pipeline for its own tracker project, and `QA Round` adds
the recurring quality rounds on top. Each is triggered only
by `workflow_call`, follows the same trust rule (every script and prompt
template from an explicit checkout of this repository at `framework-ref`,
`persist-credentials: false`; the controller URL and client ID as inputs, the
client secret as a declared secret), and describes its caller in its header.
`Plan Ready` is the one exception to that trust rule: it runs no framework
script (inline shell over event metadata and the GitHub API) and dispatches
through `GITHUB_TOKEN` alone, so it carries **no framework checkout** and **no
controller secret** — no `framework-ref` input and no `secrets:` block.

- **`task-planning.yaml`** is the task-planning round described under `Master
  Agent Dispatch` above, parameterised by tracker project and version file (a
  `pom.xml` is read as its project version, anything else as a plain version
  string, by `resolve-release-scope.sh` with the caller's project as its own
  framework). `plan-release-task` calls it with `project: Common`, so this
  repository runs exactly what its consumers run.
- **`implement-plan.yaml`** is Verify Completion's work: detect the plan,
  resolve the plan's workstream settings in a token-free job, register the
  workstream, build the prompt in a token-free job and submit it from a job
  that runs only `submit-staged-request.sh`. Every one of its jobs checks out
  this repository, never the dispatched branch's scripts; the branch is read
  only as data (its changed file names, and a sparse checkout of its plans
  directory). `verify-completion.yaml` is this repository's caller and keeps
  its name and `plan_file` input for the `project_verify_branch` MCP tool.
  Because the prompt templates now come from `framework-ref`, a branch that
  edits `verify-completion.txt` is implemented with master's copy of it.
  Its `register-workstream` job asks the controller's in-flight view
  (`tools/ci/workstream-idle.sh`, `GET /api/workstreams/{id}/jobs/active` and
  `/pending`) whether the branch's workstream already has a job pending or
  running, and `build-prompt` gates on the answer, so no second implementation
  is dispatched beside one in flight — the guard that holds across the
  ready-for-review trigger, a manual dispatch and `project_verify_branch`, and
  across separate runs that the per-branch concurrency group does not cover. It
  fails open: an unreachable controller is read as idle.
- **`plan-review.yaml`** sends the docs-only review (`docs-review.txt`) to a
  branch whose every change is under `docs/`, for a repository that does not run
  this pipeline. This repository does not call it: here the same review is the
  docs-only route of `auto-review`, which chooses it ahead of the reviews that
  depend on the build and the quality gates. Its branch is read in a token-free
  `detect` job; the `review` job that holds the token checks out only this
  repository.
- **`qa-round.yaml`** is one recurring QA round (see "QA-style jobs" under
  `Master Agent Dispatch` above): intake, the shared cadence gate, archive,
  branch, register, build prompt, submit, summary — all parameterised by the
  caller's inputs. The branch prefix, interval and submission settings are
  inputs (the interval also reaches the prompt build as `MIN_INTERVAL_DAYS`,
  from which `build-qa-round-prompt.sh` derives `${LOOKBACK_DAYS}` and
  `${LOOKBACK_SINCE}` for a template that reviews recent activity); the
  `prompt` input is a built-in template selector (`defect-hunt`,
  `doc-qa`, `consolidation`, `flaky-hunt`, `post-merge-sweep`,
  `stalled-pr`, `retrospective`) or a path to the
  caller's own template, read as data by `build-qa-round-prompt.sh` and rendered
  but never executed. A round may name a framework `leads-script` whose output
  fills the prompt's `${LEADS}`; with `require-leads: "true"` an empty or failed
  leads section builds no prompt and creates no workstream or job. A consuming
  repository adopts the stalled-pull-request round with a thin caller passing
  `prompt: stalled-pr`, `leads-script: tools/ci/stalled-pr-digest.py`,
  `require-leads: "true"` and its tracker project as the `TRACKER_PROJECT`
  template-var, and granting `checks: read` and `statuses: read` beside the
  usual `contents: write` and `pull-requests: write`; the post-merge defect sweep
  needs `prompt: post-merge-sweep`, `TRACKER_PROJECT` and
  `tracker-capabilities: planner`. Its job's `concurrency` group keys on the calling repository and the
  round name, so two merges to one repository cannot both pass a round's gate
  while different rounds do not serialize against each other. This repository's
  `master-agent-dispatch.yaml` calls it for every QA round except `coverage-qa`.
- **`plan-ready.yaml`** turns a plan's approval — its draft PR marked **ready
  for review** — into a dispatch of the implementation workflow on the PR's head
  branch, for a repository that wants its plans implemented on ready-for-review
  rather than only by a hand dispatch. Its three hard-coded values are inputs
  with this repository's defaults: `docs-directory` (`docs/`),
  `dispatch-workflow` (`verify-completion.yaml`) and `approvers` (empty — the
  caller passes its own `PLAN_APPROVERS`). It is the exception noted above: it
  checks out nothing, runs no framework script and holds no controller secret.
  This repository's `pr-target-ready-plan.yaml` is its `pull_request_target`
  caller; see "What the `Plan Ready` workflow does" below.

`tools/tests/test_reusable_workflows.py` pins the trust rule for the first five,
and runs the release, plan-detection and docs-only steps for real; it pins
`plan-ready.yaml`'s own (checkout-free, secret-free) trust rule in a dedicated
class rather than in the shared `_REUSABLE` loop, and runs its approver step for
real. `tools/tests/test_qa_round.py` runs `qa-round.yaml`'s prompt-build step for
real, including for a non-Maven consumer. `test_master_agent_dispatch.py`,
`test_automated_intake.py`, `test_verify_completion_workflow.py` and
`test_ready_plan_workflow.py` follow a caller job into the workflow it calls, so
their checks still apply to the steps that run.

## What the `Plan Ready` workflow does

It starts implementation when the owner approves a plan by marking its pull
request **ready for review**. It is a reusable workflow
(`.github/workflows/plan-ready.yaml`, `workflow_call`) with a thin caller:
`.github/workflows/pr-target-ready-plan.yaml` is this repository's
`pull_request_target` caller, and another repository calls `plan-ready.yaml`
the same way to get its own plans implemented on ready-for-review (see "The
other reusable workflows" above). The caller owns the trigger, the per-head
concurrency group and the `permissions`, and passes `approvers` from its own
`PLAN_APPROVERS`; the `docs-directory` (`docs/`) and `dispatch-workflow`
(`verify-completion.yaml`) inputs are left at the defaults here, so this
repository behaves exactly as before the extraction. Everything below is the
reusable workflow's behaviour, which runs under the caller's event.

**The draft convention.** A plan PR is opened as a **draft** (the planning jobs
set `PR_DRAFT`/`createPrAsDraft`; see "Draft plan pull requests" below). A draft
means the branch carries only a plan awaiting approval — almost no CI ran on a
docs-only branch, so a green check on it says nothing about work that does not
exist yet. Marking the PR **ready for review** is the owner's approval, and this
workflow turns that transition into the same `verify-completion.yaml` dispatch a
manual approval makes. For a PR that is real work rather than a plan, "ready"
keeps its ordinary meaning (work under review); such a PR is not a draft and not
docs-only, so this workflow does nothing with it.

**The caller must stay in its own file, for the same reason `Cancel Merged PR
Runs` does.** The caller (`pr-target-ready-plan.yaml`) is triggered by
`pull_request_target` (`types: [ready_for_review]`, base `master`), which grants
a writable token in the base-repository context, so GitHub runs the base
branch's copy of the caller and the `plan-ready.yaml` it names — the PR's branch
cannot change what they do. Inside the called workflow the `github` context,
`GITHUB_TOKEN` and `vars` are all the caller's, so the fork guard and the event
reads below work unchanged. It is safe only because it checks out nothing and
runs nothing from the PR: every value it uses is event metadata or comes from
the GitHub API. Never add a checkout of PR code to either file, and never move
the caller into a file beside jobs that build PR code.

It dispatches the implementation workflow (the `dispatch-workflow` input,
default `verify-completion.yaml`) on the PR's head branch through the API
(`workflow_dispatch`, which `GITHUB_TOKEN` is allowed to trigger, needing
`actions: write`), so the implementation path is exactly the one a manual
dispatch or `project_verify_branch` takes. It dispatches only when all of:

- the PR's head is a branch in **this** repository, not a fork
  (`github.event.pull_request.head.repo.full_name == github.repository`); a fork
  cannot be given a `workflow_dispatch` here and must not be able to start one;
- the person who marked it ready (`github.event.sender.login`) is in the
  `approvers` input, which the caller passes from the `PLAN_APPROVERS` repository
  variable (see below). With it empty nothing is dispatched, so an agent or bot
  can never approve a plan by marking it ready;
- the PR is **still docs-only** — every changed file under the `docs-directory`
  input (`docs/` here), read from the PR files API. This is Plan Ready's own,
  stricter check, not identical to `analysis.yaml`'s docs-only skip:
  `analysis.yaml` looks only at code-extension files and additionally treats any
  `*.md` file as documentation, whereas Plan Ready requires *every* changed file
  to be under `docs/`, so a single non-`docs/` file `analysis.yaml` would ignore
  still stops the dispatch — the safe direction for an approval gate. Once
  implementation commits land the PR is no longer docs-only, so re-toggling
  draft afterwards dispatches nothing — this is the main guard against a second
  implementation, alongside `implement-plan.yaml`'s own in-flight-job refusal.

`analysis.yaml` does **not** re-run on the `ready_for_review` transition: its
`pull_request` trigger uses the default types (`opened`, `synchronize`,
`reopened`), which do not include `ready_for_review`. Keep it that way — the
plan's pipeline already ran on the push that opened it.

## Draft plan pull requests

A plan PR is opened as a draft so its status reads honestly: draft = a plan
awaiting the owner's approval, ready-for-review = approved for implementation (or,
for a non-plan PR, real work under review). The flag travels as
`createPrAsDraft` from the submitter to the controller, which sends
`"draft": true` to GitHub when it opens the auto-created PR
(`GitHubProxyHandler.pullRequestPayload`); `autoCreatePr` must also be set or
there is no PR to draft. The submitters expose it as `PR_DRAFT`
(`tools/ci/submit-agent-job.sh`) and `create_pr_as_draft`
(`workstream_submit_task`). The plan-writing jobs set it: `task-planning.yaml`,
`master-agent-dispatch.yaml`'s `plan-next-task`, and the job
`workstream_register`'s `plan_instructions` submits. The docs-QA and other
docs-only QA rounds deliberately do **not** — their PRs are documentation meant
to be merged as they stand, and marking one ready must not dispatch an
implementation of a branch with nothing to implement.
`tools/tests/test_master_agent_dispatch.py` pins which jobs draft and which do
not.

## The `PLAN_APPROVERS` repository variable

A space-, comma- or newline-separated list of GitHub logins allowed to approve a
plan by marking its draft PR ready for review. The caller (`pr-target-ready-plan.yaml`)
passes it to `plan-ready.yaml` as the `approvers` input, which dispatches the
implementation workflow only for a sender in the list. It is a
repository **variable**, not a workflow value, so the allowlist changes without a
commit and is never present on a fork. **Unset means no one can approve this
way** — the transition then dispatches nothing, which is the intended
fail-closed default, not a misconfiguration to "fix" by dropping the check.
