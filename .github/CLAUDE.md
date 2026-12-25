# CI Pipeline — Guidelines for Claude Code

This file is the entry point to the CI reference for `.github/workflows/` and
`analysis.yaml` in particular. **Read this file before touching any CI
configuration**, then open the detailed document for the part of the pipeline
you are changing. It holds the module dependency graph, how layer gating works,
the rules for modifying the CI and the common mistakes. Everything else lives in
`docs/ci/`, indexed below.

---

## Detailed CI Reference

Each document below holds the full description of its jobs or workflows: why
they exist, what they gate on, and the tests under `tools/tests/` that pin them.
Read the one covering the job or workflow you are changing before you edit it.

| Document | Covers |
|----------|--------|
| [docs/ci/test-runs.md](../docs/ci/test-runs.md) | Validate runs and test runs (`run_tests`, `full_matrix`, the `All Checks` and `Test Checks` gates), how a test run is started with a deployment to the `test` environment, concurrency across the two modes, and the test execution limits for agent-submitted jobs |
| [docs/ci/analysis-jobs.md](../docs/ci/analysis-jobs.md) | `python-evals`, `agent-volume-isolation`, the branch checks (test integrity, the CI file lock, the pom.xml structure lock, agent-commit-validation), `build`, controller-driven build-runner selection, `maven-cache`, re-run jobs and artifacts, sharing the build, `test-flowtree`, `test`, `test-media`, tests excluded from the pipeline profile, `!cancelled()` in `needs` chains, and the `analysis` job |
| [docs/ci/remediation-jobs.md](../docs/ci/remediation-jobs.md) | `auto-review`, `auto-resolve-python` and `auto-resolve`: which agent a run submits, failure routing and flaky-test retries |
| [docs/ci/hardware-lanes.md](../docs/ci/hardware-lanes.md) | The CPU, GPU (macOS Metal), CL (ROCm) and CUDA lanes, `test-cl`/`test-media-cl` and `test-cuda`/`test-media-cuda` |
| [docs/ci/deployment.md](../docs/ci/deployment.md) | `docker-build`, `deploy-rehearsal` (which, in master's push run, publishes the controller-stack images it tested and records their digests) and the `Deploy Controller Stack` workflow (which deploys exactly those digests, builds nothing, and has a one-command rollback) |
| [docs/ci/agent-dispatch.md](../docs/ci/agent-dispatch.md) | `Master Agent Dispatch` (the QA rounds and their `qa/` branch prefixes such as `qa/docs-` and `qa/coverage-`, the open-PR limit `MAX_OPEN_PRS`, backlog triage and its evidence-gated close authority, planning jobs) and `Master Failure Dispatch` |
| [docs/ci/planning-workflows.md](../docs/ci/planning-workflows.md) | The reusable `Goal Decomposition`, `Task Planning`, `Implement Plan`, `Plan Review`, `QA Round` and `Plan Ready` workflows, draft plan pull requests and `PLAN_APPROVERS` |
| [docs/ci/pr-workflows.md](../docs/ci/pr-workflows.md) | The `pr-target-*.yaml` naming convention, `Cancel Merged PR Runs`, `Register Workstream`, `Conflict Resolution` and `PR Status Labels` |

`.github/CI_ARCHITECTURE.md` describes the pipeline's design and history, and
`tools/ci/README.md` describes each script under `tools/ci/`.

### PR Status Labels: the `REVIEW_THREADS_ACCEPT_ANY_REPLY` variable

`PR Status Labels` (`pr-status-labels.yaml` → `pr-status-labels-run.yaml` →
`tools/ci/pr-status-labels.py`) holds a pull request out of
`ci: ready for review` while a review thread is unanswered, and a thread is
answered only when its latest comment ends with the agent reply marker
(`tools/ci/review_thread_state.py`). The GitHub Actions configuration variable
`REVIEW_THREADS_ACCEPT_ANY_REPLY` is a **temporary** switch for the window
before the controller deploy that makes agent replies carry the marker:

- exactly `true`: any reply after a thread's root comment answers it
  (resolved and CodeRabbit-root threads are unchanged; a thread with only its
  root comment is still waiting). Every pull request's printed reason and the
  step summary then say "(review-thread marker check disabled by
  REVIEW_THREADS_ACCEPT_ANY_REPLY)", so it is never on silently;
- unset, empty or anything else: the marker rule.

The reusable workflows (`pr-status-labels-run.yaml`, `companion-sync-run.yaml`)
read it as `${{ vars.REVIEW_THREADS_ACCEPT_ANY_REPLY }}` and pass it to the
script as an environment variable of the same name. In a called workflow `vars`
is the caller repository's, so no caller workflow needs editing. A repository
variable covers one repository; an organization-level variable covers every
repository in the organization. The owner deletes the variable after the
controller deploy that ships the marker. See "Pull request pairs" in
`tools/ci/README.md`.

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
mcp/processor         (no AR dependencies; JDK only)
mcp/framework         → jackson-core (test scope only: mcp/processor)
```

(Artifact IDs: `ar-flowtreeapi`, `ar-flowtree-base`, `ar-flowtree-agents`, `ar-flowtree-python`, `ar-flowtree-runtime`, `ar-graphpersist`, `ar-mcp-processor`, `ar-mcp-framework`; `mcp/pom.xml` is the `ar-mcp` aggregator that lists the `mcp/` modules.)

**Critical facts:**
- `flowtree/runtime` CONSUMES engine-layer modules. No named layer depends on the flowtree family.
- `tools` CONSUMES `ml` (engine layer). Tools tests run in `code-policy-check`
  and `test-timeout-check`, not in any layer-gated job.
- `flowtree/api`, `flowtree/base`, `flowtree/agents`, `flowtree/graphpersist`, and `flowtree/python` are only consumed by the flowtree family.
- `mcp/` depends on no `ar-*` module and no named layer depends on it. The
  `build` job compiles it through the root reactor; no test job runs its tests
  yet (see the `mcp/` entry under "Adding a new module").
- `flowtree/agents` holds the `AgentRunner` abstraction + `ClaudeCodeRunner`; the runtime
  depends on it (not the reverse), and the registry's hard-wired `ClaudeCodeRunner::new`
  default is now in this module — runners that need flowtree/runtime types must
  register themselves via `AgentRunnerRegistry.register(...)` from a higher module.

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
| `host_install_changed` | `flowtree/runtime/agent/linux/`, `flowtree/runtime/agent/host/`, `flowtree/runtime/agent/macos/install.sh`, `flowtree/runtime/agent/entrypoint.sh`, `flowtree/runtime/rebuild.sh` | `python-tests` (`test_linux_host_install.py`'s `ScriptHygieneTests` shellcheck lint of those scripts; `test_shellcheck_in_ci.py` keeps the flag and the lint list equal) |
| `agent_isolation_changed` | agent compose/entrypoint, `DockerNode.java`, `DockerCliContainerLauncher.java` + isolation validator (+ `analysis.yaml`) | `agent-volume-isolation` |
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
`python-evals` job covers" in [docs/ci/analysis-jobs.md](../docs/ci/analysis-jobs.md)).
The `agent_isolation_changed` flag is likewise path-based and gates
`agent-volume-isolation` (folded in from a former standalone workflow).

---

## Rules for Modifying the CI

### Before making any change

1. **Read this file first**, then the `docs/ci/` document for the jobs you
   are changing.
2. **Read the actual pom.xml files** for every module you are reasoning about.
   Do not state a dependency relationship without quoting pom.xml evidence.
   Use: `grep -o '<artifactId>ar-[^<]*</artifactId>' <module>/pom.xml`
3. **Check both directions.** "Does A depend on B?" and "Does B depend on A?"
   are different questions. Check both by grepping ALL pom.xml files.

### Adding a new test job

- Identify exactly which modules the job tests.
- Decide its mode (see [docs/ci/test-runs.md](../docs/ci/test-runs.md)). A job that runs on the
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
- If it lives under `flowtree/`, `test-flowtree` tests it as soon as the root
  `pom.xml` lists it: the job reads its module list from the reactor
  (`tools/ci/flowtree-modules.py`), so no CI change is needed. A module elsewhere
  that depends on the `flowtree` family needs its tests added to `test-flowtree`
  (this job runs on every code change) — do NOT create a separately-gated job.
- If it depends on `tools`, add its tests to the appropriate tools-using
  job (`code-policy-check` or `test-timeout-check`).
- `mcp/` is a top-level directory whose root `pom.xml` entry is the `mcp`
  aggregator, not its leaf modules. It has no `*_changed` flag and no test
  job yet: a `test-mcp` job (in `analysis.needs` if it uploads coverage) and
  its gating land on a `ci/...` branch before the first `mcp/` tests do.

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
