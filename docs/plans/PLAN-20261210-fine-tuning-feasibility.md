---
status: completed
created: 2026-12-10
closed: 2026-12-16
tracker: [57251aa6-199a-4638-81ae-19cebfd536da]
---

# Set a Fine-Tuning Feasibility Threshold and Resolve the `AggressiveFineTuningTest` `knownIssue` Markers

**Tracker task:** `57251aa6-199a-4638-81ae-19cebfd536da`, "Set a fine-tuning
feasibility threshold and resolve the `AggressiveFineTuningTest` knownIssue
markers". **Release:** the release under development, named by the root
`pom.xml` version.

## Outcome

Fix one explicit, written definition of "feasible" — a wall-clock and a
peak-memory budget on a named Linux runner class — then measure each of the
three `@TestProperties(knownIssue = true)` methods in
`AggressiveFineTuningTest` (studio/compose) **individually, one method per
fresh JVM**, against that budget. For every method the outcome is one of two
things, decided by the measurement and nothing else:

- **It is within budget → the `knownIssue` marker is removed**, and the method
  joins the CI suite (it then runs in `test-media` and the accelerator media
  lanes). This strengthens the suite.
- **It exceeds the budget → the marker stays**, and the method's javadoc gains
  a short record of the measured wall time and peak memory and the reason the
  budget is exceeded. This is not a new skip: the marker already exists and the
  method already ran nowhere; the only change is that its exclusion is now
  justified with data instead of being unexplained.

The threshold itself is written into the `AggressiveFineTuningTest` class
javadoc, so the next reader sees the bar every marker is held to. No assertion,
dimension, tolerance, timeout or `@TestDepth` is weakened, and no new skip
marker is introduced anywhere.

Expected result from the existing evidence (to be confirmed by measurement, not
assumed): `testProfiledFineTuning` (embed=64) is very likely within budget and loses its
marker. `testCompilationScaling` (embed ≤ 256, depth=1) is probably within the
time budget but not by a wide margin: six configurations in sequence, each a
5–14 s forward compile plus a 14–21 s cold step and a ~1 s warm step on the
re-baseline host, comes to roughly 2–4 minutes before JVM start-up against a
5-minute bar, and the 4-vCPU reference class may be slower than that host (see
also Q1 on what its pass would prove);
`testAggressiveFineTuning` (production scale embed=1024, depth=16, with
cross-attention conditioning and inference) is the one that may legitimately
exceed it and keep a data-backed marker.

## Background: the withdrawn "infeasible" verdict

An earlier verdict that LoRA fine-tuning of small `DiffusionTransformer`s was
"infeasible" rested on measurements of minutes-to-tens-of-minutes compile times
and timeouts at embed=256. A September 2026 re-baseline
(`docs/internals/training-compile-performance.md`) traced those numbers to three
defects, now fixed:

1. per-entry `Constant` construction in `ExpressionMatrix.uniqueNonZeroOffset`
   (about 80% of a cold backward pass), replaced by `isNonZero`;
2. an instruction-cache collision in `Assignment.signature()` that failed every
   embed ≥ 64 configuration in `compileForTraining()`;
3. input-shape drift in `DiffusionTrainingDataset` that failed every
   `ModelOptimizer` run immediately.

After the fixes, the cold first training step took 14–21 s and did **not** grow
with embedding width from 8 to 256, and each additional transformer block added
about 1 s (both recorded in `training-compile-performance.md`). The re-baseline
commit's own working notes — a plan file since removed, not the durable doc —
also recorded `testProfiledFineTuning` (embed=64) passing in about 35 s (8.3 s
compile, the rest training) on the measurement host; that host was not the
reference runner class defined below, so the figure is a prior, not a
measurement against the threshold. On that basis the "infeasible" verdict was withdrawn as unsupported — but **no
feasibility threshold was ever fixed**, so the three `knownIssue` markers were
left in place with nothing to measure them against. This plan supplies that
missing threshold and resolves the markers against it.

The re-baseline explicitly did **not** measure production sizes (embed=1024,
depth=16), cross-attention conditioning, or latent lengths beyond 2, and warned
that at those sizes run time rather than compile time may dominate. That is
exactly the configuration of `testAggressiveFineTuning`, which is why that
method is treated as the open question rather than an assumed pass.

## The three methods under measurement

Each is measured in its own JVM; none is run as part of the whole class or
module.

| Method | What it trains | Model / data size | Timeout today | Prior evidence |
|---|---|---|---|---|
| `testAggressiveFineTuning` | Full pipeline (`runFineTuningPipeline`): create → `compileForTraining()` → train 5 epochs → save adapters → `DiffusionSampler` inference (`PingPongSamplingStrategy`, **10 inference steps** over a 1000-step noise schedule) → write WAV | **Production scale**: io=64, embed=1024, depth=16, heads=8, condTokenDim=768, globalCondDim=768, latentLen=4, 3 synthetic samples, repeat factor 2. Writes its outputs under the module-relative path `results/generated_audio` | `@Test(timeout = 5*60000)` (5 min), `@TestDepth(1)` | **Not measured** by the re-baseline; the warned-about case where run time may dominate |
| `testCompilationScaling` | `compileForTraining()` plus two `optimize(1)` steps (cold, warm) across six configs (embed 8→256, io 4→64, heads 1→4, **depth=1**), logged as a table. **A failing configuration is caught, logged as `FAILED` and recorded**, and the method asserts at the end that no configuration failed (treating a configuration whose cold or warm step was not measured as a failure) | Six single-block models, latentLen=2, no cross-attn | `@Test(timeout = 5*60000)` (5 min), `@TestDepth(2)` | Per-config cold step 14–21 s in the re-baseline; six configs run sequentially in one JVM |
| `testProfiledFineTuning` | embed=64 pipeline: create → compile → train 3 epochs inside an `OperationProfileNode`, saved to `results/finetune_profile_embed64.xml` for `ar-profile-analyzer` | io=32, embed=64, depth=1, heads=2, globalCondDim=64, latentLen=2 | `@Test(timeout = 5*60000)` (5 min), `@TestDepth(2)` | About 35 s on the re-baseline measurement host (see Background) |

`testAggressiveFineTuning` and `testProfiledFineTuning` still pass on completion
without throwing. `testAggressiveFineTuning` (via `runFineTuningPipeline`) now
asserts that training produced finite losses and that the adapter and WAV
outputs were written; `testProfiledFineTuning` (via `runProfiledFineTuning`)
compiles and trains inside a profile and asserts only that training produced
finite losses — it saves no adapters and writes no WAV output.
`testCompilationScaling` now records
each configuration's failure and asserts at the end that none failed, so it no
longer passes when its configurations throw. See open question Q1 for what the
remaining "completes without an uncaught exception" passes prove for "passes in
every lane".

Note the class already carries a parallel set of **individually selectable**
measurement methods (`testScalingLockstep*`, `testScalingFixedDims*`,
`testScalingDepth*`, `testProfiledBackwardEmbed64`) that are annotated
`@TestProperties(excludeProfiles = TestUtils.PIPELINE)` rather than `knownIssue`
and therefore run locally but not in CI. Those are out of scope for this task —
they are deliberately CI-excluded diagnostic probes, not candidates for the
suite — and are **not** touched. The task is only the three `knownIssue`
methods above.

## How `knownIssue`, `@TestDepth` and the CI lanes decide what runs where

Verified against `TestUtils`, `TestDepthRule`, the CI workflow and
`.github/CLAUDE.md`:

- `TestUtils.getSkipKnownIssues()` returns `true` when `AR_TEST_PROFILE=pipeline`
  **and** when `getSkipLongTests()` is `true` (the default when the profile is
  not pipeline and `AR_LONG_TESTS` is unset). CI sets `AR_TEST_PROFILE=pipeline`,
  so **every `knownIssue` method is skipped in every CI lane**, via
  `TestDepthRule`, which for a `knownIssue` method with
  `getSkipKnownIssues()` true returns a statement that calls
  `Assume.assumeTrue(reason, false)` (a JUnit *ignore*, not a pass or a
  failure). Outside the pipeline profile, `AR_LONG_TESTS=enabled` (and
  `AR_KNOWN_ISSUES` not `disabled`) is what lets a `knownIssue` method run.
- Under the pipeline profile `TestUtils.getTestDepth()` returns
  `Integer.MAX_VALUE`, so `@TestDepth(1)`/`@TestDepth(2)` do **not** remove these
  methods in CI — only the `knownIssue` flag does. `@TestDepth` would only skip
  under the default profile when the depth exceeds 9.
- `studio/compose` runs in the media lanes: `test-media` (native CPU,
  GitHub-hosted `ubuntu-latest`, one unsharded run per module), `test-media-mac`
  (Metal, macOS, sharded into two `AR_TEST_GROUP`s), `test-media-cl` (OpenCL,
  ROCm Linux) and `test-media-cuda` (CUDA, NVIDIA Linux), the last two sharded
  into five `AR_TEST_GROUP`s each. All set `AR_TEST_PROFILE=pipeline`, so none
  runs the three methods today. In a sharded lane a method runs in exactly one
  group, so "the method's lane result" means the surefire report of the group it
  falls into.
- **`test-timeout-check` does not run the `knownIssue` tests.** Although
  `.github/CI_ARCHITECTURE.md` describes a step that runs
  `@TestProperties(knownIssue = true)` tests, the actual job in
  `analysis.yaml` has a single `Check Test Timeouts` step that runs only
  `CodePolicyEnforcementTest#enforceTestTimeouts` (the annotation-level check
  that every `@Test` carries a timeout). So there is no lane anywhere that
  executes these three methods. Removing a marker therefore moves a method from
  "runs nowhere" straight into the media lanes.

The net consequence for this task: **removing a `knownIssue` marker makes the
method a required part of `test-media` and the accelerator media lanes.** That
is the bar it must clear — not merely "passes once on a developer box".

## The Linux CI runners

| Lane | Runner class | Driver | Memory settings | Linux? |
|---|---|---|---|---|
| `test-media` | GitHub-hosted `ubuntu-latest` (**4 vCPU, 16 GB RAM**, per the job's own comment in `analysis.yaml`) | `AR_HARDWARE_DRIVER=native` | `AR_HARDWARE_MEMORY_SCALE=7`, `AR_HARDWARE_NATIVE_DIRECT_BUFFERS=disabled`, job env `_JAVA_OPTIONS=-XX:MaxDirectMemorySize=16g` | yes |
| `test-media-cl` | self-hosted `ar-ci-cl` (AMD/ROCm host) | `native,cl`, `AR_HARDWARE_PRECISION=FP32` | `AR_HARDWARE_MEMORY_SCALE=7`, `_JAVA_OPTIONS=-XX:MaxDirectMemorySize=8g`; five groups | yes |
| `test-media-cuda` | self-hosted `ar-ci-cuda` (NVIDIA DGX Spark) | `native,cuda`, `AR_HARDWARE_PRECISION=FP32` | `AR_HARDWARE_MEMORY_SCALE=7`, `_JAVA_OPTIONS=-XX:MaxDirectMemorySize=8g`; five groups | yes |
| `test-media-mac` | self-hosted macOS `ar-ci` | `*` (Metal preferred) | `AR_HARDWARE_MEMORY_SCALE=7`; two groups | no (macOS) |

The hosted `ubuntu-latest` class is the weakest and the most constrained: 4
vCPU and 16 GB, shared with the rest of the `test-media` suite, and the one for
which the repository records a measured whole-job memory figure. The comment on
the `test-media` job in `analysis.yaml` says that, run with exactly the lane's
commands and flags, **peak memory in use was about 12 GB, reached in
`studio/compose`** (no other module passed 5.3 GB), and the job took 36
minutes. `studio/compose` — the module these methods live in — is therefore
already the lane's memory high-water mark, with about 4 GB of headroom on the
box. The two accelerator Linux lanes have more memory and GPU compute. macOS is
not a Linux runner and is out of scope for the threshold, though a removed
marker will run there too and must not regress it.

## Proposed definition of "feasible"

A single `AggressiveFineTuningTest` method is **feasible** when, run **alone in
a fresh JVM** with the `test-media` lane's settings (`AR_HARDWARE_DRIVER=native`,
`AR_HARDWARE_MEMORY_SCALE=7`, `AR_HARDWARE_NATIVE_DIRECT_BUFFERS=disabled`,
`-XX:MaxDirectMemorySize=16g`) on the reference runner class
**GitHub-hosted `ubuntu-latest` (4 vCPU, 16 GB RAM)**, it satisfies both:

- **Wall time ≤ 300 s (5 minutes).**
- **Peak resident set size ≤ 8 GB.**

Reasons:

- **The 5-minute wall-clock budget is the author's own already-declared
  intent.** All three methods carry `@Test(timeout = 5 * 60000)`. Fixing the
  budget equal to the existing per-method timeout keeps the threshold
  consistent with the contract already in the source, stays well under the
  test runner's 40-minute cap, and keeps any single method a small fraction of
  a media lane's total wall time. A method that needs more than its own
  declared timeout is, by its own definition, not passing.
- **The 8 GB peak-RSS budget is half of the 16 GB runner.** Peak RSS (not JVM
  heap) is the right quantity because `PackedCollection` memory is native /
  off-heap: the JVM heap figures the test already logs (`heapUsedMb`,
  `heapMaxMb`) understate true footprint. The standalone figure is a necessary
  condition, not a sufficient one: a removed marker's method runs in the same
  `studio/compose` test JVM as the rest of that module's suite, which the lane's
  own record puts at a ~12 GB peak on this 16 GB box. Whether a method that
  peaks at up to 8 GB alone still fits inside that run depends on how much of
  its memory is released before or reused by the other compose tests, which a
  standalone figure cannot show. The branch's CI run on `test-media` is what
  settles coexistence (see "How each method is measured"); the 8 GB bar only
  screens out a method that could not fit even with the rest of the module
  released. See open question Q3 on whether 8 GB is the right figure.
- **The reference class is deliberately the weakest Linux lane.** A method that
  is feasible on 4 vCPU / 16 GB native is expected to be feasible on the
  accelerator Linux fleets, which have more memory and a GPU — though their
  `MaxDirectMemorySize` is 8 g rather than 16 g and their backends differ, so
  this is confirmed from their CI groups rather than assumed (below).

A removed marker must additionally not break the accelerator Linux lanes
(`test-media-cl`, `test-media-cuda`) or the macOS lane; those are confirmed from
the branch's CI test run (below), not from the reference-class figure, because
a GPU backend's time and memory profile differs.

## How each method is measured on the Linux runners

Each method is measured **individually — one test method per run, never the
whole class or module** — in a fresh JVM (cold start, so no run reuses kernels
compiled by another), as `docs/internals/training-compile-performance.md`
prescribes. Two measurement surfaces are used, each for what it can prove:

1. **Per-method wall time and peak memory: a dedicated single-method shell
   job.** Run exactly one method through Maven surefire single-method selection,
   for example:

   ```bash
   _JAVA_OPTIONS=-XX:MaxDirectMemorySize=16g \
   /usr/bin/time -v mvn test -Dcheckstyle.skip=true -pl studio/compose \
     -Dtest=AggressiveFineTuningTest#testProfiledFineTuning \
     -DAR_HARDWARE_DRIVER=native \
     -DAR_HARDWARE_MEMORY_SCALE=7 \
     -DAR_HARDWARE_NATIVE_DIRECT_BUFFERS=disabled \
     -DAR_LONG_TESTS=enabled
   ```

   The memory flags mirror the `test-media` lane, so the figure is taken under
   the memory regime the method will actually run in. The lane's
   `AR_TEST_PROFILE=pipeline` is deliberately **not** set, because it would skip
   the `knownIssue` method; `AR_LONG_TESTS=enabled` is what lets it run.

   The command above assumes the native hardware libraries are already
   discoverable, which is true when the system auto-detects them (the project's
   guidance is not to set `AR_HARDWARE_LIBS` by hand, since auto-detection picks
   a writable directory). On a clean hosted runner that has none, the figure is
   only valid once the same native-library inputs the `test-media` lane provides
   are in place: the lane builds the libraries and exports `LD_LIBRARY_PATH` and
   `-DAR_HARDWARE_LIBS` pointing at them (see the `test-media` job in
   `analysis.yaml`). A measurement taken before those libraries exist either
   fails before the test runs or exercises a different backend, so it cannot
   support the threshold.

   This command is for an operator or a dedicated CI step on the reference
   class. An agent session cannot run it: the `block-mvn-test-direct.sh` hook
   refuses `mvn test` from Bash, and an agent's route to a test run is the MCP
   test runner, which does not report peak RSS.

   - **Peak memory is captured from `/usr/bin/time -v`'s "Maximum resident set
     size"** — JVM heap *plus* native/off-heap `PackedCollection` memory —
     which is the figure the threshold is stated in. On Linux that value for a
     process tree is the largest single process in it, not their sum; here that
     is the forked surefire JVM running the test, which is the process the
     budget is about.
     In a container without `/usr/bin/time`, the same single-process figure
     is the surefire JVM's `VmHWM` ("peak resident set size") in
     `/proc/<pid>/status`, read just before that JVM exits. The cgroup
     counter (`memory.peak`, or `memory.max_usage_in_bytes` on cgroup v1) is
     **not** the same quantity: it is the peak charge for every process in the
     cgroup (the Maven JVM and the forked surefire JVM together) plus page
     cache, so it overstates the method's own footprint. It may be recorded
     as an upper bound — a method whose cgroup peak is within 8 GB is
     within budget — but a method over budget by the cgroup figure
     alone must be re-measured by max RSS or `VmHWM` before its marker is kept
     on that basis.
   - **Wall time** is `/usr/bin/time -v`'s "Elapsed (wall clock) time" and is
     cross-checked against the surefire per-method timing.
   - The selection is a single `Class#method`, which is within the bounded-run
     limits; this is a measurement, not the CI suite. To run under the live CI
     constraints each measurement must be collected on the **named reference
     runner class** (`ubuntu-latest`, 4 vCPU / 16 GB) — see Risk R1 for how to
     obtain that class — and the median of three repetitions is recorded, not a
     single sample.

   The MCP test runner (`start_test_run` with a single `test_methods` entry)
   may be used for fast iteration and for isolating pass/fail and per-method
   wall time on a Linux node, but it is a convenience for the loop, not the
   source of the peak-memory figure.

2. **CI-lane confirmation: the branch's test run.** Once a method's marker is
   removed, it runs in `test-media` (native, `ubuntu-latest`) and in
   `test-media-cl` / `test-media-cuda` / `test-media-mac`. Its per-method wall
   time appears in each lane's surefire report, and a green lane is proof it
   fits within that lane's real memory envelope alongside the rest of the suite.
   Per-method peak RSS is **not** isolable from a whole-suite lane, so peak
   memory always comes from surface (1); the CI lane proves the method coexists
   with the suite without OOM or timeout. This is how the accelerator Linux
   lanes and macOS are confirmed, since an agent cannot invoke those fleets
   directly.

So: **peak memory** is always the single-method `/usr/bin/time -v` max RSS (or
surefire JVM `VmHWM`) on the reference class, with a cgroup peak usable only as
an upper bound; **wall time** is the single-method figure
confirmed by the CI lane's surefire timing; **coexistence with the suite** is
the CI test run going green on every media lane.

## Decision rule, per method

Applied independently to each of the three methods, using the measured median
wall time and peak RSS on the reference class and the branch CI test run:

- **Both within budget (≤ 300 s, ≤ 8 GB) and the method passes in every media
  lane it then runs in → remove its `@TestProperties(knownIssue = true)`**
  (leaving `@Test(timeout = ...)` and `@TestDepth(...)` as they are). Record the
  measured figures in the method javadoc as the evidence for the removal.
- **Either budget exceeded, or the method fails in a lane → keep the marker**
  and add to the method javadoc: the measured wall time and peak RSS, the runner
  class, and the specific reason it exceeds (e.g. "training at embed=1024,
  depth=16 dominates; wall X s > 300 s budget"). This is a
  data-backed justification of an existing exclusion, not a new skip.
  A lane failure only counts as a feasibility result when it is a genuine
  time/memory excess, not a test-construction defect (an unwritable output path,
  a missing native library, a model built in an unsupported configuration). Such
  a defect is an implementation blocker to fix before the decision is made — it
  must never be read as infeasibility and used to keep the marker.

Hard constraints on the implementation, enforced by `test-integrity-check` and
restated here so the decision rule cannot be satisfied the wrong way:

- **No new skip markers.** Not `knownIssue` added to a method that lacks it, not
  `excludeProfiles`, not `highMemory`, not an `Assume.*` guard, not an
  environment-keyed early `return`. The only permitted marker change is
  *removal*.
- **No weakening to force a pass.** Dimensions (embed, depth, heads, latentLen,
  epochs, sample counts), tolerances, assertions, `@Test(timeout = ...)` and
  `@TestDepth` are all left exactly as they are. If a method does not fit the
  budget, it keeps its marker with a reason — it is never shrunk, loosened or
  time-inflated to fit.
- A missing CI resource is reported, never gated into a skip.

## Where the threshold is recorded

In the **`AggressiveFineTuningTest` class javadoc** (per the task's "Done
when"). The class javadoc gains a short "Feasibility threshold" paragraph
stating the definition above — ≤ 300 s wall time and ≤ 8 GB peak RSS on
GitHub-hosted `ubuntu-latest` (4 vCPU, 16 GB), measured one method per fresh
JVM under the `test-media` lane's driver and memory settings — and noting that each method either meets
it (no marker) or documents in its own javadoc why it does not. Each method that
keeps a marker records its own measured figures in its own javadoc. The threshold
lives in the test source, not in a plan document, so it persists after this plan
is swept.

## Commit breakdown

The harness lands this branch as a single commit; the phases below are the
logical structure of the work, not separate commits.

1. **This plan.** `docs/plans/PLAN-20261210-fine-tuning-feasibility.md` (the
   present document) — the deliverable of the planning task. No test change.
2. **Measure.** Collect the median wall time and peak RSS for each of the three
   methods on the reference runner class, one method per fresh JVM, by the
   methodology above. No source change; the figures feed phases 3–4. (Recorded
   in a branch memory, not in a committed file, until they land in javadoc.)
3. **Record the threshold.** Add the "Feasibility threshold" paragraph to the
   `AggressiveFineTuningTest` class javadoc.
4. **Resolve each marker.** For each method, apply the decision rule: remove the
   `knownIssue` marker and cite the measured figures in the method javadoc, or
   keep the marker and document the measured figures and the reason it exceeds
   the budget. Run the affected method(s) narrowly to confirm green, then run
   the build validator (`checkstyle`, `code_policy`, `test_timeouts`,
   `duplicate_code`) clean. The branch's CI test run confirms the
   marker-removed methods across every media lane.

Phases 2–4 belong to the implementation task (`57251aa6`); this planning task
produces phase 1 only.

## Risks and open questions

**R1 — The agent's measurement node is not the reference runner class.** The
FlowTree Linux node is aarch64 Docker; the reference class (`ubuntu-latest`) is
x86-64. A peak-RSS or wall-time figure from the agent node is a proxy, not the
authoritative reference-class number. *Recommended answer:* treat the
single-method shell run on the agent node as the fast iteration loop, and take
the **authoritative** reference-class figures from a run on `ubuntu-latest` — a
short single-method measurement collected during the branch's own CI test run
(the method, once its marker is removed, runs on exactly that class in
`test-media`), with per-method wall time read from the `test-media` surefire
report and peak RSS from a one-off single-method `/usr/bin/time -v` step if an
operator can add one on that class. If no x86 reference figure can be obtained
for a borderline method, keep its marker and record the proxy figure plus the
architecture caveat rather than removing a marker on an unverified number.

Note the ordering this implies: the `test-media` surefire figure exists only
after the marker has been removed on the branch, so for a method without an
operator-run reference measurement the removal is a trial — made on the branch,
read back from that run, and restored (with the measured figures recorded in
the javadoc) if the run shows the method over budget or failing. Restoring a
marker the branch itself removed is not a new skip, but the implementer should
say so in the PR description so the integrity checks' readers see why.

**R2 — `testAggressiveFineTuning` at production scale may genuinely exceed the
budget.** It is the one configuration the re-baseline did not measure (embed=1024,
depth=16, a model built with cross-attention (condTokenDim=768), plus a
10-step `DiffusionSampler` inference and WAV write), and the re-baseline warned run time may dominate
there. *Recommended answer:* measure it, and if it exceeds either budget, **keep
its marker with the measured wall time and peak RSS and a one-line reason** in
the javadoc. That is a successful outcome of this task, not a failure: the task
asks for the marker to be *removed or justified with data*, and a documented,
measured exclusion is the justification. Do not shrink the model to make it fit.

**R3 — A removed marker passes the reference class but regresses an accelerator
Linux lane or macOS.** The GPU backends have different time/memory profiles and
their own memory scale. *Recommended answer:* a marker is only removed once the
branch's CI test run is green on **every** media lane the method then runs in
(`test-media`, `test-media-cl`, `test-media-cuda`, `test-media-mac`). If a
method passes native but fails a GPU lane, that is a real defect in the method
or the backend path for that configuration — investigate and fix it, or (if out
of scope) keep the marker with the lane-specific evidence and file a follow-up
task; never gate the failing lane into a skip.

**R4 — `test-integrity-check` false positives on a marker-only change.** A diff
that only removes `knownIssue` from existing tests and touches no production
code can trip `agent-commit-validation` (test-only change set) and the
deception audit's test-only-commit finding, even though removing a skip
*strengthens* the suite — this is recorded in prior known-issue-triage memories.
*Recommended answer:* expect it, and resolve it through the override a human
controls — the `override_integrity_checks` input of a manually dispatched
(`workflow_dispatch`) `analysis.yaml` run, which `agent-commit-validation`
honours for its test-only exit — exactly as the prior
known-issue triage did; do not add an unrelated production edit to dodge the
check, and do not weaken anything. Note in the PR description that the change is
a marker removal plus javadoc and is a net strengthening.

**R5 — `CI_ARCHITECTURE.md` claims `test-timeout-check` runs the `knownIssue`
tests; it does not.** This is a documentation drift, not a blocker for this
task, but it means there is no existing CI step that would have caught these
three methods hanging. *Recommended answer:* out of scope for this task's code
change (the file is CI documentation under `.github/`). The follow-up to
correct `CI_ARCHITECTURE.md`'s `test-timeout-check` section so it matches the
actual single-step job is filed as tracker task
`741ae4f4-104a-4b37-992c-018be2267d5e`. Whether `test-timeout-check` *should*
run the `knownIssue` tests as documented is a larger decision for the owner and
is left open there.

## Open questions found in review

These came out of checking the plan against the test source and the CI
workflow. They do not change what the plan proposes; they are for the person
deciding whether it goes ahead.

**Q1 — A green lane proves less than it looks for the two pipeline methods,
which still pass on completion.** `testAggressiveFineTuning` now asserts that
training produced finite losses and that its adapter and WAV outputs were
written, and `testProfiledFineTuning` asserts that training produced finite
losses (it saves no adapters and writes no WAV output, so it has no such
outputs to assert on); but neither asserts on the trained result
itself, so they still pass whenever they finish without throwing.
`testCompilationScaling` has gained the failure signal this question originally
raised against it: it records every configuration's failure (including a
configuration whose cold or warm step was not measured) and asserts at the end
that none failed, so it no longer passes when its configurations throw. The
asserting per-configuration equivalents still exist: the `testScalingLockstep*`
methods measure the same six configurations one per method, each asserting the
cold and warm steps were measured — but they are `excludeProfiles = PIPELINE`
and do not run in CI. The owner should still decide, for the two pipeline
methods, whether to accept that their "passes in every lane" means "completes
without an uncaught exception, with finite losses and outputs written", or to
add assertions on the trained result (a further strengthening the plan does not
currently scope).

**Q2 — the method's output path must be writable on the runners (resolved).**
`testAggressiveFineTuning` and the other output-writing methods previously
called `Files.createDirectories` on the absolute container path
`/workspace/project/generated_audio`, which is not writable by the unprivileged
runner user on GitHub-hosted `ubuntu-latest` nor under the read-only system
volume root on the macOS runner, so the method could have failed at its first
line regardless of its time and memory. The implementation now writes under the
module-relative `results/generated_audio`, which is writable on every runner, so
this is no longer a path portability risk and a lane failure cannot be a
path-construction artifact misread as infeasibility.

**Q3 — Is 8 GB the right peak-RSS bar?** The lane's recorded peak is already
~12 GB of 16 GB in `studio/compose`, the module these methods join, leaving
about 4 GB of headroom on the box. A method that alone peaks near 8 GB may well
push the compose run over the edge if its memory is not released before other
compose tests allocate. The plan relies on the `test-media` CI run to catch
that; an owner preferring a standalone screen that guarantees coexistence would
set the bar nearer the ~4 GB headroom instead. This is a judgment call; the
plan keeps 8 GB.

**Q4 — The production configuration's cross-attention is built but not fed.**
`testAggressiveFineTuning` creates the model with `condTokenDim=768`, but the
training dataset supplies only global conditioning (`setExtraArguments` with a
`(1, globalCondDim)` collection) and the sampler is called with a `null`
cross-attention input. So the method does not exercise cross-attention
conditioning with data, and whether the model runs at all with that input
absent is unverified. A pass therefore says nothing about conditioned
fine-tuning at production scale, and a failure here may be a test-construction
issue rather than a feasibility result. The measurement should distinguish
the two before a marker is kept "with data".

## Estimated complexity

**Low-to-medium.** The source change is small (marker removals and javadoc), but
it is gated on measurement that must be obtained on the correct runner class,
and on a CI test run across four media lanes. The judgment is in R2 (is the
production-scale method's excess legitimate?) and R1 (is the number from the
right class?), not in the edit.
