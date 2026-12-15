# CI Pipeline — Guidelines for Claude Code

This file is the authoritative reference for understanding and modifying the CI
pipeline in `.github/workflows/analysis.yaml`. **Read this file before touching
any CI configuration.**

---

## Module Dependency Graph

The project has a strict layered architecture. Dependencies only flow downward
(higher layers consume lower layers; lower layers never depend on higher ones).

```
Layer 6 — Studio
  studio/compose    → music, ml
  studio/music      → audio
  studio/spatial    → compose
  studio/experiments→ compose, ml-onnx, ml-djl, ml-script, utils
  studio/bioscience → biology, ml

Layer 5 — Extern
  extern/ml-djl     → ml
  extern/ml-onnx    → ml
  extern/ml-script  → ml

Layer 4 — Engine
  engine/utils      → space, chemistry, optimize
  engine/utils-http → utils
  engine/ml         → utils
  engine/audio      → utils
  engine/optimize   → graph
  engine/render     → space, utils

Layer 3 — Domain
  domain/graph      → geometry, heredity
  domain/space      → graph, physics
  domain/physics    → time, color
  domain/color      → geometry, stats
  domain/chemistry  → physics, heredity
  domain/biology    → chemistry, graph
  domain/heredity   → time

Layer 2 — Compute
  compute/algebra   → hardware
  compute/geometry  → algebra
  compute/stats     → algebra
  compute/time      → geometry

Layer 1 — Base
  base/hardware     → collect
  base/collect      → code
  base/code         → relation, io
  base/relation     → meta
  base/io           → meta
  base/meta         (root — no AR dependencies)
```

### Standalone Modules (above engine layer)

These modules are **not part of any named layer** and have their own test jobs or
run in the build job. They depend on engine-layer modules but nothing in the
named layers depends on them.

```
flowtree/api          → utils
flowtree/base         → io
flowtree/graphpersist → utils
flowtree/agents       → flowtree/base, meta
flowtree/python       → flowtree/api
flowtree/runtime      → flowtree/api, flowtree/base, flowtree/agents, flowtree/python, flowtree/graphpersist, utils-http
tools                 → ml
```

(Artifact IDs: `ar-flowtreeapi`, `ar-flowtree-base`, `ar-flowtree-agents`, `ar-flowtree-python`, `ar-flowtree-runtime`, `ar-graphpersist`.)

**Critical facts:**
- `flowtree/runtime` CONSUMES engine-layer modules. No named layer depends on the flowtree family.
- `tools` CONSUMES `ml` (engine layer). Tools tests run in `code-policy-check`
  and `test-timeout-check`, not in any layer-gated job.
- `flowtree/api`, `flowtree/base`, `flowtree/agents`, `flowtree/graphpersist`, and `flowtree/python` are only consumed by the flowtree family.
- `flowtree/agents` holds the `AgentRunner` abstraction + `ClaudeCodeRunner`; the runtime
  depends on it (not the reverse), and the registry's hard-wired `ClaudeCodeRunner::new`
  default is now in this module — runners that need flowtree/runtime types must
  register themselves via `AgentRunnerRegistry.register(...)` from a higher module.

---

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
build-runner selection" below): it asks the FlowTree controller for the first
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
- **A test run is started by a `deployment`, never by `workflow_dispatch`.**
  Checks from a `workflow_dispatch` run on a PR head branch do not satisfy a
  required status check. GitHub evaluates only `push`, `pull_request`,
  `pull_request_review`, `pull_request_target`, `deployment` and
  `deployment_status` runs for that. `workflow_dispatch` remains for master and
  for manual full runs; their `Test Checks` gate nothing.

### Starting a test run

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

### Concurrency across the two modes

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

---

## How Layer-Gating Works

The `changes` job detects which top-level directories changed and sets flags:

| Flag               | Directory                  | Jobs gated on it                |
|--------------------|----------------------------|----------------------------------|
| `base_changed`     | `base/`                    | `test`                           |
| `compute_changed`  | `compute/`                 | `test`                           |
| `domain_changed`   | `domain/`                  | `test`                           |
| `engine_changed`   | `engine/`                  | `test`, `test-media`             |
| `extern_changed`   | `extern/`                  | `test-media`                     |
| `studio_changed`   | `studio/`                  | `test-media`                     |
| `python_changed`   | any `*.py` + `tools/mcp/requirements.txt` | `python-tests`    |
| `evals_changed`    | any file under the ar-manager Dockerfile's docs-stage COPY roots (`docs/`, `CLAUDE.md`, `base/`, `compute/`, `domain/`, `engine/`, `extern/`, `studio/`, `flowtree/`, `tools/`, `.github/`, `.claude/`, `scripts/`) | `python-evals` |
| `agent_protection_changed` | `tools/ci/agent-protection/` | `python-tests` (the branch-check shell suites) |
| `infra_classifier_changed` | `tools/ci/infra-failure.sh`, `tools/ci/rerun-flaky-tests.sh`, `tools/ci/github-api.sh`, `tools/tests/test-infra-classification.sh`, `tools/tests/test-github-api-retry.sh`, `.github/workflows/analysis.yaml` (its auto-review wiring is the classifier's other half) | `python-tests` (the classifier shell suite, the `gh api` retry-helper shell suite, and the `test_remediation_job_exclusivity.py` wiring tests) |
| `host_install_changed` | `flowtree/runtime/agent/linux/`, `flowtree/runtime/agent/host/` | `python-tests` (`test_linux_host_install.py`'s `ScriptHygieneTests` shellcheck lint of the host install scripts) |
| `agent_isolation_changed` | agent compose/entrypoint + isolation validator (+ `analysis.yaml`) | `agent-volume-isolation` |
| `images_changed`   | Dockerfiles, `.dockerignore`, compose, `tools/mcp/`, `tools/tracker/`, `docs/`, `CLAUDE.md` | `docker-build` |

**No flag exists for `flowtree/` or `tools/` Java code.**
Changes to those directories set `code_changed=true` (triggering the build) but
no layer flag — so all layer-gated test jobs are skipped. This is intentional:
flowtree tests always run in the `test-flowtree` job regardless of what changed
— with one gate: `test-flowtree` needs `python-tests` success-or-skipped. The
flowtree runtime drives the Python tooling (which is also why it is not gated
on Java changes), so when the Python suite ran and failed there is nothing sound
for the Java suite to prove. The gate also keeps the remediation paths apart: a
python failure goes to `auto-resolve-python`, while `test-flowtree` is a
long-running, retry-eligible job whose failures belong to `auto-resolve`. `python-tests` is
skipped only by its own path gate, never by an upstream failure, so that
`skipped` is unambiguous.
The `python_changed` flag is a path-based (not layer-based) flag that gates
`python-tests`; Python sources are not part of the layered Java module graph.
`evals_changed` is the same kind of flag for `python-evals` (see "What the
`python-evals` job covers" below).
The `agent_isolation_changed` flag is likewise path-based and gates
`agent-volume-isolation` (folded in from a former standalone workflow).

### What the `python-evals` job covers

Runs the consult evaluation set, `python3 -m unittest discover -s
tools/mcp/manager/eval`. The evals run the real consult pipeline over the
documentation corpus and snapshot index staged from the checkout (the corpus as
the ar-manager Dockerfile's `docs` stage copies it), so their inputs are the
repository's docs and sources, not only Python. They used to run inside
`python-tests`, which is gated on Python sources: a docs-only change broke them,
nothing ran them on that pull request, and the breakage first appeared after
merge, in `coverage-qa` (which runs the same discovery as `python-tests`).

`eval/` is deliberately **not a package** (no `__init__.py`), so the
`tools/mcp/manager` discovery in `python-tests`, and in
`fetch-latest-coverage.sh`, does not reach it. Gated on `evals_changed`, which
fires on a change to any file under the trees the Dockerfile's `docs` stage
stages: the corpus and the snapshot index are built from those trees, and the
index records *every* file under them in its `paths` set — not only the doc and
source suffixes it reads for content — which the consult pipeline checks
path-shaped mentions against, so a file of any type being added, renamed or
deleted can change the eval's grading. That root set is exactly what
`run_consult_eval._docs_stage_copies()` parses from the Dockerfile;
`tools/mcp/manager/Dockerfile` (whose COPY directives define it) and the eval
data both live under `tools/` and are covered with it. It is **not** gated on
`code_changed` (see the sanctioned exception under "Changing layer flags").
Depends only on `changes`. Uploads `python-evals-output`
on failure, which `auto-resolve-python` quotes alongside `python-tests-output`.
Part of `all-checks` (skipped → treated as passing).
`tools/tests/test_python_evals_job.py` pins all of this.

A scripted eval answer cites evidence by content, `[D:<path>@"<phrase>"]`,
never by line: the corpus is the live checkout, so a line anchor moved to
another chunk whenever anything above it was edited. A line anchor is rejected.

### What the `agent-volume-isolation` job covers

Runs the Python validator (`tools/ci/validate_agent_volume_isolation.py`) and its
unit tests, enforcing that FlowTree agent containers cannot share a writable
volume. Path-gated on `agent_isolation_changed`; depends only on `changes` (no
Maven build). Does not upload coverage. Part of the `all-checks` gate (skipped →
treated as passing).

### Remediation jobs: `auto-review`, `auto-resolve-python`, `auto-resolve`

Three jobs decide what a coding agent is sent to do about a pipeline, and each
**attempt of a run submits at most one of them** — two agents on one branch make
conflicting edits and at least one of them fails.

| Job | When | Prompts | Submission |
|-----|------|---------|------------|
| `auto-resolve-python` | `python-tests` or `python-evals` failed | Python test failure | At once, from this run |
| `auto-review` | validate runs (`pull_request`) only, any attempt but at most one handoff across them, `python-tests` and `python-evals` not failed | build failure → code policy → quality gates → docs-only review → general review (first match; always submits — a gate that failed without a recorded cause gets the general review with a note not to chase it) | As soon as the gates report, from this run |
| `auto-resolve` | test runs only (`run_tests`), any attempt with a failed job and the final attempt, `python-tests` and `python-evals` not failed | long-running test failures (a regression confirmed on two or more backends at once, anything else on the final attempt), test-job crash and incomplete execution (final attempt) | Staged; `auto-resolve-submit.yaml` submits it after the run instead of retrying |

The docs-only review (`docs-review.txt`) reviews and improves documents and
**never implements a plan**, and it keeps its edits under `docs/` so the branch
stays on that route. A plan branch's first commit is always docs-only, so this
route reaches every plan as soon as it is proposed; it once sent the
implementation prompt (`verify-completion.txt`) and so carried out every plan
before anyone had read it. Implementation starts only when the owner approves
the plan — by marking its draft pull request ready for review, which the
`Plan Ready` workflow turns into a `verify-completion.yaml` dispatch (see below),
or by dispatching that workflow by hand. The docs-only review runs on a draft
plan PR exactly as on any other PR (GitHub fires `pull_request` for drafts), and
that is wanted: it is what improves the plan before approval.
`tools/tests/test_remediation_job_exclusivity.py` pins that `auto-review`
cannot reach the implementation prompt.

The early two exist so that an agent reaches a stopping point — gates green, no
simple fixes or review comments outstanding — before anyone pays for the
long-running suites. The quality gates are deterministic, so there is nothing to
retry before acting on them. `auto-review` runs in validate runs, where the
long-running lanes do not run at all (see "Validate and Test Runs"), and its
prompts say that test results are not yet known. The
long-running jobs (`test`, `test-flowtree`, `test-media`, the mac and CL lanes)
are flaky, so a failure of theirs is handed to an agent at once only when it is
a regression confirmed on two or more backends (`classify-failures.py`'s
`confirmed_count`: not a timeout, failing on two of the native, Metal, OpenCL,
CUDA and JVM lanes in the same attempt). Every other failure waits until
`rerun-flaky-tests.sh` has spent its retries. `auto-resolve` runs on every
attempt of a test run, stages a confirmed regression on the attempt it appears
and anything else on the final attempt, and the retry gate submits an attempt
that staged a request instead of retrying it.

A failed job outside the long-running lanes is deterministic unless its log
shows an infrastructure failure: a dependency or plugin that could not be
downloaded, a dropped or timed-out connection, a 5xx or a 429 rate limit from a
package host, a runner that shut down or lost contact, or a full disk
(`INFRA_SIGNATURES` in `tools/ci/infra-failure.sh`). That covers the `analysis`
job too: its coverage merge downloads jacoco-cli, and a rate-limited download
there fails `analysis` and then `Test Checks`. Logs are matched with their ANSI
colour codes stripped, and fetched with `gh api --allow-escape-sequences`: a
current `gh` refuses to print a response containing escape sequences, and every
GitHub job log has them, so without the flag no log could be read and nothing
was retried. The retry gate retries such a run up to the same
attempt limit. It never reaches an agent, because `auto-resolve` stages nothing
when no test job failed, so a test run still failing on infrastructure at its
last attempt is left for a person. One failed download in
`test-timeout-check` would otherwise skip every test lane and leave the run
with neither a retry nor a remediation. A log that cannot be read is neither
infrastructure nor deterministic but unknown: the fetch retries before giving
up and reports a persistent failure as a `::warning::`, and an unreadable log
on a `*-check` validator, the `build` job or the `analysis` job is retried while attempts remain
rather than silently called deterministic (bounded by `MAX_ATTEMPTS`; the final
attempt proceeds exactly as a deterministic failure would, so nothing is
masked).

The same classification is what keeps a validate run's infrastructure failure
away from an agent. `auto-review` runs before the retry gate sees the run, so a
`test-timeout-check` that failed on a plugin download once routed there as a
quality-gate finding and dispatched an agent with nothing to fix. `auto-review`
now classifies its failing gates with the same `tools/ci/infra-failure.sh` (so
the two paths cannot drift) and, when **every** gate it would report failed on
infrastructure, suppresses the submission and lets the retry gate re-run the
pipeline. It is conservative: a readable gate failure that is not
infrastructure, an unreadable log, or an unreachable jobs API all leave the
dispatch in place, so a genuine finding is never suppressed.

Because the retry gate re-runs those gates on a later attempt, `auto-review`
runs again there rather than only on attempt 1: a validate run whose attempt 1
suppressed its dispatch as infrastructure would otherwise be stranded — no
review agent sent and no test run started — when a later attempt passes. It
stages at most once across the run's attempts: a "Detect an earlier attempt's
review handoff" step checks the artifacts API for an earlier attempt's
`auto-review-request` (the same artifact the retry gate's auto-resolve-request
check keys on) and stages nothing when one exists, so a retry never starts a
second review round. A failed query favours the handoff, since the controller's
`STARTED_AFTER` guard still refuses a genuine duplicate.

Exclusivity is structural, not a handoff between jobs:

- `auto-review` and `auto-resolve` never run in the same run: `auto-review`
  runs only for a `pull_request` event (a validate run) and `auto-resolve` only
  when `changes.outputs.run_tests` is true, which it never is for a
  `pull_request` event. Within a test run `auto-resolve` stages at most once,
  and an attempt that staged is submitted, not retried. `MAX_ATTEMPTS` on the
  `auto-resolve` job and in `auto-resolve-submit.yaml` must be equal: the
  final attempt is the one whose unconfirmed failures reach an agent. Change
  one number and you must change the other. `auto-review` runs on every attempt
  but hands off at most once: a retry re-runs it whenever one of its inputs
  failed, and the agent it submitted on an earlier attempt — submitted minutes
  into that attempt — is very likely still working when a later attempt comes
  around, so it stages nothing once an earlier attempt of the run staged a
  request. That single-handoff rule is also what lets a validate run re-run for
  an infrastructure failure hand off from its passing attempt instead of
  stranding the pull request.
- A `python-tests` or `python-evals` failure skips both `auto-review` and
  `auto-resolve`, a `python-tests` failure also skips `test-flowtree` (which
  gates on python-tests success-or-skipped), and either is never
  retried by `rerun-flaky-tests.sh`, so `auto-resolve-python` is its only
  submission.
- Retries happen when a long-running test job (`test`, `test (N)`,
  `test-*`) failed, i.e. the pipeline got past the gates to the slow stage, or
  when any other failed job's log matches `INFRA_SIGNATURES` in
  `tools/ci/infra-failure.sh` (an infrastructure failure, not a defect in the
  commit). A gate that fails on the code itself is never retried.

`tools/tests/test_remediation_job_exclusivity.py` pins all of this.

**No job that runs pull request code holds controller credentials.**
`auto-review` and `auto-resolve-python` run the branch's prompt builders, so they
only stage a request (`auto-review-request`, `auto-resolve-python-request`); a
separate `auto-review-submit` / `auto-resolve-python-submit` job checks out the
default branch and sends it with `tools/ci/submit-staged-request.sh`, which reads
`submit.env` through a key allowlist instead of appending it to `$GITHUB_ENV`.
`auto-resolve-submit.yaml` uses the same script. Keep any new submission path on
that pattern.

This guards against pull request *scripts*, not against a pull request's edit to
the *workflow*: a `pull_request` run uses the workflow from the PR's merge with
the base, and any job in it can read a repository secret, so a branch that edits
`analysis.yaml` can reach `FLOWTREE_CF_ACCESS_CLIENT_SECRET` (as it can through
`register-workstream`). `verify-completion.yaml` has the same exposure by a
different route: `workflow_dispatch` runs the workflow file from the dispatched
branch, so the framework checkouts in the `implement-plan.yaml` it calls protect
the secret from the branch's scripts but not from the branch's edit to that YAML. Moving the submission into
a reusable workflow on the default branch would not close this, because the
branch's caller YAML still decides which jobs receive the secret; closing it
needs the secret scoped so that a branch's workflow cannot read it at all.
This is accepted for now, since pipelines do not run for
pull requests from outside the organization and agent commits cannot change CI
files outside `ci/...` branches. The fix is tracked in the ar-manager tracker
("Keep FlowTree controller credentials out of pull_request workflow runs").

`auto-review-submit` sets `DELAY_SECONDS: "300"`. `auto-review` reports as soon
as the gates do, which can be before GitHub Copilot has finished reviewing the
same push (about eight minutes), and a review agent that starts before those
comments exist cannot act on them. The controller holds the job for the delay
before dispatching it. The delay comes from the submit job's own environment,
never from the staged request.

`STARTED_AFTER` is the controller's stale-submission guard: it skips a job when
anything was submitted on the workstream after that time. The early submitters
send the pipeline's start (`needs.changes.outputs.started_at`). `auto-resolve`
stages none; `auto-resolve-submit.yaml` sends the start of the attempt that
staged the request (`workflow_run.run_started_at`, which moves forward with each
re-run). The slow path is attempt-scoped: measured from the pipeline's start,
auto-review's own attempt-1 submission counted as newer work and the controller
skipped every auto-resolve that followed one (run 36380449113). A skip is a
successful response, so `submit-agent-job.sh` reports it as a warning and in the
step summary rather than failing the step.

When a Metal lane (`test-mac`, `test-media-mac`, or any matrix entry of them)
failed in the attempt being resolved, `auto-resolve-submit.yaml` submits with
`REQUIRED_LABELS={"platform":"macos"}`, so the agent lands on a Node that can
reproduce the failure. `tools/ci/remediation-required-labels.sh` decides this
from the run's job list in the GitHub API, never from the staged request, and
fails the step if it cannot list the jobs rather than submitting unpinned.

No remediation job declares `environment:` — in a `pull_request` run that
attaches a deployment status to the PR head, and an abandoned one shows as a
spurious "had a problem deploying" red X. `auto-resolve-submit.yaml` keeps its
`worker` environment as an emergency bulkhead; approval is not a design
assumption, and the early jobs do not go through it. None of the remediation
jobs is part of `all-checks`.

Every prompt a route builds against a branch carries the same shared
branch-feedback block — the pull-request review-comment policy *and* the rule
that every TODO the branch adds is a finding to fix or file — patched in from
`tools/ci/prompts/pr-feedback.txt` by `append_branch_feedback`, which also
appends CI's computed list of the branch's new TODOs (from
`extract_branch_todos.py`). So whatever a remediation session was dispatched
for, it leaves every review comment and every new TODO accounted for before it
finishes, even when its own task needs no code change (see `tools/ci/README.md`).

**`PROTECT_TEST_FILES` is on only for the jobs sent to make failing tests
pass.** It turns on the harness's per-job test lock (`TestMethodProtection`;
see `flowtree/runtime/docs/file-staging.md`): every test method that exists
on master stays exactly as it is for that job. An agent sent to fix a failing
test has repeatedly loosened it instead, which fails `test-integrity-check`,
which dispatches an agent to restore it, which fails the test again — the lock
breaks that loop. So the "test failures", "test job crash" and "python test
failures" requests set it to `"true"`, and every other request (build failure,
code policy, quality gates, docs-only review, general review, incomplete test
execution) sets it to `"false"` and is held to `test-integrity-check` alone,
the rule every branch meets. `tools/tests/test_analysis_yaml_protect_test_files.py`
pins that mapping. The early submit jobs set the flag themselves;
`submit-staged-request.sh` lets a staged request turn it on but never off, and
`submit-agent-job.sh` defaults it to off. The lock's protected paths are
`src/test/`, `src/it/` and the CI directories, so for the Python-failure job it
adds nothing over `test-integrity-check`'s Python step; the Python suites under
`tools/` are not in them. In `master-agent-dispatch.yaml` the
performance, consolidation, PDSL-migration and flaky-test-hunt rounds keep it
on, because their premise is that existing tests stay the reference.
A consumer repository that calls `qa-round.yaml` with `protect-test-files:
"true"` gets the same lock and the same pre-commit `detect-test-hiding.sh`
audit even though it carries no `tools/ci/agent-protection/`: the harness
reads those scripts from the framework checkout the round clones beside the
consumer's (the workstream's dependent repository), at that checkout's
merge-base (`AgentProtectionTooling`; see
`flowtree/runtime/docs/file-staging.md`, "Consumer repositories").

**A required test job's `failure` result must never go unresolved on
`auto-resolve`'s attempt.** The `Check for incomplete test execution` step
reads every required job's raw `needs.<job>.result`, and when any is `failure`
it decides the route by *where in the job* the failure happened rather than
treating every `failure` as a crash. It lists the failing jobs' steps from the
run's jobs API and runs `tools/ci/classify-job-failures.py`: a job whose failed
steps all precede its first Maven/test step failed in setup — `setup-java`
timing out on the JDK host (the incident this split addresses), checkout, cache
restore or build-artifact download — which is **environmental**, reported in the
summary and assigned to no agent, because the pipeline already retried three
times before auto-resolve. A failure at or inside the Maven/test step is a real
crash and still routes to the crash prompt (`build_failed_in_tests=true`). A
mixed run routes only the genuine crashes and lists the environmental ones. When
the jobs cannot be classified (an older checkout without the script, or the jobs
API is unreachable) the step falls back to the crash route — the conservative
default that never drops a real failure. For the same reason the step passes the
ids of the failing required jobs to the classifier, which counts any of them with
no failed run in the payload as a crash: an empty or partial jobs response can
never turn a real failure into a zero crash count. A payload holding fewer jobs
than its declared `total_count` counts one crash too, because an omitted matrix
run (a crashed `test-media-cl (5)`) is invisible to id-level accounting while
another run of the same job is present. The test step is identified
by "test(s)" in its name alone; "Maven" is not a marker, because the accelerator
lanes' "Select Maven repository" setup step runs before their
artifact download and restore.
`test-flowtree` originally had no `needs.test-flowtree.result` check here at
all — back when one job owned every prompt, a `test-flowtree` failure fell
straight through to a prompt claiming everything had passed. (The quality-gate
and general-review prompts now go out before test results exist, and say so.)

**Every required test job must upload a Surefire artifact the allowlist
keeps.** The "required" set is `analysis.needs` minus `build` — the same set
`all-checks` waits on (see "What the `analysis` job does" below), which
includes every test lane: CPU, flowtree, Metal and OpenCL.
`Filter to resolvable surefire reports` keeps only artifact names the
allowlist recognises and deletes the rest before
`parse-surefire-failures.sh` ever runs, so a job whose artifact name the
allowlist does not match has its real failures silently discarded — it still
routes correctly (via the `needs.<job>.result` check above), but through the
generic crash prompt instead of one naming the actual failing tests.
`test-flowtree` uploaded no Surefire artifact at all until this was fixed;
`test-media`'s (then `surefire-media-${{ matrix.group }}`) was uploaded under a
name the allowlist's `surefire-media` entry (no wildcard) could never match.
`tools/tests/test_auto_resolve_test_job_coverage.py` (see `tools/ci/README.md`)
pins both wirings for the full required set, so adding a job to
`analysis.needs` without wiring it into the failure-detection step and the
allowlist fails that test.

**A gate is reported to an agent only when its cause is known.** The message
`auto-review` builds becomes an instruction, and an agent handed "this branch
weakened its tests" will act on it. `test-integrity-check` therefore publishes
`failure_reason` — `enforcement-tampering`, `exfil-guard`, `test-hiding`,
`python-test-hiding` (a detector ran and found something), `infrastructure`
(a detector could not run), or empty — written by the step that reached the
verdict, since only that step knows whether a non-zero exit was a finding or a
crash. `check-quality-gates.sh` lists the four findings and reports nothing for
anything else, so a missing script, a skipped job, or a detector that died
blocks the pipeline for a human instead of being reported to an agent as a
finding against an innocent branch. `auto-review` still submits the general
review for such a run, with a note that the failed gate is not the agent's to
fix. When adding a detector to that job: emit a reason for the
finding, emit `infrastructure` for every other non-zero exit, and add the arm
to `check-quality-gates.sh` — `tools/tests/test_integrity_check_wiring.py`
holds the two ends together.

**A step must not assume its own scripts are in the checkout.** On a
`pull_request` the workflow file comes from the merge with the base, while the
checkout is `github.event.pull_request.head.sha` — the PR head alone. A step
added today therefore runs against every open PR's older tree, including PRs
whose head predates the script that step invokes; an unguarded
`chmod +x ./tools/ci/...` on such a run fails with "No such file or directory"
and, before this was fixed, reported that failure as an integrity violation.
Check the file is there first, and date its absence against the merge base:
absent there too means the branch predates it (benign), present there means it
was removed (a real finding) — and only once a merge base has actually been
established, since without one nothing about the branch is known.

An enforcement check is the exception: there, "the branch predates it" is not
benign, because skipping would let any branch based before the check existed
pass unchecked. The CI file lock and the Python test-hiding detector therefore
run a trusted copy of `tools/ci/agent-protection/` extracted from
`origin/master` (with `git archive`, into a temporary directory) when the head
lacks the script, and fail if even `origin/master` does not have it.
`tools/tests/test_enforcement_script_fallback.py` pins this. A new enforcement
step follows the same pattern.

**Plan-document identifiers never leave the plan directories.** Everything
under `docs/plans/` and `docs/qa/retrospectives/` is disposable, so the handles
those documents define — a document's dated name (`PLAN-<date>-<slug>`,
`RETRO-<date>`), a numbered item inside it, a retrospective ledger's proposal
slugs — must not appear in any other tracked file: code, workflows, prompts,
tests or formal documentation. `scripts/check-temporary-identifiers.py` reads
those identifiers from the plan documents themselves (so a new plan is covered
the moment it lands) and scans every other tracked file; it runs as a step of
the `checkstyle` job, publishes its own `identifiers_passed` output, and
`check-quality-gates.sh` reports a finding to `auto-review` as
`temporary-identifiers`, separately from Checkstyle's verdict. It is a content
check rather than an enforcement script, so a head that predates it skips it
with a notice. Because `checkstyle` is gated on `code_changed`, a docs-only
pull request is not checked until the next code change (or the master run)
scans the tree. `tools/tests/test_check_temporary_identifiers.py` covers the
script and its wiring. Which directories count as plan directories defaults to
these two; a repository adopting the pipeline whose plans live elsewhere names
its own in `AR_PLAN_DIRECTORIES` (comma-separated) or with `--plan-dir`, so the
check enforces and exempts its layout, and the commit tool does the same.

The same step also passes `--diff` with the change's diff against its merge
base with `origin/<base branch>` (`git diff --merge-base`), which adds a
second, diff-scoped rule for the generic shapes of ephemeral handles that no
plan document defines: tracker task, job, run, workstream and memory ids (bare
hexadecimal prefixes or full UUIDs), commit SHAs, and timestamped round branch
or workstream names (`<prefix>/<name>-YYYYMMDD-HHMMSS`). Only lines added
relative to the merge base are judged, so pre-existing code never blocks an
unrelated pull request, and on the base branch itself nothing is judged.
Hexadecimal strings are legitimate data (hashes, test vectors, colours), so a
hex token is flagged only near an identifying word — task, job, run,
workstream, memory, commit, SHA, tracker, id — while a timestamped branch name
is flagged anywhere. Hex is matched in either case (not mixed). Plainly
made-up fixture values — `0000`, `1234`, `abcd` or `cafe` among a value's first
eight digits, or a branch time of `000000` or `123456` — are not flagged,
generated and vendored files are skipped, and a genuine case is suppressed on
its own line with `temporary-identifier-ok: <reason>` (the reason, a word or
more, is required). The script runs no commands itself — the step computes the
file list and the diff and hands both to it — so agents can run it locally
under the exfiltration guard. The `checkstyle` gating above matters more for
this rule: a docs-only pull request's added lines are never part of a later
change's diff, so they are not judged at all.

**The vendor-promotion log is checked on every change, docs-only included.**
`scripts/vendor-promotion-log.py check` validates each entry file under
`docs/internals/vendor-promotion-log/` and refuses a recreated single-file log.
An entry is Markdown under `docs/`, which never sets `code_changed`, so the
check runs in its own `vendor-promotion-log` job that needs only `changes` and
is not gated on `code_changed`; `all-checks` evaluates its result. A head
without the script is judged by its merge base with `origin/master`: a branch
forked before the script existed skips the check with a notice, a branch whose
merge base has the script removed or renamed it and fails, so the validator
cannot be disabled by deleting it. A failed fetch or a missing merge base fails
the job rather than skipping it. `tools/tests/test_vendor_promotion_log.py`
pins the script and this wiring.

**A `.ftignore`-marked directory does not require review or re-testing.** A
directory holding a file named `.ftignore` is marked, recursively, as ignored
(presence-only; the file's contents are not interpreted). A change whose paths
all fall under ignored directories — a recorded vendor-promotion log entry, the
case this was built for — counts as "no change that requires review" everywhere
the pipeline asks whether something changed, so a review pass that only logs such
an entry settles the loop and starts the test run instead of dispatching another
review that logs another entry. The matching rule is defined once per language —
`tools/ci/ftignore.py` (CI) and `io.flowtree.git.FtignoreMatcher` (the FlowTree
controller) — driven by one shared fixture table so the two cannot drift.
Markers are resolved from the **trusted base/parent tree** the change is
measured against — the PR base in `changes`, the previous validate run's head in
`auto-review`, the commit's parent in the controller — never from the changed
tree, so a change cannot add its own `.ftignore` beside new code and exempt that
code from review and testing; and a `.ftignore` file is itself a reviewable
change, which is what makes base-tree resolution safe. The
`changes` job drops ignored paths before setting *every* path-based flag
(`code_changed`, the layer flags, `evals_changed`, `images_changed` and the
rest), so an ignored-only commit launches neither the test pipeline nor
`python-evals`/`docker-build`; `auto-review` skips the dispatch when the diff
since the previous validate run (its own workflow's run, not another's) is
ignored-only and uploads a `review-settled` marker the labeller reads; and the
controller settles such a non-dry-run job from
`JobCompletionEvent.isSettledWithoutReview`.
`.ftignore` means "not a change that needs review or re-testing", **not** "not
checked": the `vendor-promotion-log` job and every other gate still run. See
"The `.ftignore` marker" in `tools/ci/README.md`.

**A long inline comment is refused whatever wrote it.** Design and rationale
belong in javadoc; an inline comment is a line or two of nuance. One module,
`.claude/hooks/lib/inline_comment_check.py`, decides this, and every gate asks
it the same question about the same thing — the file as it will exist, and
which of its lines the change wrote:

| Gate | Where | What it can do |
|------|-------|----------------|
| Edit hook (`block-excessive-comments.sh`) | Claude Code `Write`/`Edit`/`MultiEdit` | refuses the edit |
| opencode plugin (`block-excessive-comments.ts`) | opencode `write`/`edit`/`apply_patch` | refuses the edit |
| Shell-write check (`check-source-writes.sh`) | after a Claude Code `Bash` call | reports; the file is already written |
| Commit tool (`ar-commit`) | the staged snapshot | refuses the commit |
| `Check for long inline comments` | a step of the `checkstyle` job | fails the job |

Only the last one holds for every route — a shell command, another agent
runtime, a merge, a person — so it is the gate; the others exist to say so
earlier. The step diffs the head against its merge base (`--unified=0`) and
runs `--diff`, publishes `inline_comments_passed`, and `check-quality-gates.sh`
reports a finding to `auto-review` as `inline-comments`. Every extension the
module governs is in the `changes` job's `CODE_FILES` pathspec, so a change to
only (say) TypeScript sources still runs `checkstyle`;
`test_inline_comment_check.py` pins that. Because a pull
request's checkout is its head, a head that predates the module's diff mode is
judged with `origin/<base>`'s copy rather than skipped: this is an enforcement
check, so "the branch predates it" is not a pass.

The module lexes the file rather than matching line starts, so `//` comments,
`/* */` blocks and a `/** */` block that documents nothing (inside a method
body, after code, before a closing brace) are all inline commentary, while
strings and text blocks are not. Four limits apply: comment-only lines in one
group (3), characters in one comment (180), characters in one group (300), and
comment lines and characters in any 15 lines of code (7 and 450), which is what
catches commentary alternated with one-line statements. A finding is charged to
a change when the change wrote any line of the group, so adding to or rewording
an old comment answers for the whole of it; a pre-existing comment the change
left alone is not judged. Javadoc on a declaration and the header before a
file's first line of code are exempt. PDSL and Protocol Buffers have no
documentation comment, so there the comment directly above a declaration (a
top-level PDSL item; any Protocol Buffers line that is not a closing brace) is
its documentation and may be any length, and every other comment is held to the
limits. There is no suppression marker. `test_inline_comment_check.py` is the
list of ways round the policy, each one refused; add the next one found there.

**The `ci/...` carve-out covers `.claude/hooks/` too, and covers comparisons
only.** Both the enforcement-tampering check and the exfiltration guard's
integrity comparison treat a `ci/` branch as out of scope, for the reason the
carve-out has always rested on: a change permitted to rewrite the workflow
could delete the step that runs the check, so comparing its edits obstructs
pipeline work without policing anything.

The guard's presence and registration checks (CHECK 1 and CHECK 2 in
`verify-exfiltration-guard.sh`) are **not** exempt on any branch, and the
distinction is the whole safety of the carve-out. An edit compared against the
base is a question about this branch's diff; whether the guard exists and is
registered in `.claude/settings.json` is a question about the tree an agent
session will run with. Lifting the first unblocks pipeline work. Lifting the
second would let a branch name disable the runtime guard for every session on
the branch — so a `ci/` branch may rewrite the guard, and may not remove or
unregister it. The policy detectors under `engine/utils` stay locked on every
branch.

### Branch checks: test integrity, the CI file lock, and agent-commit-validation

Three separate checks hold a branch's change set, each in the job where it
belongs:

- **`test-integrity-check` is the test rule.** An existing test may be edited
  but not weakened: `detect-test-hiding.sh` (Java patterns) and
  `detect-python-test-hiding.sh` (every base-branch `def test_*` survives, and
  a test file's assertion count does not fall), plus the
  enforcement-tampering check and the exfiltration guard. Instructions to
  agents cite this rule, not a stricter one.
- **The CI file lock runs in `changes`.** `check-ci-file-lock.sh` fails the
  first job when a branch not named `ci/...` changes `.github/workflows/` or
  `tools/ci/` (a controller-signed `Sensitive-File-Bypass` trailer lifts it).
  It needs only git, so a violating branch never gets as far as `build`.
  Nothing is dispatched for it: every other job needs `changes`. The harness
  applies the same lock before a commit exists (`protectCiFiles` in
  `FileStager`, on for every job but a signed-bypass or `ci/...` one), so an
  agent's workflow edit is dropped at staging rather than failing a pipeline.
  A signed bypass covers only the commits that carry it: every commit that
  changes a CI file must carry its own valid trailer.
- **`agent-commit-validation` rejects a change set that only edits master's
  tests** — every changed file a test file that exists at the merge-base, none
  of them gaining a new test. Those tests pass on master, so such a change set
  can only change what the suite reports. The job fails when it blocks, and
  the `override_integrity_checks` dispatch input lets a run through for a known
  false positive, as it does for the integrity checks. A head from before these
  checks were split carries the old validator; its retired exits (2, 4) are
  passed with a notice, and `check-quality-gates.sh` does not report their
  reasons to an agent.

All three scripts are on `test-integrity-check`'s protected list, and
`tools/ci/agent-protection/test-branch-checks.sh` covers them (run by
`python-tests` when `agent_protection_changed`).

### What the `build` job covers

The `build` job always runs when `code_changed=true`. It is the critical path
blocker for every job that compiles, tests or analyses the project, so it MUST
stay as short as possible; jobs that need only git do not wait for it (see
"Branch checks that need no build" below). It runs `mvn install -DskipTests`
and nothing else: it does not run tests and does not upload coverage.

**Its runner is chosen by the `select-build-runner` job**, which asks the
FlowTree controller for an idle self-hosted fleet carrying `ar-build` and falls
back to GitHub-hosted `ubuntu-latest` (see "Controller-driven build-runner
selection" below). Because it can run on either a hosted or a self-hosted
runner, its JDK and Maven-repository steps are keyed on `runner.environment`:

- **JDK.** `github-hosted` keeps `actions/setup-java`; `self-hosted` uses the
  shared `./.github/actions/select-jdk` action (no download), exactly as the
  self-hosted test lanes do.
- **Maven repository.** `github-hosted` restores the deliberately-built cache
  the `maven-cache` job produces, through `restore-maven-cache`; `self-hosted`
  uses `./.github/actions/select-maven-repo` (its host's persistent shared cache,
  else a per-runner subdirectory) and exports `MAVEN_REPO`.
- **Clear and upload.** The "Clear previously installed project artifacts" step
  and the artifact upload both use the repository Maven actually reads —
  `$MAVEN_REPO` when the self-hosted step set it, otherwise `~/.m2/repository`.
  On a self-hosted runner `MAVEN_REPO` is a per-runner subdirectory of the shared
  cache, never the shared root, so clearing `org/almostrealism` never touches a
  repository another runner shares. The clear step resolves the path once, in
  the shell, and publishes it as its `path` output; the upload's `path` input is
  `${{ steps.project-artifacts.outputs.path }}`. It never reads `env.MAVEN_REPO`
  in an action input, for the same reason the restore steps copy in the shell
  (see "Sharing the build").

`build` is **not** given `-T` (parallel reactor). `studio/compose` unpacks
`engine/ml`'s `proto`-classified artifact, which is attached at `ml`'s package
phase (the MDEP-98 ordering the `maven-cache` warm works around); a parallel
reactor is error-prone around that cross-module package-phase attachment, and a
clean `-T` build could not be verified here, so the conservative single-threaded
`mvn install -DskipTests` stands. The serial build is already short enough that
the runner choice, not `-T`, is where the time is won.

### Controller-driven build-runner selection

The `build` job's runner is chosen at run time by a small `select-build-runner`
job, so `build` lands on whichever self-hosted fleet is idle rather than on a
machine dedicated to it. The two jobs are wired like this:

```yaml
  select-build-runner:
    runs-on: ubuntu-latest
    outputs:
      runs_on: ${{ steps.select.outputs.runs_on }}
    # one inline-shell step: curl GET /api/runners/select?required=ar-build

  build:
    needs: [changes, select-build-runner]
    runs-on: ${{ fromJSON(needs.select-build-runner.outputs.runs_on) }}
```

**What the selector asks.** It calls the FlowTree controller's
`GET /api/runners/select?required=ar-build` through the Cloudflare Access tunnel
(`FLOWTREE_CONTROLLER_URL` plus the `FLOWTREE_CF_ACCESS_CLIENT_ID` /
`FLOWTREE_CF_ACCESS_CLIENT_SECRET` service token, the same credential the QA and
remediation submitters hold). The controller monitors the organization's
self-hosted runners through its existing GitHub token (`RunnerMonitor` /
`GitHubProxyHandler.listOrganizationRunners`, cached a few seconds) and returns
the `runs-on` label list of the first fleet, in a configured preference order,
that has an online, idle runner carrying `ar-build` — or `["ubuntu-latest"]`
when none does. The default preference is the CUDA fleet (`ar-ci-cuda`), then the
OpenCL/ROCm fleet (`ar-ci-cl`), then the Linux CPU fleet (`ar-ci`), then macOS
last (its runners are the scarcest). The owner reorders it with no commit by
setting `AR_CI_RUNNER_FLEET_PREFERENCE` on the controller.

**It never blocks or fails `build`.** The selector runs only inline shell over
that one API call, checks out no pull-request code (it holds the controller
credential, so the trust rule "No job that runs pull request code holds
controller credentials" applies — it is written like `register-workstream` and
`cancel-superseded-test-runs`), and **falls open to `["ubuntu-latest"]` on any
problem** (controller unreachable, timeout, bad JSON), with a notice in the step
summary. A fork pull request always builds hosted (it gets no secrets anyway,
and must never reach a self-hosted runner holding a PAT and a persistent Maven
volume). The repository variable `BUILD_FORCE_HOSTED`, set to any value, is the
emergency override that forces `ubuntu-latest` with no commit.

**The race is accepted, not engineered away.** A runner the controller reported
idle can become busy between selection and assignment; GitHub then queues
`build` until a runner matching the chosen labels is free. This is a brief wait,
not a failure, and trying to prevent it (reservations, retries) would add far
more complexity than it saves.

**Why a self-hosted fleet carries `ar-build` is a correctness point, not a
convenience.** The selection only ever lands `build` on a runner that is online,
idle and carrying `ar-build`; `build` produces only jars, so it needs no GPU and
no particular architecture, and it is bounded, so sharing a fleet with its test
lane costs at most a short queue, never correctness. If the controller's token
loses the organization "Self-hosted runners" read permission, the `/api/runners`
endpoint says so in its response and the selector falls open to hosted — it is
never silently stuck hosted with no explanation. The `select-build-runner` job is
scoped to `build` today, but the endpoint takes the required label and fleet
preference as inputs, so another job could reuse it.

### What the `maven-cache` job does

Produces the Maven dependency repository every GitHub-hosted job restores, so
the hosted jobs no longer rely on `actions/setup-java`'s `cache: maven` — which
saved the local repository only on a miss, from whichever hosted job finished
first (one that did not run jacoco), and so left `jacoco-maven-plugin` out of the
cache and re-downloaded it from Maven Central on every run. The job resolves the
full plugin and dependency set on purpose (`mvn package -DskipTests`, then
`dependency:go-offline`/`resolve-plugins`, the checkstyle plugin, and the
jacoco-cli distribution the `analysis` job unzips) and saves it with an explicit
`actions/cache` under a key of the pom hashes plus the manual
`HOSTED_MAVEN_CACHE_VERSION` prefix, with a `restore-keys` fallback. It warms
through `package`, not `test-compile`, because `studio/compose` unpacks
`engine/ml`'s `proto`-classified artifact in `generate-sources` and that artifact
is attached at `ml`'s package phase — so `test-compile` leaves the reactor
dependency unpackaged and the unpack fails deterministically (MDEP-98), which is
why the warm failed on every run until this was fixed. `package` does not
`install` (`build` remains the only job that installs), so the separation from
`build` holds. It saves
only when the warm step succeeded: cache keys are immutable, so a partial
repository saved under the exact key would stop every later run from re-warming;
a failed warm leaves the key unclaimed for the next run to fill. Gated on
`code_changed` like `build`; depends only on `changes`. **Nothing depends on it**
— it maintains the cache for subsequent runs (master's cache is readable by every
PR) rather than sitting on the critical path, so a warm-cache failure never
blocks a build or test lane. Every hosted Maven job restores it read-only through
the shared `restore-maven-cache` composite action (so no consumer re-saves a
partial repository), and a miss falls back to the network with the retry/backoff
in `.mvn/maven.config`. See "Hosted (`ubuntu-latest`) jobs" under "Maven
dependency caching" in `tools/ci/README.md`;
`tools/tests/test_hosted_maven_cache.py` pins the wiring, including that the save
and restore keys cannot drift.

### Re-run jobs and artifacts

A retry ("Auto-Resolve Submit" re-running failed jobs) runs jobs again inside
the same workflow run, so two rules hold for every artifact:

- **Every upload sets `overwrite: true`.** `upload-artifact@v4` refuses a name
  already used in the run otherwise, so a re-run job's `if: always()` upload
  would fail even when its tests passed, and `auto-resolve` on a retry would
  read the earlier attempt's report.
- **A download that can span attempts uses the REST route** (`github-token`,
  `repository`, `run-id`, with `actions: read`): the default lookup 404s on an
  artifact uploaded in an earlier attempt.

`tools/tests/test_build_artifact_sharing.py` pins both. One gap remains: a
re-run job that uploads nothing (it crashed before writing any report) leaves
the earlier attempt's report in place. The job still fails, so a remediation is
still warranted, but its prompt can name the earlier failures.

### Sharing the build

`build` is the only job that runs `mvn install`. It clears the
`org.almostrealism` tree the Maven cache restored, installs, and uploads that
tree as the `maven-installed-artifacts` artifact. Every job that used to run its
own `mvn install -DskipTests` — the three `tools` policy checks,
`test-flowtree`, every test lane, and `analysis` — downloads it instead:

- Jobs run `mvn test -pl <module>` with no `-am`, so Maven takes every other
  module from the local repository. "Download build artifacts" fetches
  `build`'s jars into `runner.temp`, and "Restore build artifacts" copies them
  into the repository Maven reads: `$MAVEN_REPO`, which the self-hosted lanes'
  "Select Maven repository" step exports (the shared `select-maven-repo` action —
  it prefers a host's persistent shared Maven cache and otherwise isolates per
  runner; see "Maven dependency caching" in `tools/ci/README.md`), otherwise
  `$HOME/.m2/repository`. The copy is done by the shell on purpose: those are
  environment variables, and an action input cannot rely on seeing a value an
  earlier step wrote to `GITHUB_ENV`.
- `analysis` downloads the jars to a temporary directory and hands the main
  ones to JaCoCo as `--classfiles`, rather than rebuilding for `target/classes`.

The restore is a download step and three lines of shell, not a script, on
purpose: a pull request runs the workflow from its merge with the base but
checks out its own head, which may predate any script added for this. A new
job that needs the project's artifacts restores them the same way and lists
`build` in `needs`; do not add another `mvn install`.

`checkstyle` does **not** depend on `build` and does not install anything: the
Checkstyle rules are Checkstyle's own modules and `checkstyle:check` resolves
no project dependencies, so it runs straight from the sources, in parallel
with `build`. Do not add an `mvn install` back to it.

### Branch checks that need no build

`test-integrity-check`, `checkstyle-integrity-check`, `deception-audit`,
`agent-commit-validation` and `assertion-density-report` read git history and
sources with bash (and python3, for the exfiltration guard verifier); none sets
up a JDK or restores `maven-installed-artifacts`. They need `changes`, not
`build`, and run in parallel with it, each gated on `code_changed` — the
condition they used to inherit from `build`. A broken build therefore no longer
hides their verdicts, and the test lanes, which require both `build` and
`test-integrity-check` to succeed, start as soon as `build` and the policy
checks finish rather than after a further serial step.
`tools/tests/test_build_artifact_sharing.py` pins this. A check added to this
group must stay free of Java; one that needs the project's classes restores the
artifacts and lists `build` in `needs`, as above.

### Every module with tests must be named by some job

A Maven module whose tests no job runs is worse than one with no tests: new
tests get added there and silently never execute, so the module reads as
covered. **Whenever you add a module to the root `pom.xml`, add it to a test job
in the same change**, even if it has no tests yet — that way the first test
committed to it runs immediately.

To audit the current state:

```bash
CI_RUN="base/hardware base/io engine/utils engine/utils-http engine/ml engine/render \
engine/audio extern/ml-onnx studio/music studio/compose studio/spatial studio/experiments studio/bioscience \
flowtree/api flowtree/base flowtree/python flowtree/agents flowtree/graphpersist \
flowtree/runtime tools"
for f in $(find . -maxdepth 3 -name pom.xml | grep -v target | sort); do
  m=$(dirname $f | sed 's|^\./||'); [ "$m" = "." ] && continue
  n=$(find "$m/src/test" -name '*Test*.java' 2>/dev/null | wc -l); [ "$n" -eq 0 ] && continue
  case " $CI_RUN " in *" $m "*) ;; *) echo "UNCOVERED: $m ($n test files)";; esac
done
```

Keep `CI_RUN` above in sync with the `-pl` arguments in the job steps.

### What the `test-flowtree` job covers

Runs one Maven invocation over **every** flowtree module —
`flowtree/api,flowtree/base,flowtree/python,flowtree/agents,flowtree/graphpersist,flowtree/runtime`
— and uploads JaCoCo coverage as `coverage-flowtree`. `api` and `python` carry
no tests today and are listed anyway, per the rule above. Gated on the same
validation prerequisites as the `test` job (`code-policy-check`,
`test-timeout-check`, `duplicate-code-check`, `test-integrity-check`) and runs in
parallel with `test`. Extracted from `build` because flowtree tests are slow and
would otherwise block every other job.

Also uploads Surefire reports as `surefire-flowtree` with `if: always()`, so a
`test-flowtree` failure is auto-resolved with the specific failing tests named,
not just a generic crash prompt. See "Auto-resolve's required-test-job
coverage" above and `tools/ci/README.md`.

### What the `test` job covers

Runs the main test suite for engine/domain/compute/base layers as a single
(non-matrix) job: `base/hardware`, `engine/utils`, `engine/ml`, `engine/render`
and `base/io,engine/utils-http`. It is driven by native RAM rather than the GPU
memory ceiling the accelerator lanes split around, so it no longer shards
`engine/utils`/`engine/ml` across groups. Skipped when none of those layers
change. Uploads `coverage-cpu`.

### What the `test-media` job covers

Runs `engine/audio`, `studio/music`, `studio/compose`, `studio/spatial`,
`extern/ml-onnx,studio/experiments` and `studio/bioscience` on a GitHub-hosted
`ubuntu-latest` runner as a single (non-matrix) job, like `test`. Runs after `test` (CPU lane, below). Skipped when
none of studio/extern/engine/domain/compute/base change. Uploads `coverage-media`.

### Tests excluded from the pipeline profile

`@TestProperties(excludeProfiles = TestUtils.PIPELINE)` makes `TestDepthRule`
skip a method via `Assume.assumeTrue()` when `AR_TEST_PROFILE=pipeline`, while
leaving it runnable locally. This is the sanctioned mechanism for a test CI
cannot host — prefer it over an early `return`, which reports the test as
**passed**. Note that `@TestDepth` and `longRunning()` will not do this: the
pipeline profile deliberately ignores both.

The table below lists the original three uses, each there because the test
needs an asset or port the runners do not have. It is **not** the full set:
about forty methods now carry the annotation (mostly heavy studio/compose
benchmarks), with no central registry, and nothing in `test-integrity-check`
flags the annotation being added to an existing test.
`knownIssue = true`, `highMemory = true`, and `audioDeviceRequired = true` also
always skip under the pipeline profile. (`audioDeviceRequired` additionally skips
under any profile on a host with no audio output, so CI runners with a working
device never play a test aloud.) Run `grep -rn "excludeProfiles *=" --include='*.java' .` for
the current list, and see
[`docs/internals/test-skip-gating-prevention.md`](../docs/internals/test-skip-gating-prevention.md)
for why adding any of these to an existing test must be treated as a skip, and
for the proposed ledger that would make each one a reviewed declaration. Drop
an annotation once the test's reason no longer applies:

| Test | Reason |
|------|--------|
| `OnnxPrototypeDiscoveryTest.discoverWithOnnxFeatures` (studio/experiments) | `Assert.fail()`s without the ONNX encoder/decoder models and a real sample library |
| `OnnxAutoEncoderTests.encode` (extern/ml-onnx) | loads a model from `assets/stable-audio`; NPEs from the ONNX runtime when absent |
| `EventDeliveryTest.deliver` (engine/utils-http) | binds fixed port 8080 (`BindException` if occupied) and sleeps 57s while asserting nothing |

In all three cases the **module** stays in the test matrix, so a test added
there later runs with no further wiring. That is the point: exclude a method,
never a module.

### A `needs` chain requires `!cancelled()` to tolerate a skipped stage

GitHub applies an implicit `success()` when a job-level `if:` contains no status
check function (`always()`, `!cancelled()`, `failure()`, `success()`), and that
`success()` covers **every job upstream**, not only the ones in `needs`. A
`needs.<job>.result == 'skipped'` clause is therefore **dead code** on its own —
the dependent job is skipped before the `if` is evaluated — and a job whose
direct `needs` all succeeded is still skipped when any job further up was
skipped or failed. That is how run 35998737943 skipped `auto-review-submit`:
`auto-review` succeeded and staged a request, but `python-tests`, upstream of
it, had been skipped. `auto-review` and `auto-resolve-python` run exactly when
`python-tests` was skipped or failed, so both submit jobs start their `if:` with
`!cancelled()` and check the producer's `result` explicitly.

Every lane-chained job (`test-media`, `test-media-mac`, `test-media-cl`,
`test-media-cuda`) starts its `if:` with
`!cancelled() &&` for this reason. Their explicit `result == 'success'` checks
on `build` and the four validation jobs already exclude every failure path, so
`!cancelled()` does not weaken the gate — it is what makes the gate run at all.
Never add a lane stage that depends on a layer-gated stage without it.

### Lanes: CPU (linux), GPU (macOS), CL (linux/ROCm) and CUDA (linux/NVIDIA)

The self-hosted test jobs run as four lanes, one per hardware driver setup, each
two stages in order — a test stage, then a media stage — serialised internally
so heavy suites do not contend on their fleet:

- **CPU lane (linux):** `test` (self-hosted, `ar-ci`) → `test-media`
  (GitHub-hosted `ubuntu-latest`). `test-media` fits a hosted runner: measured
  with the lane's own commands, its peak memory in use was about 12 GB of 16
  and it ran faster than on `ar-ci`. Moving it frees the `ar-ci` fleet for
  `test`, which does not fit a hosted runner: on 4 vCPUs `engine/utils` ran
  for hours. Being hosted, `test-media` sets up its JDK with
  `actions/setup-java`, as `test-flowtree` does. It still waits for `test`, so
  the lane keeps its two-stage order.
- **GPU lane (macOS, `ar-ci`):** `test-mac` → `test-media-mac`.
  Only one GPU-heavy Metal suite runs on the macOS fleet at a time — this keeps
  the studio benchmark tick tails from ballooning under GPU contention (the
  mechanism behind the PDSL hot-path timeouts).
- **CL lane (linux/ROCm, `ar-ci-cl`):** `test-cl` → `test-media-cl`.
  Serialised for the same reason: the ROCm host has a single GPU.
- **CUDA lane (linux/NVIDIA, `ar-ci-cuda`):** `test-cuda` → `test-media-cuda`,
  described in its own section below. Serialised because the host has one GPU.

The four lanes run in parallel and none gates on another. Every first stage
(`test`, `test-mac`, `test-cl`, `test-cuda`) is admitted on `build` and the four
validation checks alone, so all four start together, and every media stage
gates only on its own lane's first stage: `test-media-cuda` starts as soon as
`test-cuda` is done, without waiting for `test-media` or the macOS lane. All
four lanes are part of the merge gate.

A media stage can tolerate its first stage being `skipped` without gating on any
other lane because the first stage waits only for `build` and the validation
checks, which the media stage also reads directly: a skipped first stage can
therefore only mean its own (narrower) layer gate. A downstream job must never
infer "upstream was fine" from a `skipped` that has more than one cause; if a
first stage ever gains another upstream, its media stage must gate on that
upstream itself.

The accelerator lanes once carried cross-lane admission control: `test-cl`, and
later `test-media-cl`, gated on the Linux CPU lane, and `test-media-cuda` on the
CPU and macOS lanes, so that a branch failing the CPU suite would not spend the
accelerator fleets. That held a healthy pipeline's second stages until the
slowest other lane had finished, and was dropped so each lane runs as its own
pair. The cost is that a branch that fails only on one backend still runs every
other lane's jobs.

The CL lane was formerly the third and fourth stages of the macOS GPU lane. It
moved to its own AMD/ROCm fleet (`tools/ci/rocm`) to give the OpenCL backend a
real, non-deprecated OpenCL implementation.

The `ar-ci-cl` label is deliberately distinct from `ar-ci`. If the ROCm host
also carried `ar-ci` it would start picking up general CPU test jobs, putting
the CL lane behind an unrelated queue.

Each stage gates on the four validation checks directly (it no longer inherits
them by depending on `test`). Within a lane, each stage gates on ALL earlier
stages with success-or-skipped, so a failure anywhere earlier skips the rest of
the lane; a stage skipped by its own layer gate is tolerated. Because the lanes
run in parallel, the mac jobs now run even when the linux `test` job fails.
(Follow-up idea, deferred: replace the coarse job-level layer skip — which loses
the reason a job was skipped and forced the cross-stage gating — with per-job
change-awareness that only runs the modules that changed.)

### What the `test-cl` and `test-media-cl` jobs cover

OpenCL-backend duplicates of `test-mac` and `test-media-mac`, running with
`AR_HARDWARE_DRIVER=native,cl` instead of `*` — under `*`, Metal always wins GPU
context selection, so the CL backend is otherwise never exercised by CI. They
are the two stages of the CL lane (`test-media-cl` after `test-cl`). Every step
in the CL variants uses `native,cl` where its counterpart uses `*`.

They run on the **ROCm fleet** — `[self-hosted, linux, ar-ci-cl]`, an AMD host
with a real OpenCL implementation, set up per `tools/ci/rocm/README.md`. Because
the fleet is Linux, every step uses `LD_LIBRARY_PATH` where the macOS jobs use
`DYLD_LIBRARY_PATH`; `AR_HARDWARE_LIBS` is unchanged and remains the primary
mechanism. `test-media-cl` additionally sets `AR_RINGS_LIBRARY` and
`AR_RINGS_PATTERNS` at job level, pointing at the curated sample library
bind-mounted into the runner container. Do not drop those: the studio benchmarks
either fail outright without the library (a GPU is available, so
`AudioSceneTestBase.requireCuratedLibrary()` fails rather than skips) or fall
back to synthetic samples and report timings that measure nothing real.

**Every GPU media lane declares and verifies the curated library.**
`test-media-mac`, `test-media-cl` and `test-media-cuda` all set
`AR_RINGS_LIBRARY` / `AR_RINGS_PATTERNS` at job level (the mac lane to the
fleet's `/Users/Shared/Music` copy), and each runs a `Verify curated sample
library` step right after checkout that fails the job when the library is
missing or empty or the pattern factory is missing. The tests enforce the same
rule through `TestFeatures.requireResource` (the one place the missing-resource
policy is decided): a missing resource fails on any GPU host and on any host
that declares its location, and is skipped — never passed — only on a host with
no GPU that did not declare it, i.e. the CPU `test-media` lane. A new runner
without the library therefore turns its lane red instead of letting tests that
should have failed report a pass. That GPU rule is the default; a test can name
the `ComputeRequirement`s whose availability makes its resource mandatory
(`requireResource(resource, property, available, GPU, CPU)` fails on every
host), and `requireLocalResource` is the case with none.

The memory settings below (`AR_HARDWARE_MEMORY_SCALE=7`, the group split, the
`_JAVA_OPTIONS` direct-memory caps, `AR_HARDWARE_NATIVE_DIRECT_BUFFERS=disabled`)
were all tuned for Apple's OpenCL on the macOS fleet and moved across unchanged.
The AMD device exposes far more memory, so several are likely over-constrained —
retune them one variable at a time, as measured follow-ups, so a regression stays
attributable.

The self-hosted jobs split their suites across several groups, with group counts
tuned per lane: `test-media-cl` and `test-media-cuda` use five; `test-cuda`
four; `test-cl` and `test-mac` three; and `test-media-mac` two. The native
`test` and `test-media` jobs are not sharded at all — each runs as a single job,
so the agreement check below does not apply to them. The CL backend hits its
memory ceiling under large per-group loads even at `AR_HARDWARE_MEMORY_SCALE=7`
(the highest scale used anywhere — the scale is exponential, so raising it
further is not an option), so spreading the tests across several JVMs keeps each
group's load small. Several groups also shrink the retry unit: re-running failed
jobs re-runs only the failed group, not the whole suite. A job's matrix and the
`AR_TEST_GROUPS` its steps pass must agree, or the groups with no matrix entry
never run; `tools/tests/test_accelerator_lane_admission.py` checks this for
every sharded lane.

The CL and CUDA jobs each run up to three groups at a time (`max-parallel: 3`).

`test-media-mac` is the exception: it uses **2 groups at `max-parallel: 2`**
(both groups at once), the fewest groups of any
sharded lane. As the second GPU-lane stage it
already runs alone on the fleet (no other GPU-heavy stage runs concurrently), so
running both of its groups at once trades some GPU contention on the
studio benchmark tick tails for shorter wall-clock time.

The accelerator jobs upload surefire reports — `surefire-mac-group-*` and
`surefire-media-mac-group-*` (Metal), `surefire-cl-group-*` and
`surefire-media-cl-group-*` (OpenCL), `surefire-cuda-group-*` and
`surefire-media-cuda-group-*` (CUDA) — so a failure specific to one backend,
which a Linux CPU run would not surface, is still parsed and auto-resolved.

**Every test lane collects crash reports.** A forked JVM that dies natively (a
driver SIGABRT or SIGSEGV, a JIT compiler crash) writes no surefire XML. Each
lane's Maven test steps therefore run under `set -o pipefail` and tee their
output to `${{ runner.temp }}/mvn-<module>-test.log`. An `always()` **Extract
crash reports** step runs `tools/ci/extract-crash-reports.sh` over those logs,
and an **Upload Crash Reports** step uploads the result only when that extraction
succeeded (`steps.extract-crash-reports.outcome == 'success'`), so a directory the
script refused to replace is never published. The CPU lanes
upload `crash-reports-cpu` and `crash-reports-media` (7 days). The accelerator
lanes upload `crash-reports-mac-group-*`, `crash-reports-media-mac-group-*`,
`crash-reports-cl-group-*`, `crash-reports-media-cl-group-*`,
`crash-reports-cuda-group-*` and `crash-reports-media-cuda-group-*`, kept for
3 days. A clean run uploads nothing. After a crash the artifact holds the crash
summary, dumpstreams, `hs_err_pid*.log` and `replay_pid*.log` files, plus a
`host/` directory with:

- core-dump metadata (settings and the core files present, never a core);
- kernel log lines naming the GPU driver, a faulting process or the OOM killer;
- a GPU status snapshot;
- on macOS, the `java*` DiagnosticReports written during this job (newer than
  the `crash-job-start` marker the lane touches before its tests).

Every file is size- and count-bounded. The step names the artifact and its files
in the job summary (`CRASH_REPORT_ARTIFACT`). `auto-resolve` downloads the
`crash-reports-*` artifacts with `merge-multiple: false` because every
artifact's summary is named `crash-summary.txt`, and `build-vm-crash-prompt.sh`
quotes each one. See "Crash Report Artifacts" in `CI_ARCHITECTURE.md`.
`tools/tests/test_gpu_lane_crash_reports.py` pins the accelerator lanes' wiring.

**Every accelerator lane is part of the `all-checks` merge gate.** The CL and
CUDA jobs were each informational at first, outside the gate and the
auto-resolve routing, while their backend was new; each was made required once
it passed reliably, because the goal is a pipeline that holds every
accelerator it tests to the same bar. They upload no coverage, but they appear
in `analysis.needs` for the same ordering reason as the mac jobs (see "What the
`analysis` job does"), and therefore in `auto-resolve`'s failure routing and
Surefire allowlist. A new accelerator lane joins the same way: `analysis.needs`,
`all-checks` (needs + env + `check_job` + summary line), `auto-resolve.needs`,
the `Check for incomplete test execution` step, and a Surefire upload the
allowlist keeps — `tools/tests/test_auto_resolve_test_job_coverage.py` fails
until all of them are in place.

### What the `test-cuda` and `test-media-cuda` jobs cover

CUDA-backend duplicates of `test-cl` and `test-media-cl`: the same modules,
memory settings and `AR_HARDWARE_PRECISION=FP32` (group counts are tuned per
lane; see above), with
`AR_HARDWARE_DRIVER=native,cuda` where the CL jobs use `native,cl`. They are the
two stages of the CUDA lane (`test-media-cuda` after `test-cuda`, because the
host has one GPU), on `[self-hosted, linux, ar-ci-cuda]`: an NVIDIA DGX Spark set
up per `tools/ci/cuda/README.md`. The fleet reuses the Linux CPU fleet's image on
the host's own Docker and NVIDIA Container Toolkit, so it installs nothing on the
host.

**Admission.** `test-cuda` is admitted exactly as `test-mac` is: it gates on
`build` and the four validation checks alone, so `test-mac` and `test-cuda`
start together, without waiting for `test`, `test-media` or the macOS lane (the
host has its own GPU, so nothing gains from holding it back). `test-media-cuda`,
like every media stage, gates only on its own lane's first stage, `test-cuda`.
The accelerator lanes run on separate machines; none gates on another.

**The CUDA lane is required**, like every other test lane: it is in
`analysis.needs`, `all-checks`, `auto-resolve.needs`, the
`Check for incomplete test execution` step, and the Surefire allowlist, and
`tools/tests/test_auto_resolve_test_job_coverage.py` pins it there. It was
informational until it had a passing baseline.

`ar-ci-cuda` is a **capability** label, distinct from `ar-ci` and `ar-ci-cl`: the
CUDA jobs require it, and only the CUDA fleet carries it, after its preflight has
proved the GPU. A Linux host without an NVIDIA GPU therefore never receives a CUDA
job. Unlike the ROCm fleet, a CUDA fleet may *additionally* carry `ar-ci`
(`RUNNER_EXTRA_LABELS` in `tools/ci/cuda/.env`), so one GPU host can serve the CPU
lane's self-hosted stage (`test`; `test-media` is GitHub-hosted) as well instead
of running a separate CPU fleet beside it. That is safe because `test` runs every
step with `AR_HARDWARE_DRIVER=native` on the same image (the CUDA bridge tests in `base/hardware` still use the GPU
directly when one is present, so on such a host they run in `test` too, and the
fleet's preflight guarantees a complete CUDA environment for them). Sharing
costs queueing, not correctness: `test-cuda` starts alongside `test` and `test-mac`,
so within one pipeline it can queue beside the CPU lane on a shared host
(as can `test-media-cuda` beside `test`), and across concurrent
pipelines CUDA jobs can queue behind CPU jobs as the `ar-ci-cl` caveat above
describes.

### What the `docker-build` job covers

Builds the controller-stack images (`ar-manager`, `ar-memory`, `ar-tracker`) so
a packaging break surfaces on the PR instead of at deploy time. Build only —
nothing is pushed or started. Path-gated on `images_changed` **and nothing
else** (see the flag-contract exception above), depends only on `changes` (no
Maven build). Uploads no coverage, so it does **not** appear in
`analysis`'s `needs`; it **is** part of `all-checks` (skipped → treated as
passing), like `agent-volume-isolation`.

The `images_changed` flag covers everything that goes *into* an image: the
Dockerfiles, `.dockerignore`, the controller compose file, `tools/mcp/`,
`tools/tracker/`, and — because ar-manager bakes the documentation corpus into
its image — `docs/` and `CLAUDE.md`. A docs-only change genuinely produces a
different image, so it is not treated as a docs-only skip here.

The job asserts more than "the build exits 0": it counts the markdown/HTML
files inside the built ar-manager image and fails if the corpus is missing or
truncated, and fails if any `.java` file survived the pruning stage.

**It does not build `flowtree-controller` or the agent image, and it starts
nothing.** `deploy-rehearsal` (below) is what proves the stack deploys; this
job remains as a fast, path-gated check of the corpus and the build context.
Before the rehearsal existed the gap cost several failed deploys, among them: a root `.dockerignore` rule added for ar-manager excluded
`**/target/`, which both of those images COPY from, and nothing caught it until
the deploy ran. `tools/tests/test_dockerignore_consistency.py` now covers that
specific class of break statically — it cross-references every Dockerfile's
COPY sources against the ignore rules with no daemon required. A break that
static analysis cannot see (a bad base image, a missing file) still surfaces
only at deploy. This
matters because `_get_docs()` in `server.py` degrades **silently** when the
corpus is absent — a broken image would start cleanly and simply answer without
documentation grounding, which no startup check would catch.

### What the `deploy-rehearsal` job covers

It performs the deploy on every change, short of replacing the running stack:
`./flowtree/runtime/rebuild.sh --rehearse --agents`, the same script the
deploy runs. That is the deploy's own Maven build, every image the deploy
builds (controller stack and agent pool, `--no-cache --pull`), and the deploy's
own preflight, which starts `ar-memory`, `ar-tracker`, `flowtree-controller`
and `ar-manager` from the new images in an isolated project and requires every
healthcheck to pass and ar-manager's documentation corpus to be present. It
then exits: nothing is swapped or pruned. The images are built under the
compose project `flowtree-rehearsal`, so a rehearsal run by hand on the deploy
host never retags the live stack's images, and every host path the stack uses
derives from `FLOWTREE_HOST_DIR`, which the job points at a scratch directory.

There is deliberately no second description of the deploy: whatever the deploy
builds or starts, the rehearsal builds or starts, because it is the deploy.
And it carries **no path gate** — a path list is a guess at what the images
depend on, and that guess (plus building without starting) is how
`ModuleNotFoundError: memory_text` and an agent image that did not build both
reached the deploy with a green pipeline. It runs in validate runs (`All
Checks`) and in master's push run (`Test Checks`), on `ubuntu-24.04-arm`
because the deploy host builds `linux/arm64` images. It is skipped only in a
`deployment`-started test run. Uploads no coverage, so it is **not** in
`analysis.needs`; it **is** in `all-checks`.
`tools/tests/test_deploy_rehearsal.py` and `test-rebuild.sh` pin it.

**What it cannot prove.** It runs against an empty workstream list and empty
data, so a failure that needs the deploy host's real configuration, data or
secrets, or the host itself (a full disk, a drain that times out because jobs
are running, the post-deploy canary waiting on the live fleet), is still found
only by the deploy. Those failures never reach a running stack that was
healthy: the deploy's preflight and rollback still apply.

### What the `Deploy Controller Stack` workflow does

Lives in its own file (`.github/workflows/deploy.yaml`) and is triggered
**only by `workflow_dispatch`** — a deploy happens only when someone starts it
by hand. It used to also run automatically, via a `workflow_run` trigger, on
every **successful master** run of "Build and Test"; that trigger was removed
after 2026-10-19, when one such automatic deploy rebuilt and restarted the
controller stack while agent jobs were in flight and dropped their ar-manager
connections. A deploy restarts the platform, so it must be a deliberate,
supervised action, not a side effect of a merge to master.

**It is a separate workflow (never a job in `analysis.yaml`) for the same
reason `auto-resolve-submit.yaml` is:** a job declaring `environment:` inside a
`pull_request` run attaches a deployment status to the PR head, and a pending
deployment later cancelled shows as a spurious "had a problem deploying" red X.
Never move a deploy job into `analysis.yaml`, and never give a
`pull_request`-reachable job an `environment:`.

It runs on `[self-hosted, macos, ar-deploy]` — a **native** macOS runner on the
host that owns the stack, with Docker available to the runner user. The label is
deliberately distinct from `ar-ci` (same reasoning as `ar-ci-cl`): a deploy must
not queue behind the macOS test lane, and the test lane must not pick up
deploys.

Restarting `ar-manager` drops the MCP connection of every in-flight coding-agent
job, so the workflow drains first: it closes job intake via
`POST /api/config/accept-automated-jobs {"accept": false}`, waits with
`tools/ci/drain-agent-jobs.sh` until the controller's `GET /api/jobs/in-flight`
reports a `total` of zero (`STARTED` plus `SUBMITTED` jobs across every
workstream; `tools/tests/test_drain_agent_jobs.py` pins the route), and
**fails rather than forcing** when the wait expires (`skip_drain: true` on a
manual run overrides this deliberately). Intake is reopened in an `always()`
step so a failed deploy cannot leave the controller permanently quiesced.

`concurrency` does **not** cancel in progress: interrupting a half-finished
container rebuild is worse than queueing behind it.

**It deploys only a rehearsed commit.** Its first step after checkout,
`tools/ci/require_rehearsed_commit.py`, looks up the `Build and Test` push runs
of the master commit it checked out and fails unless the latest attempt of one
of them has a successful `Deploy rehearsal` job. It runs before intake is
closed, has no override, and needs `actions: read`. A commit that has not
passed the rehearsal — still running, failed, or never run — is not deployed.

**A deploy never takes the stack down on a guess.** `rebuild.sh` builds every
image — controller stack and agent pool — before it stops any container, so a
failed build changes nothing. It then starts the new controller-stack images
(`ar-memory`, `ar-tracker`, `flowtree-controller`, `ar-manager`) in an isolated
compose project, `<project>-preflight`, with no published ports, throwaway
state and an empty workstream list (so no Slack connection, no agent
connections, no live data), and requires every healthcheck to pass; on
failure it exits with the running stack untouched. Only then does it replace
the live containers, with `up --wait`. A replacement that does not become
healthy is rolled back: the images that were running are re-tagged and
started again, and the step fails. `fleet-db` and `fleet-grafana` are never
preflighted — a second Postgres on the live data directory would corrupt it.
The preflight cannot prove the new images work against the live
configuration and data; the rollback covers that. `test-rebuild.sh` (run by
`python-tests` through `tools/tests/test_rebuild_sh.py`) pins the ordering,
the preflight and the rollback.

**The agent pool is part of the deploy.** `flowtree-agent-1` and
`flowtree-agent-2` run their own image, which bundles the flowtree JARs — a
change under `flowtree/agents` (the tool policy a coding-agent session runs
under, for instance) reaches a running agent only when that image is rebuilt.
The workflow therefore invokes `rebuild.sh --agents`, and then asserts the
containers were actually recreated by comparing their Docker ids across the
rebuild; a rebuild that "succeeded" while the old containers kept running fails
the job. Answer `false` to the `redeploy_agents` input when dispatching to
deploy the controller stack alone.

**Each deploy prunes what it superseded.** Because every build is
`--no-cache --pull`, a deploy leaves the previous images untagged and writes a
fresh set of BuildKit cache records; on the Docker Desktop host these share one
fixed-size VM disk with the agents' writable layers, and unpruned they filled
it until agents failed with "No space left on device". After the restart
succeeds, `rebuild.sh` removes dangling images and trims the build cache to
`BUILD_CACHE_MAX_USED_SPACE` (default `20gb`). `docker image prune` alone frees
almost nothing — the superseded layers stay referenced by the build cache —
so never drop the `builder prune`. The prune lives in `rebuild.sh`, not in this
workflow, so hand-run rebuilds get it too.

The stack includes `fleet-db` and `fleet-grafana` (runner-fleet monitoring,
`tools/fleet/README.md`). `rebuild.sh` generates their password files beside
the shared secret and binds their ports to the host's tailnet address, which it
detects (`FLEET_BIND_ADDR` overrides) and persists to the compose project's
gitignored `.env` (`flowtree/runtime/controller/.env`); the compose file
refuses to interpolate without an address, so a deploy runner that cannot
determine one fails there rather than publishing a database on every
interface. The `.env` matters beyond the rebuild: compose interpolates the
whole file on every invocation, so the workflow's post-deploy
`docker compose exec` check (and any `docker compose logs` run by hand) only
works because the address is on disk, not merely exported inside
`rebuild.sh`. A full rebuild recreates
`fleet-db` too — the data directory persists, and the collectors on every
host reconnect on their own — so nothing in the deploy needs to drain for it.

**Operator settings survive a deploy only in a file outside the checkout.**
The compose `.env` is gitignored, and a deploy's `actions/checkout` clean step
(`git clean -ffdx`) deletes it, then `rebuild.sh` regenerates it — so any
operator setting (`AR_CONSULTANT_BACKEND` and the rest of the consultant family,
image pins, port overrides) kept only there resets to its compose default on
every deploy. That is the `AR_CONSULTANT_BACKEND` reset this file once caused.
The durable home is the **operator settings file**, located through
`FLOWTREE_CONTROLLER_ENV` (the repository variable; default
`/Users/Shared/flowtree/secrets/controller.env`, beside the deploy secrets,
exactly as `FLOWTREE_AGENT_ENV` locates the agent env). `rebuild.sh` reads it
and carries every line into the compose `.env`; one file holds every setting
rather than a repository variable per setting. For a value `rebuild.sh` computes
(`FLEET_BIND_ADDR`) an operator value wins: an exported variable, then the file,
then detection. After the stack is up the workflow's `Report effective operator
settings` step prints the running services' non-secret settings (the backend
name, for one) to the job summary — names and non-secret values only,
credential-named settings redacted — so a reset is visible on the deploy that
causes it. To switch the consultant to OpenRouter durably, put
`AR_CONSULTANT_BACKEND=openrouter` in that file, not in the compose `.env`.
`test-rebuild.sh` (through `tools/tests/test_rebuild_sh.py`) covers the carry
and the precedence, and `tools/tests/test_deploy_operator_settings.py` pins the
workflow wiring.

The agent `.env` is gitignored, so it is never present in the runner's checkout.
`rebuild.sh` reads `FLOWTREE_AGENT_ENV` to find the host's copy; the workflow
falls back to `/Users/Shared/flowtree/secrets/agent.env`, and the repository
variable `FLOWTREE_AGENT_ENV` overrides that. Without it the script fails with
the missing key rather than blocking on a prompt that has no terminal to answer
it.

**The native macOS agent is the second job, on a third runner.** The Docker
pool has no GPU, so `deploy-macos-agent` keeps a native agent — a JVM under
launchd on a Mac, with Metal — on the same JARs, via
`flowtree/runtime/agent/macos/install.sh`. It `needs: deploy` (two drains
racing would let one job reopen intake while the other is still rebuilding),
is gated on the same `DEPLOY_AGENTS` decision, and shares the `production`
environment (one approval covers both jobs). It asks for
`[self-hosted, macos, ar-deploy-agent]` — **not** `ar-deploy` — because the
agent runs as the `worker` account and the job writes that account's install
directory and restarts that account's process; only the owner can do either.
A runner registered as the Docker owner would install into the Docker owner's
home, so the job checks `id -un` against the expected account (`worker` by
default, overridable with the repository variable
`FLOWTREE_MACOS_AGENT_ACCOUNT`) and fails before `install.sh` runs if they do
not match. Never add `ar-deploy-agent` to the `ar-deploy` runner; register a
separate runner as `worker` (see `tools/ci/macos/README.md`, "Deploying the
native macOS agent").

The agent is a **LaunchDaemon in the system domain** (`UserName: worker`),
registered once by an administrator, and the job needs no launchd privilege:
`install.sh` swaps the JARs, signals the running JVM, and `KeepAlive` starts it
again on the new classpath. It is not a LaunchAgent in worker's own domain
because that domain is absent after a reboot (nobody logs in as `worker`) and,
on a host where `worker` is only reached through `su`, refuses every
bootstrap with `Bootstrap failed: 5: Input/output error` — from worker, from
root, and from root via `launchctl asuser`. The first version of the job
bootstrapped a LaunchAgent from inside the CI job and failed on exactly that.
`install.sh` re-renders the daemon plist on every run and fails, printing the
`sudo register-daemon.sh` command (run from a checkout the administrator owns; it
validates that the worker-written plist runs the service as worker and nothing
else, and waits for a replaced service to stop
before loading the new definition), when the daemon is not registered or the registered copy
differs from the rendered one. The job also fails unless the new agent process
— identified by process identity, pid plus start time, so it is a different
process from the one signalled even if it received the same pid number — holds a connection to
the controller port; there is no controller endpoint listing connected agents,
so that check is made from the agent's side with `lsof`.

### What the `Master Agent Dispatch` workflow does

Lives in `.github/workflows/master-agent-dispatch.yaml` and holds the agent jobs
that start work nobody asked for by hand. It runs on every merge to master and
once an hour (`schedule`), so a round that is due, or a tracker task marked
ready, does not wait for the next merge. The jobs are `plan-next-task` (Project Manager),
`plan-release-task` (Task Planning), `doc-qa`
(Quality Assurance), `defect-hunt`, `flaky-qa`, `coverage-qa`, `consolidation-qa`,
`concept-qa`, `generalization-qa`, `performance-qa`, `pdsl-qa`, `qa-retrospective`, `backlog-triage` and `security-qa`. The `plan-next-task`, `doc-qa` and `defect-hunt`
jobs were separate workflows with byte-identical triggers; merging them keeps the
Actions sidebar navigable without changing what any of them does, and each job
added since — `plan-release-task` among them — lands here for the same reason.

Every job first asks the controller whether it accepts automated jobs
(`tools/ci/automated-intake.sh`, `GET /api/config/accept-automated-jobs`), and
runs its cadence gate only when the answer is yes. A round creates its branch
and workstream before it submits its agent job, so with intake closed — by
hand, or by the deploy workflow while it drains — the refused submission used
to leave an orphaned branch and workstream behind, and the orphaned branch
then held off the next round for the 24-hour grace window. The check fails
closed, and `force` does not lift it: reopen intake instead. No step before
the gate may push a branch, register or archive a workstream, or submit a job;
`tools/tests/test_automated_intake.py` checks that, and that every job's
summary reports the intake answer so a closed intake does not read as a round
in progress. The check is a snapshot, not a reservation: intake closed in the
seconds between it and the round's submission still orphans that round. Closing
the window needs a controller-side reservation that the round takes before it
creates its branch; until one exists, this check removes the common case (a
round that starts while intake is already closed).

The twelve QA-style jobs (`doc-qa`, `defect-hunt`, `flaky-qa`, `coverage-qa`,
`consolidation-qa`, `concept-qa`, `generalization-qa`, `performance-qa`, `pdsl-qa`, `qa-retrospective`, `backlog-triage`, `security-qa`) share a shape:
`tools/ci/qa-cadence.sh` decides whether to run from the job's own
`BRANCH_PREFIX` (`qa/docs-`, `qa/defect-`, `qa/flaky-`, `qa/coverage-`, `qa/consolidate-`,
`qa/concept-`, `qa/generalize-`, `qa/performance-`, `qa/pdsl-`, `qa/retro-`, `qa/backlog-triage-`, `qa/security-`), `tools/ci/archive-stale-workstreams.sh` retires
the previous rounds, then a branch is created, a prompt built from
`tools/ci/prompts/`, a workstream registered, and a coding-agent job submitted with
`AUTO_CREATE_PR`. A new QA job follows that sequence; it does not need new
cadence logic.

**A round branch that never carried a commit does not outlive the next round.**
A round that finds nothing commits nothing and opens no PR, and a tracker-only
round (`backlog-triage`) never commits, so each such run would leave its pushed
branch behind for good. Once a gated (not forced) round has pushed its own
branch, the `Delete previous rounds' empty branches` step runs
`tools/ci/retire-empty-round-branches.sh`, which deletes every earlier branch of
the round's prefix whose tip the default branch already contains — a branch with
no commit of its own, so nothing is lost. A branch with a commit the default
branch lacks (an unmerged fix, a PR closed without merging) is kept. It runs
after the new branch is pushed, so the newest branch, the record
`qa-cadence.sh` reads the interval from, always survives.
`tools/tests/test_retire_empty_round_branches.py` runs the script against a real
remote and pins the step's place and guard.

**A workstream exists only for a round that got its job.** Every round, the QA rounds and `plan-next-task` alike,
registers its workstream only after the gate has said the round runs, and
directly before the submission, once everything else in the round has
succeeded. If the submission then fails (intake closed since the check, the
controller refused the job, a transient error), the step
`Retire the workstream of a round that did not start` archives exactly that
round's workstream. It runs `archive-stale-workstreams.sh` with the round's
full timestamped branch name as `BRANCH_PREFIX`. A skipped round therefore
registers nothing, and a failed one leaves no jobless workstream for the next
round's archiver or the retrospective to filter. The pushed branch is kept:
the retire step does not know whether a submission that reported failure was
in fact accepted, and archiving is reversible where deleting a branch is not.
`test_a_round_registers_its_workstream_only_as_it_submits` in
`tools/tests/test_master_agent_dispatch.py` pins the order and the retire
step. `plan-release-task` is the exception: it must register before it claims
its task, so its prompt follows the claim.

That shared shape now lives once, in the reusable `qa-round.yaml`
(`workflow_call`, see "The other reusable workflows" below). Every QA job here
except `coverage-qa` is a thin caller of it — `uses:
./.github/workflows/qa-round.yaml` — passing its branch prefix, interval,
prompt and submission settings as inputs, so the intake / cadence / archive /
branch / register / build / submit / summary steps exist in one place and a
consuming repository can adopt a QA round with just a caller job. The per-round
differences travel as inputs: `branch-prefix`, `min-interval-days`,
`ignore-interval` (passed as `${{ github.event.inputs.ignore_interval_<job> ||
'false' }}`), `max-open-prs` (the same literal `MAX_OPEN_PRS` holds, since a
called workflow cannot read the caller's `env`), the `prompt` (a built-in
selector — `defect-hunt`, `doc-qa`, `consolidation`, `flaky-hunt`,
`retrospective` — or a path to the caller's own template), `template-vars`, and
the submission settings (`protect-test-files`, `phase-configs`,
`required-labels`, `enforce-changes`).
`coverage-qa` stays inline: its target selection runs before branch creation and
gates the whole round, it interleaves an exclusion commit with branch creation,
and it needs `actions: read` to reuse master's coverage artifact — none of which
fit the single-job generic shape. The templates of `performance-qa` and
`pdsl-qa` are about this framework's own concerns (Metal, PDSL), so those rounds
call `qa-round.yaml` but pass their own local template by path rather than a
built-in selector; they are not offered to consumers. `concept-qa` and
`generalization-qa` do the same with `concept-alignment.txt` and
`generalization.txt`, whose candidates and examples are this framework's own
types and development machinery. Of the built-in templates
the defect hunt is generalised (its tooling guidance is a selectable
`TEST_RUNNER_FRAGMENT`) and so is the retrospective (its report location,
visibility and finding-landing travel as template variables and `@include`
fragments, so a consumer runs its own retrospective scoped to its own
`REPO_URL`; see the `qa-retrospective` section below); `doc-qa` and
`consolidation` remain this repository's own until a concrete non-Maven consumer
appears.

A new QA job for this repository adds a caller of `qa-round.yaml` (or, for a
coverage-shaped round, a new inline job); either way it still gets its own
`concurrency` group, its `agent` selector, and its `ignore_interval_*` dispatch
input.

Each QA job's `MIN_INTERVAL_DAYS` is 1 (`backlog-triage`), 2 (`defect-hunt`,
`coverage-qa`, `consolidation-qa`, `performance-qa`), 5 (`doc-qa`, `concept-qa`,
`generalization-qa`, `pdsl-qa`) or 7 (`flaky-qa`, `qa-retrospective`, `security-qa`). Every one of
them also has its own boolean `workflow_dispatch` input,
`ignore_interval_<job>` (`docs`, `defect_hunt`, `flaky`, `coverage`, `consolidation`,
`concept`, `generalization`, `performance`, `pdsl`, `retrospective`, `backlog_triage`, `security`), passed to `qa-cadence.sh` as `IGNORE_INTERVAL`. It lifts
only the interval: a round still in progress holds it off either way — a PR from
the job's previous round is still open, or (via `PR_GRACE_HOURS`, set to 24 on
every QA gate) its branch is younger than that window and has not opened one yet.
Those two checks run before the interval, so they also stop the `Archive previous
rounds` step from retiring a round whose agent is still working. `force` lifts
all three — so, as on the planning jobs, each QA `Archive previous rounds` step
also carries `reason != 'forced'`: a forced dispatch skips the in-progress
checks, so it archives nothing rather than retiring a live round beside the one
it starts. A new QA job gets its own `ignore_interval_*` input, sets
`PR_GRACE_HOURS`, and guards its archive step against the forced reason;
`tools/tests/test_master_agent_dispatch.py` checks all three.

**Two admission policies, one per kind of round.** They are deliberately
different, and both limits are defined once, as the workflow-level `env` of
`master-agent-dispatch.yaml`.

- **A QA round is scheduled, and bounded by the open pull requests.** It starts
  when the time since the last round of its kind says another is due
  (`MIN_INTERVAL_DAYS`), unless more than `MAX_OPEN_PRS` pull requests of any
  kind are open against master (14: a round may start with fourteen open). A
  QA round is work nobody asked for, so it yields to the reviewer's queue. The
  limit is an admission check, not a hard ceiling. Each QA job has its own
  concurrency group, so the rounds one run evaluates all read the same count,
  and a round's pull request opens only when its agent finishes, so several
  rounds can pass it together and the open count can go past fifteen. They
  cannot share one group to serialize the count: GitHub keeps only one pending
  job per concurrency group and would drop every other round of that run. The QA gates turn on
  `qa-cadence.sh`'s backlog condition with `CHECK_BACKLOG: "true"`, which runs
  `tools/ci/open-pr-backlog.sh` after the round and interval checks and reports
  `backlog-full` (or `backlog-query-failed`, read as full). A caller of
  `qa-round.yaml` passes the same number as `max-open-prs`, since a called
  workflow cannot read the caller's `env`. The count covers open pull requests
  only: a round whose agent has not opened its own yet is not in it.
- **A planning round is always on, and bounded by the `project/` branches in
  progress.** It starts whenever there is something to plan, and one run starts
  as many rounds as the limit leaves room for. The limit is
  `MAX_PROJECT_BRANCHES` (5) branches under `project/` in progress, counted by
  `qa-cadence.sh` on the family prefix `project/`: a branch counts while it is
  younger than `PR_GRACE_HOURS` (24), and after that only while its pull
  request is open, so an older branch with no open pull request is abandoned
  and frees its place. That one count covers the task rounds (`project/task-`)
  and the planning round (`project/plan-`), since both are work picked up
  automatically. The open pull requests of other kinds do not hold a planning
  round off: a task someone marked ready should not wait behind QA rounds and
  hand-opened work. `plan-release-task` passes the limit as `max-rounds`.

No job sets a limit of its own; `tools/tests/test_master_agent_dispatch.py`
checks that, and that neither planning job runs `open-pr-backlog.sh`.

`MAX_OPEN_PRS` is the reviewer's capacity, set by the owner. It is **not** a
count of QA rounds, so adding a round does not raise it. `flaky-qa`,
`concept-qa`, `generalization-qa`, `backlog-triage` and `security-qa` are
**pilots**: each is gated by the shared value like every QA round.
`test_the_flaky_pilot_does_not_raise_the_open_pr_limit`,
`test_the_concept_pilot_does_not_raise_the_open_pr_limit`,
`test_the_generalization_pilot_does_not_raise_the_open_pr_limit`,
`test_the_backlog_triage_pilot_does_not_raise_the_open_pr_limit` and
`test_the_security_pilot_does_not_raise_the_open_pr_limit` (which read the
pilots from the test file's `_PILOTS` list) pin the value, so it changes on purpose.

`plan-next-task` keeps **exactly one** planning round open, because every round
rewrites the single `docs/plans/MANAGER_LOG.md` and two open at once cannot both
merge. It runs `qa-cadence.sh` from a step-level env (so the QA-job checks do
not claim it) with `BRANCH_PREFIX=project/plan-`, `MIN_INTERVAL_DAYS=0` and
`PR_GRACE_HOURS=24`: an open `project/plan-*` PR, or a `project/plan-*` branch
younger than 24 hours that has never had a PR, means a round is in progress.
The grace window is load-bearing: the agent opens its PR only when it finishes,
so without it a merge landing mid-round started a second round beside the first
(this is how `project/plan-20260926-172935` and `project/plan-20260926-174202`
came to coexist). Only when no round is in progress does the job run the gate a
second time, on the family prefix `project/` with `MAX_PROJECT_BRANCHES`, so a
planning round takes one of the same places the task rounds do. `force`
bypasses both checks.

Like the QA rounds, both planning jobs retire earlier rounds with
`tools/ci/archive-stale-workstreams.sh` (their own prefix only) once the gate
has decided a round may start. For `plan-next-task` that is exactly when every
earlier round has been merged, closed or abandoned. `plan-release-task` allows
several rounds at once, so its gate lists the rounds it counted as in progress
(`live`) and the archive step keeps them (`KEEP_BRANCHES`). A forced run
archives nothing, since it skipped the gate's checks and an approved plan may
still be being implemented on its workstream.

`plan-release-task` plans the next ready tracker task of the release master is
building (`Common <root pom.xml version>`), beside the free-form round rather
than instead of it. It has no steps of its own: it calls the reusable
`task-planning.yaml` (see below), the same workflow other repositories call for
their own tracker projects, so what is described here is that workflow's job. It is gated two ways, in order: fewer
than `max-rounds` `project/` branches in progress (`qa-cadence.sh` on the family
prefix, same settings as above plus `MAX_ROUNDS`; a round lasts from its plan
until its PR is merged or closed, so an approved plan being implemented holds a
place), and a claimable task (`tools/ci/tracker-claimable.sh`, which asks the
controller's `GET /api/tracker/claimable` and fails closed). With nothing
claimable no branch, workstream or agent job is created. `force` skips the first
gate, for one round, never the second.

The workflow has two jobs. `gate` creates nothing: it counts the free places
and the claimable tasks and publishes the smaller as the number of rounds to
start. `plan` then runs once per round, as a matrix with `max-parallel: 1`, and
each round repeats the checks for itself, so it sees the branch the round
before it created and the limit holds however many rounds a run starts. `plan`
carries no concurrency group of its own, because a group on a matrix job would
cancel its own waiting rounds; the **caller's** job carries it
(`plan-release-task` uses `project-branches`), and that is what keeps two runs from
counting the same places. `plan-next-task` counts the same `project/` branches,
so it carries the same group: with a group each, both jobs of one run could see
the same free place and both take it. Sharing it costs only ordering — while one
job runs the other waits, and GitHub drops a waiting job when a later run's job
queues behind it, which is harmless because that later run evaluates its gates
afresh. A consuming repository's caller must do the same. The
round's workstream is registered with no tracker role;
CI then claims the task for it (`tools/ci/tracker-claim.sh`, the controller's
`POST /api/tracker/claim`, which links the task to the workstream and fails
closed). That link is what lets the agent update its own task; anything else
it finds it files with `tracker_create_task`, which lands in the backlog. The
claimed task's text is written to a file under `$RUNNER_TEMP` (never to
`$GITHUB_OUTPUT`) and rendered into the prompt, so the agent is told its task
rather than claiming one. When another round took the last task between the
claimable check and the claim, nothing is submitted and the new branch is
deleted again, since an unused `project/task-*` branch would read as a round in
progress for `PR_GRACE_HOURS`. The agent plans only its task and never writes
`docs/plans/MANAGER_LOG.md`.

Every job runs on `ubuntu-latest`. None of them builds the Java reactor or runs
its tests. The one job that runs any tests is `coverage-qa`: it runs the Python
suites under coverage.py (seconds; the consult evals are not among them, see
"What the `python-evals` job covers") and reuses master's `merged-coverage-report`
artifact for Java. Its Maven recompute path (`fetch-latest-coverage.sh`) is
switched off with `ALLOW_RECOMPUTE=false`, so a missing artifact fails the step
and names the fix (a fresh master "Build and Test" run) instead of running the
full suite on a hosted runner. Otherwise the jobs
read git and the GitHub API, push a branch, and call the controller through its
Cloudflare Access tunnel (`vars.FLOWTREE_CONTROLLER_URL` plus the
`FLOWTREE_CF_ACCESS_CLIENT_ID` / `FLOWTREE_CF_ACCESS_CLIENT_SECRET` service
token), the same way `auto-resolve-submit.yaml` does. They formerly ran on the
self-hosted macOS `ar-ci` fleet and addressed the controller by LAN hostname,
which bought nothing and competed with the test lanes for runners. Do not add a
`CONTROLLER_HOST` fallback or a self-hosted label back;
`tools/tests/test_master_agent_dispatch.py` pins both.

`performance-qa` is the one round whose result depends on the machine the
*agent* runs on, not just the runner that submits it. Its measurements are only
meaningful with Metal available, so its workstream is registered with
`REQUIRED_LABELS_JSON='{"platform": "macos"}'` and its submission carries the
same `REQUIRED_LABELS` (both matched against the Node's auto-detected `platform`
label). The workstream's labels are the ones that matter for every job after the
first — a PR follow-up or a fix for a failing check is submitted with no labels
of its own, and without them it once landed on a Node with no Metal. The
submission also pins the primary phase to `claude/opus` at `effort: max`. The
`runs-on` label of the workflow job says nothing about where the agent executes;
the labels do. Keep all three in place when copying this job.

`pdsl-qa` is the round that moves compute-pipeline structure out of Java and
into `.pdsl` assets (`tools/ci/prompts/pdsl-migration.txt`). It carries the same
`claude/opus` at `effort: max` pin as `performance-qa`, because its central
judgment — whether a candidate is a basic building block that Java should keep
defining or a composition that belongs in the asset — is exactly the one a
model under-thinks, and the under-thought answer (register a primitive that
wraps the Java class, write a one-line asset that calls it) passes every
mechanical check while migrating nothing. Removing a thin PDSL-loading wrapper
— a class that only names `.pdsl` files, creates weights and maps parameters onto
the asset's string keys — is a valid migration for the round too; its prompt says
how to recognise one and which are worth keeping, and strongly encourages adding
the general PDSL-layer helper (load and build in one call, bind a weights source
to declared parameters by name, take config and shapes from the declarations)
whose absence is likely why earlier rounds left the wrappers in place. It carries
no `REQUIRED_LABELS`:
parity between the Java assembly and the asset is a correctness property, not a
measurement, and the merged tests run on every backend the pipeline covers.

`qa-retrospective` is the round that looks back at the others: it surveys the
repository's recent automated work and proposes, with evidence, how the agent
harness and the QA jobs should improve — it only proposes. It is a **built-in
`qa-round.yaml` template** (`prompt: retrospective`), generalised with template
variables so each consuming repository runs its own, scoped to its own
`REPO_URL` and written into its own tree, rather than passing a Common-specific
template by path. This caller sets `template-vars` `REVIEW_SINCE` and
`QA_PREFIXES` and leaves the rest at the built-in defaults, which describe this
public, framework-owned repository: `REPORT_DIR` is `docs/qa/retrospectives`,
`VISIBILITY_FRAGMENT` is the public rule (name no private product), and
`FINDINGS_FRAGMENT` lands findings on `ci/qa-…`/ordinary/person-only branches. A
private consumer overrides those through its own `template-vars` (the private
visibility fragment, the consumer finding-landing fragment, and
`FRAMEWORK_TRACKER_PROJECT` so harness findings are filed as tracker tasks it
can land rather than edits it cannot); the adoption example is in the header of
`.github/workflows/qa-round.yaml`. The privacy rule is unchanged for every
caller: a retrospective never reads, quotes or counts another repository, so
each repository's history stays private to it. ar-manager enforces the
workspace half of that for every job: a job's token is scoped to its
workstream's workspace, and a read tool given a `repo_url` (`workstream_context`,
`memory_recall`, `memory_namespaces`, `consult`, and `memory_store` for writes)
refuses a repository, or a branch of one, that no workstream in that workspace
owns (`_require_repo_in_scope` in `tools/mcp/manager/workspace_map.py`); a
scoped `memory_recall` or `memory_namespaces` call that names neither a
repository nor a workstream and asks for `scope="all"` is refused for the same
reason, since memories carry no workspace to filter on. Within the workspace
the repository rule is still the prompt's. Static and interactive tokens are
unscoped and unaffected. Its output is
docs-only (a report under `docs/qa/retrospectives/` and a row in that
directory's ledger), so `PROTECT_TEST_FILES` costs nothing. That scope is the
prompt's contract, not a harness restriction — no submission setting confines a
job to a path; the CI-file lock and the test lock bound the worst edits, and
the rest is caught in review of the PR `AUTO_CREATE_PR` opens. What *is* a
harness setting is `ENFORCE_CHANGES: "true"` with `MAX_ENFORCE_CHANGES_RETRIES: "0"`.
The round's contract is to leave a report on disk. `enforceChanges` re-runs a job
that left no change, up to its re-run cap, and once the cap is spent with
nothing committed `CodingAgentJobEvent.statusFor` reports `DEGRADED` rather than
SUCCESS. A run that surveyed, recorded memories and committed nothing is
therefore visible instead of reading as a green run. The cap is 0 because a
re-run is a fresh `opus`/`max` session that re-surveys from scratch, and with
the report written first an empty tree means something a re-run of the same
prompt would not fix. The prompt's other half of the same fix has the agent write
the skeleton report and ledger row *first*, before the expensive survey, so a
run that stalls still leaves a reviewable artifact. It pins the primary
phase to `claude/opus` at `effort: max` for the same reason as `performance-qa`
and `pdsl-qa` — the judgment is synthesis across many workstreams, jobs and
PRs, the kind a model under-thinks — and carries no `REQUIRED_LABELS`, since it
reads tools and writes markdown and needs no Metal. Its survey window
(`REVIEW_SINCE`, 14 days) is wider than its 7-day cadence so most activity is
looked at twice across runs, which is how it tells whether an earlier proposal
was acted on. `ci/qa-…` is the branch convention for a pipeline-subject QA
follow-up a person opens from an accepted proposal; it is one of the prefixes
the survey covers (`QA_PREFIXES`), and a person — never a job — creates it.

`flaky-qa` is the pilot nondeterministic-test hunt
(`tools/ci/prompts/flaky-hunt.txt`). It starts from the flakes CI has already
observed — a test that failed in one attempt of a "Build and Test" run and
passed in a later attempt of the same commit (which `rerun-flaky-tests.sh`
surfaces) is a confirmed flake, on a known lane, with its failure output
recorded. `tools/ci/collect-observed-flakes.py` collects those into the prompt's
leads section (through `qa-round.yaml`'s `leads-script` input, run before the
prompt is built), and the round reproduces a flake on a lane this host can run or
diagnoses one it cannot (CUDA, OpenCL) from the recorded failure output; on a
finding it fixes the source of the nondeterminism in
production or test-helper code, or — when the cause is out of scope — files a
follow-up with `tracker_create_task` carrying the evidence, the same routing the
general review uses. It never ends with a bare "could not reproduce". Several
things set it apart. Its `MIN_INTERVAL_DAYS` is 7, tied with `qa-retrospective`
for the longest of any round, because it is a pilot rather than a full cadence job. It is gated by the shared
`MAX_OPEN_PRS` like every QA round (see "Two admission policies" above). Its
prompt keeps it inside the repository's test-execution limits: named, bounded
selections through the MCP test runner only, each with an explicit timeout,
repeating a small selection rather than widening it, never a module or full
suite or `AR_TEST_GROUP`/`AR_TEST_GROUPS`, and never oversubscribing the host to
force a failure (a round was once killed with exit 137 doing that). And
`PROTECT_TEST_FILES` stays
`"true"`: the test that reveals a flake is the specification, so the round fixes
the production/helper cause or files a follow-up rather than weakening the test
— it carries no `ENFORCE_CHANGES`, since an honestly empty-handed round is a
valid outcome, and pins the primary phase to `claude/opus` like the defect hunt,
telling a real flake from a deterministic failure being judgment, not mechanism.
Like `performance-qa` it carries `REQUIRED_LABELS`/`REQUIRED_LABELS_JSON`
pinning the submission and every later job on the workstream to a macOS Node, so
the Metal and native lanes its observed flakes come from are reproducible; its
caller grants the `actions: read` the collection step needs (a reusable
workflow's token is the caller's), which `qa-round.yaml` passes through because
it declares no narrowing permissions block of its own.

`concept-qa` is the pilot concept-alignment round
(`tools/ci/prompts/concept-alignment.txt`). It looks for a type that represents
an existing abstraction's concept without extending it — an orphaned interface
that extends only `*Features` mixins while an existing contract declares the
same members under other names, a parallel host-valued/producer-valued
hierarchy, a missing specialization or generalization, a marker interface with
no members — and closes one gap per round: it maps the candidate family's whole
hierarchy, states the alignment as an "is-a" claim checked member by member and
against the poms in both directions (no new dependency, no new module), makes
the type extend the existing contract with every caller updated and behavior
unchanged, adds one test that uses the type through its new supertype, and
records the relationship in the javadoc of both types and in
`docs/internals/concept-map.md` (creating that map, and its `llms.txt` entry, on
the first run that finds it absent). Every further alignment it notices is
filed with `tracker_create_task` rather than made. It only aligns new or
orphaned types onto existing contracts: renaming a member of a long-established
interface is filed as a task for a person to approve. `instanceof` bridges
between the hierarchies and adapter/converter classes are prohibited, as are
new modules, `pom.xml` edits and weakened tests. Like `flaky-qa` it is a
**pilot**, gated by the shared `MAX_OPEN_PRS` (see "Two admission policies"
above). Its `MIN_INTERVAL_DAYS` is 5, because an alignment is slower to review
than a defect fix. `PROTECT_TEST_FILES` is `"true"`, since a realignment must not
change what existing tests assert; it pins the primary phase to `claude/opus`
like `consolidation-qa`, deciding whether one type really is another being
judgment; and it carries no `ENFORCE_CHANGES` (a round that rejects every
candidate with reasons is a valid result) and no `REQUIRED_LABELS` (it needs no
Metal). Its template is this repository's own, passed by path.

`generalization-qa` is the pilot generalization round
(`tools/ci/prompts/generalization.txt`). It takes one development capability
that works today only for `common` — a FlowTree feature, an agent hook, a CI
gate or labeler, an ar-manager/consult/memory tool, a prompt template, a build
validator — and makes it usable by another repository that adopts the pipeline
(the private products that build on the platform, or any registered consumer),
by lifting what couples it to `common` (a hard-coded path, module name, Maven
assumption, repository name or branch prefix) to a consumer-supplied input whose
default is `common`'s current value, with `common`'s behavior preserved exactly.
The generalizations already done are its model: `goal-decomposition.yaml`,
`task-planning.yaml` and `qa-round.yaml` as reusable `workflow_call` workflows,
and the retrospective round parameterised by template variables and `@include`
fragments. One decisive constraint shapes the round: its branch is a
`qa/generalize-…` branch, not a `ci/…` one, so the CI-file lock and the harness
file stager drop any edit it makes under `.github/workflows/`, `.github/actions/`
or `tools/ci/` (the latter including `tools/ci/prompts/` and
`tools/ci/agent-protection/`). A capability living under a locked path is
therefore captured as a `docs/plans/` plan plus a `tracker_create_task` follow-up
for a person to land on a `ci/…` branch, never edited in place; a capability
outside the locked paths (under `flowtree/`, `tools/mcp/`, `docs/`) is freed
directly with a test through the new general path and docs for the seam. Like
`flaky-qa` and `concept-qa` it is a **pilot**, gated by the shared `MAX_OPEN_PRS`
(see "Two admission policies" above), so it does not raise the open-PR limit. Its
`MIN_INTERVAL_DAYS` is 5, as a generalization is slower to review than a defect
fix. `PROTECT_TEST_FILES` is `"true"`, since a behavior-preserving generalization
must not change what an existing test asserts; it pins the primary phase to
`claude/opus` at `effort: max` like the retrospective, because spotting the
coupling and choosing the smallest freeing change is synthesis a model
under-thinks; and it carries no `ENFORCE_CHANGES` (an honest account of rejected
candidates is a valid result) and no `REQUIRED_LABELS` (it needs no Metal).

`backlog-triage` is the pilot backlog-triage round
(`tools/ci/prompts/backlog-triage.txt`). The backlog is where every round files
its out-of-scope work and nothing processes it, so it grows without bound:
duplicates pile up, already-fixed tasks stay open, and the failures that block
master are lost among the rest. The round is **tracker-only and reversible**: it
folds duplicate tasks into their oldest with `tracker_add_artifact` (never
closing), closes an already-fixed task only behind an evidence gate (below),
lists every other already-fixed candidate against `origin/master` with its
fixing commit for a person to close, raises the priority of master-blocking and
recurring tasks — giving a master blocker the active release and the `ready`
stage through the shared `raise-master-blocking.txt` fragment the master-fix
round also uses — turns review comments left unresolved on recently merged pull
requests into backlog tasks, and posts a ranked shortlist with `send_message`.
That review-comment step covers every pull request merged into the base branch in
a look-back window derived from the round's interval rather than hard-coded:
`qa-round.yaml` passes `min-interval-days` to `build-qa-round-prompt.sh` as
`MIN_INTERVAL_DAYS`, and the builder, when the round runs, substitutes
`${LOOKBACK_DAYS}` (1.5× the interval rounded up, always at least a day longer
than it — two days for this daily round, so a late run still overlaps the last
one) and `${LOOKBACK_SINCE}` (the window's UTC start). Neither can be set through
`template-vars`, and a template naming them without an interval fails the build.
The round lists the merged pull requests from the base branch's first-parent
history, reads every review thread (resolved ones included), review body and
conversation comment, files a task for each concern that no reply and no merged
code addressed — after checking for an existing open task on the same concern, so
overlapping windows do not file duplicates — and reports the pull requests it
looked at, the tasks it filed and the comments it dismissed, with the reason.

The round's close authority is evidence-gated (the prompt's "Closing an
already-fixed task" section). It may close a task only when it can cite all of:
the specific fixing commit, by full SHA, confirmed on master with
`git merge-base --is-ancestor` and verified by reading the code at that commit
(a matching commit title is not evidence, and the change must still stand on
master: the round diffs the fixed paths between that commit and master and reads
every later commit that touched them, failing the gate on any revert or rewrite
of the fixed code); for a task that names a test (a Java class or
`Class#method`, or a Python test file, pytest node id, unittest id or `test_*`
function), a completed master "Build and Test" run whose head is that commit or
descends from it and whose job logs show that test ran and passed — every test
in it, when the task names a whole class or file, read across every job and
matrix shard that runs it (a green run that skipped or never selected the test
does not count, and one shard does not vouch for another); and a closing note
naming both — one test sentence per named test — written in the same
`tracker_update_task` call that sets `status` to `closed`, as a first line
`Closed by backlog triage: <UTC date>. ...` prefixed to the unchanged
description, and repeated as a `comment` artifact so the record survives an edit
to the description. The round re-reads the task and its artifacts just before
closing, so a person's change since its first read wins: a reopen stops the
close, and a changed scope (a new requirement, a newly named test) sends the
round back through the commit and run gates for that scope. The note makes each
closure reviewable on the task itself, and reopening the task reverses it; a
task whose description or artifacts carry such a note, but which is open again,
was reopened by a person and is never closed again by the round. The tracker has
no conditional update, so a reopen that lands between that re-read and the close
is still possible; the window is one tool call. Nothing else is closed: not a
stale-looking task, not a duplicate. The round never declines a task, never
promotes a non-blocking one to `ready`, and leaves any candidate it is unsure of
open and on the shortlist. Its `send_message` summary opens with every closure
and its evidence (commit, what it changed, and the run and jobs for a named
test), or "no tasks closed". Its workstream holds the `planner` role (it edits
tasks it does not own), scoped to this repository's own tracker project. It
changes no files, so a run that commits nothing settles like a defect hunt with
no finding — no pull request, no loop, no `ci: needs attention` — which is why
it carries no `ENFORCE_CHANGES` and no `REQUIRED_LABELS`. Its empty branch is deleted by the
next round (see "A round branch that never carried a commit" above), so the
daily runs do not accumulate branches. Like `flaky-qa`, `concept-qa` and
`generalization-qa` it is a **pilot**, gated by the shared `MAX_OPEN_PRS`. Its
`MIN_INTERVAL_DAYS` is 1, because the backlog grows every day. Its template is
this repository's own, passed by path.

`security-qa` is the pilot security-review round
(`tools/ci/prompts/security-review.txt`). None of the other rounds looks for
*security* problems on purpose, so this one does: it takes ONE bounded security
area per run (shell/process execution, path traversal, deserialization,
authorization, secrets handling, GitHub Actions posture, dependency audit, or the
agent-harness guardrails themselves) and goes deep, rotating across runs so the
whole surface is covered over weeks. Its deliverable is a fix and a regression
test that asserts the safe behaviour, never an exploit; a graceful decline of an
item outside what the agent may help with is a first-class outcome, and an honest
"this area is sound" is a real result. Like `flaky-qa`, `concept-qa`,
`generalization-qa` and `backlog-triage` it is a **pilot**, gated by the shared
`MAX_OPEN_PRS`. Its `MIN_INTERVAL_DAYS` is 7, tied with `flaky-qa` and the
retrospective for the longest, because a security finding needs careful human
triage and findings must not pile up faster than the owner can review and (for
sensitive ones) handle them privately. It pins `claude/opus` at `effort: max`, as
`generalization-qa`/`performance-qa`/`pdsl-qa` do — security reasoning (is this
reachable? what is the real impact? is this input trusted?) is the synthesis a
model under-thinks at lower effort — and keeps the test lock on, since a fix adds
a regression test and must not weaken what existing tests assert. It files
findings as ordinary backlog tracker tasks with `tracker_create_task`, which needs
no tracker role (the same way `concept-qa` and `generalization-qa` file their
out-of-scope follow-ups), so unlike `backlog-triage` it grants **no**
`tracker-capabilities`. Where a finding's detail may be described is data, not a
prompt rewrite: the caller selects the public findings fragment
(`security-findings-public.txt`) through a `SECURITY_FINDINGS_FRAGMENT`
template-var, the way the retrospective selects its visibility fragment, so a
private consumer would select `security-findings-private.txt` instead. It carries
no `ENFORCE_CHANGES` (an honestly empty-handed round is valid) and no
`REQUIRED_LABELS` (it reads and fixes code, needing no Metal). Its template is this
repository's own, passed by path and read as data, not offered as a built-in
selector.

Each job carries its **own** `concurrency` group — except the two planning
jobs, which share `project-branches` because they share one limit (see above) —
(`project-branches`, `quality-assurance`, `defect-hunt`, `flaky-qa`, `coverage-qa`, `consolidation-qa`,
`concept-qa`, `generalization-qa`, `performance-qa`, `pdsl-qa`, `qa-retrospective`, `backlog-triage`, `security-qa`, none cancelling in progress), so they serialize
independently rather than queueing behind one another. Workflow-level
concurrency would couple them — do not add one.

A `workflow_dispatch` selects a single job via the `agent` input
(`all` | `project-manager` | `quality-assurance` | `defect-hunt` | `flaky` | `coverage` |
`consolidation` | `concept` | `generalization` | `performance` | `pdsl` | `retrospective` |
`backlog-triage` | `security`); `force` is passed through to
whichever job runs, and each `ignore_interval_*` input reaches only its own job. Each job's
`if` is written as `github.event_name != 'workflow_dispatch' || ...` so a push
to master runs all of them. Adding a job means adding its selector to that
`options` list as well — a job whose selector is missing can never be dispatched
alone.

`tools/mcp/manager/project_tools.py` dispatches this workflow by filename with
`agent: project-manager` (the `project_create_branch` MCP tool). Renaming the
file or the input breaks that tool — update it in the same change.
`project_create_branch`'s `plan_title`/`plan_content` inputs only ever reach
this job's `plan-next-task` steps (`Create planning branch` /
`Seed plan document`); an operator starting deliberate work on purpose should
prefer `workstream_register`'s `plan_instructions`/`plan_content` parameters
instead (see `tools/mcp/manager/README.md`, "Starting deliberate work") —
`project_create_branch` dispatches the same merge-triggered automation that
maintains the fixed pool of active project branches, which is not the same
thing as starting a specific piece of work.

The policy this reflects: **one workflow per lifecycle event**, with two
deliberate exemptions. (A reusable workflow, such as `goal-decomposition.yaml` or
`task-planning.yaml`, has no lifecycle event of its own — it runs when another workflow calls it — so the
policy does not apply to it.) `workflow_dispatch`-only workflows stay separate because
dispatch inputs are per-workflow and merging them produces one form of mostly
inert fields (`Deploy Controller Stack` is triggered by hand often enough to
earn its own entry on those grounds alone). Privileged triggers stay separate
too — see `Cancel Merged PR Runs` below.

### What the `Master Failure Dispatch` workflow does

Lives in `.github/workflows/master-failure-dispatch.yaml`. A master run is never
retried and `auto-resolve` does not run on master, so this is what sends an
agent after a test failing on master. It fires when a master "Build and Test"
run completes. Its `gate` job runs `tools/ci/collect-master-failures.py
--gate`, which starts a round only when the most recent completed master push
run failed with at least one failing test in a test lane, and that run's commit
contains the merge of the most recent `qa/master-fix-*` pull request. A
cancelled or skipped run is passed over when choosing that run: a later merge
cancels a master run before its tests finish, so such a run says nothing about
master, and counting it would hide the failure of the run still going. The
second condition matters because master runs take hours: after a fix merges,
the newest completed run is often still one that started before it.

The round is a `qa-round` on the `qa/master-fix-` prefix. Its cadence gate
allows one round in progress at a time: an open pull request, or a branch
younger than `grace-hours` without one, holds every further master failure
off. That is the hard cap: never more than one master-fix branch, however many
master runs fail meanwhile. It sets no interval and ignores the open-PR backlog,
because a red master holds up every pull request. The same script is the
round's leads-script, so the prompt (`tools/ci/prompts/master-fix.txt`) starts
from the failing tests and their lanes. The round runs with the test lock on.
Its workstream is granted the `planner` tracker role (`tracker-capabilities:
planner`): the prompt's escalation step raises a master-blocking `backlog` task
linked to no workstream — lifting its priority, moving it to `ready` and
assigning the active release — and editing a task it does not own needs that
role, so the grant is what makes the escalation operative rather than refused.
The grant is scoped to this round; the other QA callers of `qa-round.yaml` pass
no tracker role (`backlog-triage` is the one exception, for the same escalation
and its evidence-gated closing of already-fixed tasks).

Where it runs is decided by the gate too: it prints `required_labels`, which is
`{"platform":"macos"}` when any failing test failed on a Metal lane
(`test-mac`, `test-media-mac`) and empty otherwise. The workflow passes that
value as both `required-labels` (the submission) and `required-labels-json`
(every later job on the round's workstream), so a pinned round stays on macOS
throughout and an unpinned one can be taken by any Node, Linux included. A
failure on a CPU, OpenCL or CUDA lane is no more reproducible on the macOS host,
and pinning it there only queues the round behind the other macOS-pinned
rounds. `METAL_LANES` in the script is kept equal to analysis.yaml's macOS jobs
by `test_collect_master_failures.py`.

### What the `Goal Decomposition` reusable workflow does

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
`tools/ci/resolve-release-scope.sh`; with no release plan it stops before asking
the controller anything. Otherwise it follows the dispatch jobs' order — intake
first, then nothing is created until intake is open — moves the standing branch
`orchestration/goal-decomposition` to the commit being reconciled, registers that
workstream with the tracker `planner` role and this repository as a dependent
repository, and submits the agent job. The agent changes no files; it creates
and updates tracker tasks with the general tracker tools and reports them on
the workstream. The planner role lets it create `ready` tasks and releases and
edit any task in the workspace; the prompt is what confines its updates to
tasks whose `source` carries its own `goals:<owner>/<repo>/` prefix and keeps
it off the stage and status of existing tasks.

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

### The other reusable workflows: `Task Planning`, `Implement Plan`, `Plan Review`, `QA Round`, `Plan Ready`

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
  `doc-qa`, `consolidation`, `flaky-hunt`, `retrospective`) or a path to the
  caller's own template, read as data by `build-qa-round-prompt.sh` and rendered
  but never executed. Its job's `concurrency` group keys on the calling repository and the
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

### What the `Plan Ready` workflow does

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

### Draft plan pull requests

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

### The `PLAN_APPROVERS` repository variable

A space-, comma- or newline-separated list of GitHub logins allowed to approve a
plan by marking its draft PR ready for review. The caller (`pr-target-ready-plan.yaml`)
passes it to `plan-ready.yaml` as the `approvers` input, which dispatches the
implementation workflow only for a sender in the list. It is a
repository **variable**, not a workflow value, so the allowlist changes without a
commit and is never present on a fork. **Unset means no one can approve this
way** — the transition then dispatches nothing, which is the intended
fail-closed default, not a misconfiguration to "fix" by dropping the check.

### The `pr-target-*.yaml` naming convention

Every workflow triggered by `pull_request_target` is named `pr-target-*.yaml`.
Today that is exactly three: `pr-target-register-workstream.yaml`,
`pr-target-ready-plan.yaml` and `pr-target-cancel-merged-pr-runs.yaml`.

The convention exists because of how GitHub governs this trigger on a **public**
repository. The default Actions event policy blocks `pull_request_target`, and
the owner re-enables it with a single event-policy entry restricted to trusted
actors. That entry's target field takes **one** path pattern, not a list, so
every `pull_request_target` workflow has to share a prefix for one pattern to
reach all of them — `.github/workflows/pr-target-*.yaml`. The shared prefix lets
that one pattern cover exactly these workflows and nothing else, so every other
workflow stays unrestricted.

Two rules keep the pattern exact as workflows change:

- a workflow that **gains** a `pull_request_target` trigger must be renamed to
  the `pr-target-` prefix (with `git mv`, to keep history);
- a workflow **without** that trigger must not use the prefix.

`tools/tests/test_pr_target_workflow_naming.py` enforces both directions, so a
new or retriggered workflow fails the test rather than silently falling outside
(or inside) the owner's policy pattern. Reusable workflows triggered only by
`workflow_call` — such as `plan-ready.yaml`, which `pr-target-ready-plan.yaml`
calls — are **not** renamed: they carry no `pull_request_target` trigger of
their own, and their file paths are a public interface that downstream
repositories reference with
`uses: almostrealism/common/.github/workflows/<file>@master`.

### What the `Cancel Merged PR Runs` workflow does

Lives in `.github/workflows/pr-target-cancel-merged-pr-runs.yaml`. When a PR is merged it
cancels that PR's still-running "Build and Test" runs, via
`tools/ci/cancel-merged-pr-runs.sh`. Merging is already a decision that the
checks passed, and the merge commit's own master pipeline re-runs them; the
pre-merge pipeline is holding runners for a settled question.

**It must stay in its own file.** It is triggered by `pull_request_target`,
which grants a writable token in the base-repository context. That is safe here
only because the file contains nothing that checks out or executes PR code —
`actions/checkout` with no `ref` takes the base branch, and the job's only
action is an API call driven by event metadata. Putting it in a file alongside
jobs that build PR code is how `pull_request_target` becomes a token-exfiltration
vector. Never add a `ref:` to that checkout, and never move this job into
`analysis.yaml`.

Scope is `event=pull_request` (validate) and `event=deployment` (test) runs of
`analysis.yaml` matching the PR's head branch **and** head repository. The event filter is load-bearing: under a
fast-forward or rebase merge, master's new head can be the same SHA as the PR
head, so a SHA-based filter would cancel the master pipeline. The
head-repository match keeps a fork's branch from matching a same-named branch
here.

A second job, `cancel-branch-jobs`, tells the FlowTree controller that the PR
reached a terminal state. It POSTs to the controller's `/api/pr-events` through
`tools/ci/cancel-pr-branch-jobs.sh`, and the controller cancels the agent jobs
on the head branch that it accepted before the PR closed. Unlike `cancel`,
it is **not** gated on `merged`: a close without a merge settles the branch's
work too. It holds the `FLOWTREE_CF_ACCESS_CLIENT_SECRET` controller credential
and fails soft. An unreachable controller, an `ok:false` answer, or a PR whose
head repository was deleted (no clone URL) is a workflow warning, and the stall watchdog stays the backstop. It is safe under
`pull_request_target` for the same reason as `cancel`: it checks out no PR
code, and `HEAD_BRANCH`, `REPO_URL` and the other event values reach the script
through `env`, never interpolated into `run:`. Because a fork supplies its own
event metadata, the controller cancels only a workstream that names the event's
head repository (`REPO_URL`, the head repo's clone URL). A branch name alone,
or a workstream that names no repository, is never enough.

### What the `Register Workstream` workflow does

Lives in `.github/workflows/pr-target-register-workstream.yaml`. It registers a pull
request's head branch as a FlowTree workstream on `pull_request_target`
(`opened`, `reopened`, `synchronize`, base `master`), by running
`tools/ci/register-workstream.sh`.

It exists because `analysis.yaml`'s `register-workstream` job cannot cover every
pull request. GitHub starts no `pull_request` run for a pull request that
conflicts with its base, since there is no merge commit to build, so a pull
request opened in a conflicted state had no validate run, no `register-workstream`
job and therefore no workstream — and without a workstream nothing can be
dispatched to resolve the conflict. A pull request opened from a harness
`rescue/<jobId>` branch has been one such case. `pull_request_target` runs the
base branch's copy of the workflow and needs no merge commit, so it fires
whatever the merge state.

**It must stay in its own file**, for the reason `Cancel Merged PR Runs` does.
It holds `FLOWTREE_CF_ACCESS_CLIENT_SECRET` under a trigger that runs in the
base repository's context, which is safe only because the file runs nothing
from the pull request:

- its `actions/checkout` has no `ref`, so it takes the base branch and the
  script it runs is master's copy. That is why it has no "Verify registration
  script integrity" step: `analysis.yaml`'s job needs one because a
  `pull_request` checkout is the pull request's own tree. Never add a `ref:`;
- it runs only for a head branch in this repository
  (`github.event.pull_request.head.repo.full_name == github.repository`). A
  fork's branch could not be cloned from this repository's URL, so a workstream
  for it would be unusable;
- the head and base branch names reach the script through `env`, never
  interpolated into `run:`. A branch name is chosen by the pull request's
  author and git refs permit shell metacharacters;
- its only permission is `contents: read`.

Registration is best-effort and does not fail the run: a missing service token
is a notice, and a failed registration is a warning.

**It overlaps the `analysis.yaml` job on purpose, and neither needs to know
about the other.** For a mergeable pull request both fire within seconds of each
other, and for a docs-only one — which `analysis.yaml`'s job skips — this
workflow registers while `auto-review-submit` creates the workstream on
submission. What makes that safe is the controller, not the workflows:
`POST /api/workstreams` returns the workstream that already exists for a branch
and repository, and it looks for one and creates one as a single step
(`NotifierRegistry.registerExclusively`), so requests that arrive together
still produce one workstream. Do not add a workflow-level guard against the
overlap (a shared concurrency group, a "was it registered already" query). A
group keeps one pending job and drops the rest, and it would not cover the
submissions that create a workstream themselves; a query followed by a
registration is the same race moved into the pipeline.
`register-workstream.sh` then applies `SETTLED_CI_TRIGGER` to the existing
workstream with an update, so whichever path loses the race still leaves the
trigger set.

Like every `pull_request_target` workflow it runs the copy on the base branch,
so a change to it takes effect only once merged, and cannot be exercised from
the pull request that makes it. `tools/tests/test_register_workstream_conflict.py`
pins the trigger, the checkout, the fork guard, the permissions and the `env`
rule; `WorkstreamRegistrationHandlerTest` pins the controller half.

### What the `Conflict Resolution` workflow does

Lives in `.github/workflows/conflict-resolution.yaml`, a thin caller of the
reusable `.github/workflows/conflict-resolution-run.yaml`. It is the automatic
counterpart to launching a resolve-conflicts job by hand. A pull request whose
branch conflicts with master (`mergeable_state` dirty) cannot merge and gets no
`pull_request` run — GitHub builds no trial-merge commit — so the pipeline never
saw it and it sat at `ci: needs attention`. This dispatches a conflict-resolution
agent for every such pull request.

It runs on a **schedule** (GitHub computes `mergeable` lazily, so a conflict that
appears when master moves is noticed on the next tick), on a **push to master**
(the moment a merge can newly conflict open pull requests), and on
**`workflow_dispatch`** with an optional dry run. `tools/ci/dispatch-conflict-resolution.py`
does the work: it lists the repository's open pull requests, polls each
candidate's lazily-computed `mergeable`, and for every dirty one submits a job to
its workstream through `submit-agent-job.sh` with a prompt built from
`tools/ci/prompts/resolve-conflicts.txt` (resolve the in-progress base merge the
harness left, preserving both sides' intent, and run the touched tests as a
bounded selection; the harness commits the merge and pushes).

Every guard is in the dispatcher, so it never starts the wrong job or the same
job twice: it skips a **fork**, a **draft**, a pull request **targeting a base
other than** the configured base-branch (resolving it against the wrong base
would add unrelated changes without fixing the reported conflict), a branch
whose workstream **another repository owns** (the controller's
`matchedAsDependentRepo`, the same stand-down auto-review follows — this
repository is only a dependent there and the owning repository's job resolves
both sides), a workstream with a **job pending or running**
(`workstream-idle.sh`), a head at the **per-PR remediation cap**
(`remediation-cap`), and a head SHA it has **already dispatched for**. A
consuming repository can also set the reusable workflow's
`registered-workstreams-only` input, which skips a branch with **no live
workstream registered** instead of registering one on demand; this repository
leaves it off. The
submission is `automated`, so the controller's accept-automated-jobs switch
(checked up front) governs it. On a successful submission it sets a
`conflict-resolution` pending commit status on the head SHA; that status dedupes
the next round and is what `pr-status-labels.py` reads to show the pull request as
`ci: auto-fix` rather than `ci: needs attention` while the job is in flight. A
push that resolves the conflict moves the head off the commit, so the status and
the label clear by themselves.

**It must run only from the default branch.** Like `PR Status Labels` and
`Register Workstream` it holds the controller credential and runs no pull request
code: its triggers (schedule, master push, manual dispatch) never run a pull
request's copy of the workflow, and the reusable workflow checks out the
dispatcher from this repository (`framework-ref`), never the pull request's tree.
It acts only on same-repository head branches (the fork guard). Never give it a
`pull_request`/`pull_request_target` trigger or a checkout of pull request code.
`tools/tests/test_dispatch_conflict_resolution.py` pins the selection and every
guard.

### What the `PR Status Labels` workflow does

Lives in `.github/workflows/pr-status-labels.yaml`, a thin caller of the
reusable `.github/workflows/pr-status-labels-run.yaml`. A pull request passes
through a validate run, an agent's review loop, the test run with its retries,
possibly an agent fixing what the test run found, and back again, so a running
or green check no longer says whether anything is still to come. This workflow
gives every open pull request from this repository one label for its stage:

| Label | Meaning |
|-------|---------|
| `ci: validating` | The head commit's validate run is running, or none has started yet |
| `ci: auto-review` | The validate run finished and sent a review agent (`auto-review-submit` or `auto-resolve-python-submit` succeeded). The agent either pushes, which starts a new validate run, or finds nothing to change, which starts the test run |
| `ci: full tests` | The head commit's test run is running, including a re-run attempt, or failed within the last 15 minutes on an attempt before `MAX_ATTEMPTS`, so the retry gate may still re-run it |
| `ci: auto-fix` | The test run failed and an agent was sent: `auto-resolve` staged a request in the latest attempt, or `auto-resolve-python-submit` succeeded. Also shown for a dirty pull request while a conflict-resolution job is in flight for its head commit (the `conflict-resolution` commit status) |
| `ci: ready for review` | The head commit's newest test run succeeded, the newest `Test Checks` and `All Checks` check runs (by id, so a queued one counts) both passed, and the pull request has no merge conflict |
| `ci: ready to launch` | A settled draft plan pull request an approver could launch now by marking it ready for review. Replaces `ci: ready for review` on that one settled stage (both would otherwise read "green and done"); sits beside `ci: needs attention` or `ci: review limit` instead. Never both `ci: ready to launch` and an in-progress stage (`ci: validating`/`ci: auto-review`/`ci: full tests`/`ci: auto-fix`) |
| `ci: needs attention` | CI stopped with no agent working on it: a run failed or was cancelled without a submission, the submission was refused or never made, the dispatched agent ended BLOCKED or FAILED without a commit (see below), a test run passed while `All Checks` did not, or a merge conflict with no conflict-resolution job in flight |
| `ci: review limit` | Shown in place of `ci: auto-review` or `ci: auto-fix` when the controller refused the pass because the pull request reached the per-PR remediation cap (`RemediationBudgetGuard`, 10 passes by default). Auto-dispatch is paused until a commit no pass produced lands; a person needs to look. Never stalls |
| `ci: companion` | Shown in place of `ci: auto-review` on a **companion** pull request: its branch belongs to a workstream another repository owns, so the controller skipped its review (`matchedAsDependentRepo`) and `submit-agent-job.sh` marked the head commit with the `dependent-repo` status. The owning repository's pull request runs the review loop for both and, when it settles, starts this pull request's test run, which is read as usual. Stalls only after 24 h, longer than the owner's stages take together, so `ci: stalled` beside it means the pair is stuck. See "Pull request pairs" in `tools/ci/README.md` |
| `ci: stalled` | Added beside the stage label when the stage has lasted longer than `LABELS` in the script allows (1 h validating, 4 h auto-review or auto-fix, 10 h full tests, 24 h companion) |

`tools/ci/pr-status-labels.py` derives the stage from the API on every run:
the head commit's newest `pull_request` and `deployment` runs of
`analysis.yaml`, their jobs, the `auto-resolve-request` artifact and the
commit's check runs. It never reads the labels already present or relies on
the triggering event, so a missed or out-of-order event is corrected by the
next run. A `Build and Test` run starting or completing updates its branch's
pull request; an `Auto-Resolve Submit` completion (a retry or a submission),
the half-hourly schedule and a manual dispatch update every open pull request.
The schedule is what notices a stalled stage. Labels outside `ci: ` are left
alone.

A cap refusal leaves the submit step green: the controller answers `skipped`,
and `submit-agent-job.sh` exits 0. Each remediation submitter
(`auto-review-submit`, `auto-resolve-python-submit` and Auto-Resolve Submit's
`submit`) passes the pull request's head commit as `CAP_STATUS_SHA` and holds
`statuses: write`. On that refusal the script sets a failing
`remediation-cap` commit status on the head commit, which the labeller reads
as `ci: review limit`. The status is needed because Auto-Resolve Submit runs
belong to the default branch, not the pull request, so nothing else on the
pull request records that the loop stopped. A new commit has no such status,
and a commit no pass produced also resets the controller's count, so the label
clears by itself.

**`ci: auto-review` and `ci: auto-fix` mean a job was submitted and is still
working.** A submit step that succeeded is not proof: `submit-agent-job.sh`
exits 0 when automated jobs are off, and a staged `auto-resolve-request` only
says a request was prepared. Three more commit statuses on the head commit
close that gap, and a failing one reads `ci: needs attention` with its
description (the reason) shown as the stage's reason:

| Status | Written by | Means |
|--------|------------|-------|
| `remediation-submitted` | `submit-agent-job.sh` (with `CAP_STATUS_SHA`) | `success`: the controller created a job. `failure`: it refused the submission because automated jobs are off, or created no job |
| `remediation-outcome` | the controller (`RemediationOutcomeReporter`, at the terminal choke point) | `failure`: the dispatched remediation pass (auto-review, auto-resolve, conflict resolution) ended BLOCKED or FAILED with no commit; the agent's reason is also posted as a pull request comment, with private repository names and links, session links and bare ids removed |
| `remediation-rejected` | `submit-staged-request.sh`, Auto-Resolve Submit | `failure`: a staged request was not submitted |

Only a status created after the run in question started counts, and the newest
of them decides, so a re-run that sends a new agent supersedes an earlier
outcome. A staged fix request with none of them is given 30 minutes for
Auto-Resolve Submit to run, then reads `ci: needs attention`. A companion pull
request reads `ci: companion` on its test run too. The controller marks a head
only while it is still the commit the pass was sent for (the submission's
`triggerCommit`, kept with the registered pass). The readings ride on
`cap-status`: a caller of the reusable workflow that sets it — any repository
using the FlowTree remediation submitters — gets them with no further input.

**Unknown mergeability is never `ci: ready for review`.** GitHub computes
mergeability lazily and answers `mergeable_state: "unknown"` for a while after
a push, which used to flip a conflicted pull request to ready and back. The
labeller re-reads the pull request a few times, and if it is still unknown it
keeps an existing `ci: needs attention` or shows `ci: validating` until it
settles.

It runs from the default branch with `issues: write` and `pull-requests: write`
and executes no pull request code: it checks out the default branch's
`tools/ci` and only reads the API and writes labels. Keep it that way. The
script's `MAX_ATTEMPTS` must equal `auto-resolve-submit.yaml`'s;
`tools/tests/test_pr_status_labels.py` pins that, the workflow's permissions
and checkout, and each state.

**Adopting it in another repository.** Everything about the script that is
specific to this repository's own pipeline — the CI workflow file name, the
FlowTree remediation job and artifact names, the aggregator check-run names,
whether a separate test-run stage exists at all, and the plan-approval
directory layout — is read through `pr-status-labels.py`'s `Config` class, set
from environment variables the reusable workflow's inputs populate. A
consumer's caller needs only this (see `pr-status-labels-run.yaml`'s header
for the full adoption example and every input):

```yaml
on:
  workflow_run:
    workflows: ["<its CI workflow's name>"]
    types: [requested, completed]
  schedule:
    - cron: "*/30 * * * *"
  workflow_dispatch:
concurrency:
  group: pr-status-labels-${{ github.event.workflow_run.head_branch || 'all' }}
  cancel-in-progress: false
jobs:
  label:
    uses: almostrealism/common/.github/workflows/pr-status-labels-run.yaml@master
    # The reusable workflow declares no permissions of its own, so these are the
    # token the labeller runs with; add `statuses: read` only with `cap-status`.
    permissions:
      actions: read
      checks: read
      contents: read
      issues: write
      pull-requests: write
    with:
      branch: ${{ github.event.workflow_run.head_branch || '' }}
      workflow-file: ci.yml   # its own CI workflow's file name
```

The reusable workflow's own input defaults assume **none** of this
repository's FlowTree machinery (empty submitters, no aggregator checks, no
plan-approval directory, no separate test-run stage), so a repository with no
equivalent gets only the labels that apply to it — `ci: validating`,
`ci: needs attention`, `ci: ready for review`, `ci: stalled` — and never one
that assumes a job, artifact or check it does not have. This repository's own
caller (`pr-status-labels.yaml`) passes every FlowTree-specific input
explicitly, so its behaviour is unchanged by the extraction. It checks out
`tools/ci` from an explicit `framework-repository`/`framework-ref` (this
repository's own checkout, by default), never from the consumer's tree, the
same trust rule the other reusable workflows follow (see "Reusable workflows"
in `tools/ci/README.md`). `tools/tests/test_pr_status_labels.py`'s `ConfigTest`
and `GeneralizationTest` cover the environment-variable parsing and each
generalization switch; `ReusableWorkflowTest` pins the trusted checkout and the
generic defaults.

### What the `analysis` job does

Waits for `build`, `test`, `test-flowtree`, `test-media`, `test-mac`,
`test-media-mac`, `test-cl`, `test-media-cl`, `test-cuda` and `test-media-cuda`
(any may be skipped). The mac, CL and CUDA jobs upload no coverage; they are
in `needs` so that the input to `analysis` is not narrower than the input to
`all-checks` — `auto-resolve` depends on `analysis`, so on its attempt it does
not proceed until the same set of jobs that decide `all-checks` has reported. Downloads all
`coverage-*` artifacts, merges them with JaCoCo CLI, generates an XML report for
Qodana. The `mkdir -p all-coverage` guard ensures it tolerates missing artifacts
when test jobs are skipped.

---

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
  to run something broad — see [`tools/ci/README.md`](../tools/ci/README.md#test-execution-limits).

---

## Rules for Modifying the CI

### Before making any change

1. **Read this file first.**
2. **Read the actual pom.xml files** for every module you are reasoning about.
   Do not state a dependency relationship without quoting pom.xml evidence.
   Use: `grep -o '<artifactId>ar-[^<]*</artifactId>' <module>/pom.xml`
3. **Check both directions.** "Does A depend on B?" and "Does B depend on A?"
   are different questions. Check both by grepping ALL pom.xml files.

### Adding a new test job

- Identify exactly which modules the job tests.
- Decide its mode (see "Validate and Test Runs"). A job that runs on the
  self-hosted fleet, takes long, or is retry-eligible belongs in test runs:
  put `needs.changes.outputs.run_tests == 'true' &&` at the start of its `if`.
- Trace which layer flags those modules depend on (using the graph above).
- Gate the job on the correct `*_changed` flags.
- Add the job to `analysis`'s `needs` list.
- Add coverage upload following the `coverage-*` naming pattern.

### Adding a new module

- Determine which layer it belongs to based on its dependencies.
- If it introduces a new top-level directory, add a `*_changed` flag to the
  `changes` job and gate the appropriate test job on it.
- If it depends on the `flowtree` family, add its tests to `test-flowtree`
  (this job runs on every code change) — do NOT create a separately-gated job.
- If it depends on `tools`, add its tests to the appropriate tools-using
  job (`code-policy-check` or `test-timeout-check`).

### Changing layer flags

- The `set_all_flags_true` shortcut and the detection loop must list exactly
  the same set of layer names. Keep them in sync.
- Never add a flag that no job consumes — dead flags confuse future agents.
- Non-layer path-based flags (e.g., `python_changed`) follow the same
  contract: detection must run in the `pull_request` branch, `set_all_flags_true`
  must include the flag, and any job gated on the flag must AND it with
  `code_changed == 'true'` so docs-only PRs still skip everything.

  **Sanctioned exceptions: `docker-build` is gated on `images_changed` alone,
  and `python-evals` on `evals_changed` alone.** The `code_changed`
  conjunction exists so a docs-only PR skips the *test* pipeline, and every
  other flag-gated job tests code. These two do not: `docker-build` verifies a
  build artifact, and documentation is one of that artifact's inputs, because
  ar-manager bakes the corpus into its image; `python-evals` measures consult
  against that same corpus. ANDing either with `code_changed` would skip it on
  precisely the change that alters the corpus — `code_changed` is false for a
  docs-only PR, since the detector excludes `docs/` and `*.md`. Do not "fix"
  these back to the general rule. Any future job in the same position (one
  whose inputs include documentation) belongs in this exception too.

---

## Common Mistakes to Avoid

**Mistake: Assuming nothing depends on a module after one grep.**
Always grep ALL pom.xml files for `ar-<module-name>` to find every consumer.

**Mistake: Confusing dependency direction.**
`flowtree/runtime` depends on `flowtree/api` (core is the consumer).
`flowtree/api` does NOT depend on `flowtree/runtime`.

**Mistake: Adding a layer flag for a standalone module.**
`flowtree/` and `tools/` are not layers. Their tests run in
specific jobs (`test-flowtree`, `code-policy-check`) that always execute on
code changes. Do not create spurious layer flags for them.

**Mistake: Adding test steps to the `build` job.**
`build` is the critical path — every job that compiles or tests waits for
it. Keep it limited to `mvn install -DskipTests`. Add new test coverage in a
dedicated job that gates on `build` (and whatever validation jobs make sense)
so the rest of the pipeline is not blocked.

**Mistake: Forgetting to add a new test job to `analysis` needs.**
Every job that uploads `coverage-*` artifacts must appear in `analysis`'s
`needs` list, or analysis will run before coverage is available.

**Mistake: Removing `test` from `analysis` needs.**
The `test` job generates the bulk of coverage data. `analysis` must
always wait for it even though it may be skipped on flowtree-only branches.
