# Hardware Test Lanes

The CPU, Metal, OpenCL and CUDA test lanes and the jobs that run on each. Part
of the CI reference indexed by [`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## Lanes: CPU (linux), GPU (macOS), CL (linux/ROCm) and CUDA (linux/NVIDIA)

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

## What the `test-cl` and `test-media-cl` jobs cover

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
`analysis` job does" in [analysis-jobs.md](analysis-jobs.md)), and therefore in `auto-resolve`'s failure routing and
Surefire allowlist. A new accelerator lane joins the same way: `analysis.needs`,
`all-checks` (needs + env + `check_job` + summary line), `auto-resolve.needs`,
the `Check for incomplete test execution` step, and a Surefire upload the
allowlist keeps — `tools/tests/test_auto_resolve_test_job_coverage.py` fails
until all of them are in place.

## What the `test-cuda` and `test-media-cuda` jobs cover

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
