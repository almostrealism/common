# Validate and Test Runs

How a pipeline run is classified as a validate run or a test run, how a test run
is started, and the limits on tests agent-submitted jobs may run. Part of the CI
reference indexed by [`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## Validate and Test Runs

"Build and Test" (`analysis.yaml`) runs in one of two modes, decided by the
event that started it. The `changes` job publishes the mode as `run_tests`.

| | Validate run | Test run |
|-|--------------|----------|
| Started by | `pull_request` (every push to a PR branch) | `deployment` of the branch to the `test` environment; `push` to master; `workflow_dispatch` |
| Runs | `changes`, `build`, `maven-cache`, every static and integrity check, `checkstyle`, `vendor-promotion-log`, `python-tests`, `python-evals`, `agent-e2e-faults`, `agent-volume-isolation`, `docker-build`, `deploy-rehearsal`, `register-workstream` | all of that (except `deploy-rehearsal` in a `deployment` run, whose head its validate run already rehearsed), plus `test-mac`, `test-media-mac`, `test-flowtree` and `analysis`; and, when `full_matrix` is `true` (master, `workflow_dispatch`), also `test`, `test-media`, `test-cl`, `test-media-cl`, `test-cuda` and `test-media-cuda` (see below) |
| Remediation | `auto-review`, `auto-resolve-python` | `auto-resolve-python`, and `auto-resolve` after the flaky-test retries |
| Gate check | **All Checks** | **Test Checks** |
| `run_tests` | `false` | `true` |

Why: an agent's review loop pushes many commits before it reaches a stopping
point, and each push used to start the full suite on the self-hosted fleet,
only to have the next push cancel it. Validate runs finish in minutes. The
long-running lanes run once, after the loop has settled.

Most validate-run jobs are hosted. The one that can move is `build`, whose
runner the `select-build-runner` job chooses per run (see "Controller-driven
build-runner selection" in [analysis-jobs.md](analysis-jobs.md)): it asks the FlowTree controller for the first
self-hosted fleet with an idle runner carrying `ar-build`, and falls back to
`ubuntu-latest` when none does or the controller cannot answer. The trade-off is
deliberate — `build` took 12–13 minutes on `ubuntu-latest` and sits on the
critical path of every test lane, the three tools policy checks, `test-flowtree`
and `analysis`, so running it on a fast self-hosted runner shortens every run —
and it is bounded: `build` holds no GPU and runs no tests (it produces only
jars), so it lands on whichever fleet is idle rather than dedicating a machine to
it, and it reverts to hosted on its own whenever no fleet is free. Every other
validate-run job stays hosted.

**A pull request's test run covers one backend.** A `deployment` test run
runs the Metal lanes (`test-mac`, `test-media-mac`), which cover every module
the other backends do, plus `test-flowtree`. The native CPU, OpenCL and CUDA
lanes (`test`, `test-media`, `test-cl`, `test-media-cl`, `test-cuda`,
`test-media-cuda`) skip there and run in master's test run after the merge,
so several merges share one full run. `changes` publishes the choice as
`full_matrix` (`false` for a deployment of a non-master branch, `true` for
`push`, `workflow_dispatch`, and a deployment of master). Each of those six
lanes carries `needs.changes.outputs.full_matrix == 'true'`, and
`auto-resolve`'s incomplete-run check does not count their skip as incomplete.
A failure only another backend shows is found on master, and `Master Failure
Dispatch` sends one capped fix round after it. Set the repository variable
`PR_FULL_TEST_MATRIX` to `true` to run every backend on pull requests again.
A deployment that names master (a manual `Start Tests` run of master) is
master's own test run, so it runs every backend as a push to master would.
`tools/tests/test_validate_test_split.py` pins all of this.

**Both `All Checks` and `Test Checks` are required status checks for master.**
A validate run never reports `Test Checks` in any state, so a PR cannot merge
until a test run has passed on its head commit. That rests on four rules:

- **The gate job's name is the only thing that differs.** `all-checks` is named
  ```
  ${{ github.event_name == 'pull_request' && 'All Checks'
  || (github.event_name != 'deployment' || github.event.deployment.environment == 'test') && 'Test Checks'
  || 'Not a test deployment' }}
  ```
  Keep this text and the expression in `analysis.yaml` identical. Never add
  another job named `Test Checks`. Never give a job a name that
  becomes `Test Checks` in a validate run and is then skipped by an `if`:
  GitHub counts a skipped required check as passing.
- **Only a deployment to the `test` environment is a test run.** Every
  deployment in the repository fires the `deployment` event (`production`,
  `worker`, `start-tests`). For any other environment, `changes`, and with it
  every job, is skipped. The gate is skipped too and reports as
  `Not a test deployment`, never as `Test Checks`. `analysis`, which does
  not need `changes`, carries the same environment condition itself.
- **The gate runs on `always()`.** A cancelled run then reports the gate as
  failed. With `!cancelled()` it would report it as skipped.
- **A pull request's test run is started by a `deployment`, never by
  `workflow_dispatch`.** Checks from a `workflow_dispatch` run on a PR head
  branch do not satisfy a required status check. GitHub evaluates only `push`, `pull_request`,
  `pull_request_review`, `pull_request_target`, `deployment` and
  `deployment_status` runs for that. `workflow_dispatch` remains for master and
  for manual full runs; their `Test Checks` gate nothing.

## Starting a test run

Something creates a deployment of the branch to the `test` environment. That
deployment must be created with a token other than a workflow's `GITHUB_TOKEN`:
GitHub does not start workflows from events that `GITHUB_TOKEN` creates. Three
ways, none of which CI depends on:

1. **The FlowTree controller.** A workstream can name the CI action to take when
   one of its jobs finishes with nothing to commit, i.e. when the review loop
   has ended. Starting a test run is that action. `register-workstream` sets
   it (`SETTLED_CI_TRIGGER`, default `deployment:test`) on every branch's
   workstream, including one that already exists. `auto-review-submit` and
   `auto-resolve-python-submit` pass it for a workstream their submission
   creates, which is how a docs-only branch gets it. Every other workflow that
   registers a workstream or submits a job (the QA rounds, task planning, plan
   implementation, goal decomposition, plan review) sets it on those steps
   too, so a branch an automated workflow starts gets it from its first job,
   before its pull request has a pipeline run. This holds whether a step runs
   `submit-agent-job.sh` directly or through the `submit-staged-request.sh`
   wrapper (the staged auto-resolve and plan-implementation submit paths): the
   wrapper forwards the trigger from its own environment and can itself create
   the workstream. A workstream without it
   leaves its PR unmergeable until someone starts the test run by hand.
   The controller also starts it when no review is coming for a validate run
   whose gates passed: `auto-review` publishes `gates_passed`, and
   `auto-review-submit` passes it as `SETTLE_WITHOUT_REVIEW`, which is `false`
   when any of the gates `auto-review` does not wait for
   (`checkstyle-integrity-check`, `vendor-promotion-log`,
   `agent-volume-isolation`, `docker-build`; the submit job lists them in its
   `needs` for this alone) failed or was cancelled. `deploy-rehearsal` is not
   among them: it runs for up to 90 minutes, and waiting for it would hold every
   review that long. The submit step names it as `SETTLE_AFTER_JOB` instead:
   the submission goes to the controller without the settlement (it says only
   that the gates passed, `gatesPassed`), so a review it
   dispatches goes ahead at once, and only when no review is coming does
   `submit-agent-job.sh` wait for the rehearsal and ask again, starting the test
   run only if the rehearsal succeeded. A failed, cancelled or unreadable
   rehearsal records the submission as stopped and never produces `settled-ci`.
   The controller also starts the run only while the commit the review settled
   is still the branch head; a newer head is answered `SUPERSEDED` and nothing
   is recorded on the older commit. When the
   controller then refuses the pass because automated jobs are off, or skips it
   because the same pass already ran on the head commit (only a companion
   branch moved), it starts the test run of every repository in the pair and
   `submit-agent-job.sh` marks the head with the `settled-ci` status, which the
   labeller reads as `ci: full tests`. A failing gate never settles this way,
   and a test failure while automated jobs are off still dispatches no fix
   (`ci: needs attention`). See "Pull request pairs" in `tools/ci/README.md`.
   `tools/tests/test_settled_ci_registration.py` pins this.
2. **The `Start Tests` workflow** (`start-tests.yaml`). Dispatch it on master and
   name the branch. It creates the deployment with the `START_TESTS_TOKEN`
   secret of the `start-tests` environment: a fine-grained token with
   Deployments read/write. Restrict that environment's deployment branches to
   master, because `workflow_dispatch` runs the file from the dispatched ref.
   It resolves the `branch` input against `refs/heads/` (with the workflow's own
   `GITHUB_TOKEN`, `contents: read`) and refuses a raw SHA or a pull ref before
   deploying, so this manual button cannot create a test deployment of
   fork-controlled code — the trust rule below, enforced at the button.
3. **One REST call** with your own token:
   ```bash
   echo '{"ref":"<branch>","environment":"test","auto_merge":false,
          "required_contexts":[],"transient_environment":true}' |
     gh api --method POST repos/almostrealism/common/deployments --input -
   ```
   `auto_merge` must be `false`: the default merges master into the branch
   first.
   `tools/ci/start-pending-test-runs.sh` makes that call for every open pull
   request whose head has no test run yet. It reports what it would do unless
   given `--apply`, skips forks and branches without the deployment trigger, and
   also re-runs a cancelled master push run. `required_contexts` must be empty: the default refuses to deploy until
   every commit status has passed.

A deployment run tests the branch head itself, not the pull request's trial
merge with master. Master's own test run after the merge covers the
combination. Layer gating in a test run diffs against the merge base with
`origin/master`, which is what the PR diff shows. At the end the gate posts
`success` or `failure` on the deployment, so the PR shows the outcome. That
status is informational only.

The `deployment` trigger runs `analysis.yaml` **from the branch**, so a branch
created before this split must merge master before it can have a test run.
It also means a test run carries the same trust as a `pull_request` run of a
branch in this repository: both execute the branch's own workflow file with
the repository's secrets, so the deployment trigger grants a branch nothing
its pull request does not already have. Only a token with deployment write
access can start one. **Never create a test deployment of a fork's commit**
(a SHA or `refs/pull/N/head`): that would run fork-controlled workflow code
with secrets that a fork's `pull_request` run never receives. Every supported
way of starting a test run names a branch of this repository.

## Concurrency across the two modes

The workflow's concurrency group is keyed by branch name **and mode**
(`build-and-test-<head repo>-<branch>-validate` / `-test`; the head
repository keeps same-named branches of two forks apart). The two modes must not share
a group. If they did, starting a test run would cancel the validate run of
the same commit, and a cancelled validate run reports `All Checks` as failed,
which blocks the merge until validation is re-run. (This happened on the
first live test run.) The group uses the branch name, not `github.ref`,
because a `pull_request` run's ref is `refs/pull/N/merge`.

A new push must still stop a test run working on the commit it replaced. The
validate run's `cancel-superseded-test-runs` job does that: it cancels the
branch's queued and in-progress `deployment` runs whose head SHA is not its
own. It runs only for pull requests from this repository: a fork's branch has
no test runs, and a fork PR that shares a name with one of this repository's
branches must not cancel that branch's test run. It is the only job in the pipeline with `actions: write`. For that
reason it runs its few API calls inline from the workflow file and checks
out no branch code. Master queues as before.

A deployment to any other environment (`production`, `worker`,
`start-tests`) starts a run that skips every job. That run gets a group of its
own (`-not-a-test-<run id>`). In the branch's `-test` group it would take the
one pending slot and cancel the run queued there. On master, every `worker`
deployment from `Auto-Resolve Submit` used to cancel the queued push run of the
latest merge.

## Test Execution Limits for Agent-Submitted Jobs

This section is about agents and job submitters, not about `analysis.yaml`'s own test
matrix (the `test`/`test-flowtree`/`test-media`/`test-mac`/`test-media-mac` jobs above
run their full assigned scope, unaffected). The rule is: **agents and job submitters
may never run the full test suite, a module's whole suite, or a CI shard.** A test
invocation must select tests explicitly and narrowly (Maven: `-Dtest=Class#method`, not
a bare `-Dtest=Class`, and not `test`/`verify`/`install`/`package`/`deploy` with no
selector at all; pytest: explicit node ids), and every test or build invocation needs a
timeout of at most 2400s (40 minutes). `AR_TEST_GROUP`/`AR_TEST_GROUPS` — this pipeline's
own shard-partitioning mechanism — is reserved for the CI workflow matrix and must never
appear in a command an agent or job submitter runs.

This exists because of a 2026-09-16 incident: an operator-submitted job's
`post_completion_command` ran a full `mvn install` followed by an entire `engine/utils`
CI shard, with a 3600s timeout and 2 retries. It burned over three hours on a runner, and
the retry sessions weakened pre-existing tests to force a pass. Written guidance alone
did not stop it, so the rule is enforced mechanically at job-submission time and at the
MCP test runner, with no operator bypass at either surface; the interactive-session Bash
hook below is a partial backstop, not yet a closed surface (see its own entry):

- `workstream_submit_task` (`tools/mcp/manager/execution_limits.py`) rejects a
  `post_completion_command`/`command` that runs a broad Maven phase or an unscoped
  pytest invocation, rejects a `post_completion_timeout_seconds` above 2400, and lints
  the `prompt` text itself for English instructions to run something broad.
- The controller's `/api/submit` endpoint applies the same command validation
  (`io.flowtree.jobs.PostCompletionCommandValidator`) and clamps the timeout to 2400s,
  so a direct API call cannot bypass what `workstream_submit_task` already rejects.
- The `mcp__ar-test-runner__start_test_run` tool rejects `test_group`/`test_groups`
  outright and caps `timeout_minutes` at 40, with no bypass.
- Two `PreToolUse` Bash hooks restrict what a running agent session can do directly.
  `.claude/hooks/block-mvn-test-direct.sh` blocks `mvn test`/`integration-test`,
  `verify`/`install`/`package`/`deploy` without `-DskipTests`, and any assignment of
  `AR_TEST_GROUP`/`AR_TEST_GROUPS`. `.claude/hooks/block-pytest-broad-run.sh` blocks a
  pytest run with no path, with a directory, or with more than 5 test files or 40 node
  ids. They parse command text, so they are backstops rather than a closed surface.
- `tools/ci/prompts/**`, the auto-resolve prompt builders, must never instruct an agent
  to run something broad — see [`tools/ci/README.md`](../../tools/ci/README.md#test-execution-limits).
