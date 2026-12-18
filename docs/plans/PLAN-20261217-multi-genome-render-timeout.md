---
status: in-progress
created: 2026-12-17
closed:
tracker: [fcaf8950-1018-4bb0-ac8d-19115c0f2bb2]
---

# Diagnose and fix the intermittent multi-genome pattern render timeout

Plans tracker task **fcaf8950-1018-4bb0-ac8d-19115c0f2bb2**: *"Flaky GPU-media-lane
timeout: AudioSceneMultiGenomeTest#multiGenomePatternRender (600s)"*. Release: the one under development (see the root `pom.xml` version).

## Motivation

`AudioSceneMultiGenomeTest#multiGenomePatternRender` (`studio/compose`) sometimes fails
with `TestTimedOutException` after 600 000 ms. The tracker task calls it a GPU-media-lane
flake (`test-media-mac`, `test-media-cl` and `test-media-cuda` all run the test) without
naming the lane PR #747 failed on, and every timeout recorded with a stack (see "Prior
work") is from `test-media-cuda`. Step 1 establishes which lanes
actually time out. At the timeout the test thread is parked in
`LockSupport.park`. The failure first appeared on an unrelated branch (PR #747), and that
branch was shown not to cause it. So this is a pre-existing flake on master. It turns
unrelated pull requests red and wears down trust in the media lanes, which are the only
CI coverage for real-library pattern rendering. The test is also the only automated check
on Java-heap retention across many genome evaluations on the per-note render path.

The task asks for two things. First, decide whether the 600 s is a **hang** (a wait that
is never signalled) or a **borderline slowdown** (a render that is correct but too slow
for the budget). Second, fix the cause in production code.

## Prior work on the same failure

This task is not the first to look at this timeout. Two other tracker tasks reported it,
and a completed plan and several master commits have since worked on the render path it
runs. The approach below must start from this, not from the PR #747 failure alone.

- **"Master-blocking: AudioSceneMultiGenomeTest#multiGenomePatternRender times out on
  CUDA media (batched percussion dispatch)"** (closed 2026-12-15). It recorded the stack
  at the 600 s mark on `test-media-cuda` (master run of 2026-12-10). The JUnit thread was
  waiting in `LatchSemaphore.waitFor` under `CudaSemaphore.waitFor` and
  `AcceleratedComputationEvaluable.evaluate`, called from
  `PatternFeatures.accumulateBatchedOutput` in
  `BatchedPatternLayerRenderer.dispatchWindowPercussion`, under
  `PatternLayerManager.sumInternal` and `AudioSceneMultiGenomeTest.multiGenomePatternRender`.
  The note said the kernel was still running, not wedged. That is the
  `java.util.concurrent` park this task describes, and it locates the wait in the
  **batched** dispatch (see fact 2 below).
- **"AudioSceneMultiGenomeTest#multiGenomePatternRender intermittently times out at 600 s
  on the CUDA media lane"** (declined 2026-12-11), an earlier duplicate report.
- **[PLAN-20261211-batched-fir-dispatch.md](PLAN-20261211-batched-fir-dispatch.md)**
  (`status: completed`, merged as PR #1293). Its diagnosis was that the batched SSS
  dispatch re-evaluated its upstream chain once per FIR tap, and that across 100 genomes
  this melodic cost, not percussion, dominates the render time. It materialized the FIR
  inputs once per tick. After that change it recorded `multiGenomePatternRender` passing
  on an Apple host (default GPU backend) with all 100 genomes in **94.7 s** against the
  600 s limit. That is one host and one run. It is not CI evidence for the CUDA or CL
  lanes.
- **Later master commits on the same path**, all on this branch's base:
  "Chain pattern-render additions instead of waiting for each one" (2026-12-11);
  "Release compiled pattern renderers when each genome's evaluation ends" and "Bring
  per-genome device memory and time back below 0.77" (2026-12-06); and "Cut batched
  pattern render cost: bounded FIR taps, row-tracked clears" (2026-12-17, PR #1378). The
  last one names this test's CUDA media timeout as one of its two motivations. It adds
  `BatchedSourceRows` so that each dispatch zeroes only the source rows it wrote, and it
  bounds the `MultiOrderFilter` tap index.

So "master no longer fails" (open question 1) is the most likely outcome of step 1, not
an edge case. The commit from 2026-12-17 landed the same day this plan was written, so
master's CI history with it in place is still short or empty.

## What the code shows

These facts come from reading the code as it is on master. They narrow the hypotheses
the task lists.

1. **The test does not use the render-ahead thread.** `multiGenomePatternRender` builds
   `PatternSystemManager.sum(ctx, channel, () -> frame, BUFFER_SIZE)` and runs it
   synchronously on the JUnit thread. It does this for each of `NUM_GENOMES = 100`
   genomes and for each of `BUFFERS_PER_GENOME = RENDER_SECONDS * SAMPLE_RATE / 1024`
   buffers per genome, which is about 172 buffers at 4 s and 44.1 kHz. That makes about
   17 000 `sum` calls. Nothing in the test or in `AudioSceneTestBase.findWorkingGenomeSeed`
   starts `PatternRenderStream`, the render-ahead producer. The render-ahead race that the
   task names as prior art therefore cannot be the mechanism here. That race was closed by
   `PatternLayerManager.renderLock` and by the later "stop render-ahead before teardown"
   and `PatternRenderStream.awaitSlot` fixes.
2. **`renderLock` cannot produce this stack.** `PatternLayerManager.renderLock` is a plain
   Java monitor (`synchronized`). A thread waiting on a monitor is `BLOCKED`. It is not
   parked in `LockSupport.park`. A parked thread is waiting in `java.util.concurrent`: a
   latch, a semaphore, a `Future`, or a lock. `PatternFeatures.render` dispatches on
   `PatternLayerManager.enableBatched` (`AR_PATTERN_BATCHED`, on by default) to
   `BatchedPatternLayerRenderer.render`. The legacy per-note path, `renderPerNote`, is
   used only when the flag is off and for notes the batched path falls back on. The one
   recorded stack (see "Prior work") shows device completion inside the batched dispatch
   (`LatchSemaphore.waitFor` under `PatternFeatures.accumulateBatchedOutput`). Each new
   failure's stack must still be read; one recorded stack does not settle the mechanism.
3. **A thread dump at the timeout does not tell a hang from a slowdown.** A loop that is
   GPU-bound spends most of its time waiting for device completion. A `TestTimedOutException`
   taken at any moment of a slow run therefore usually shows the same parked frame. What
   decides it is the **per-genome time series**, which the test already logs as
   `Genome g (...): ... time=<ms>`:
   - flat times followed by one genome that never finishes means a hang;
   - times that rise steadily across genomes means a slowdown that grows with genome count;
   - flat times whose total is close to 600 s means a steady cost that is merely borderline.
4. **The PR #747 failure predates many fixes on this exact path.** PR #747 failed around
   2026-10-25. After that, master received "Reduce redundant per-repetition work in
   PatternLayerManager.sum" (2026-10-26), which moved per-repetition work out of
   `PatternLayerManager.sumInternal`, and "Answer next-note lookups from a per-render onset
   snapshot" (2026-11-05, `PatternLayerManager.nextNotePositions`), which removed a
   CPU-bound cost from every `sum` call. The batched-dispatch fixes listed under "Prior
   work" followed in December. The budget is about 35 ms per buffer (600 s / 17 000 calls,
   including scene setup and the test's own pauses, see fact 6). All of these fixes cut
   that per-buffer cost, so the flake may already be gone or rarer on current master. The
   first step measures this. It does not assume it.
5. **The test builds a new render operation on every buffer.** It calls `patterns.sum(...)`
   inside the buffer loop, so every buffer builds a new `OperationList` (with
   `updateDestination` and a generation guard). That is the test's own structure and it is
   not a production defect. It does put orchestration cost on every buffer, and that cost
   counts against the budget.
6. **The test spends part of its budget on purpose.** Before the genome loop it sleeps
   `INITIAL_PAUSE_MS` (5 s). Inside the loop it calls `System.gc()` after every genome and
   sleeps `JMX_PAUSE_MS` (3 s) at genomes 20, 40, 60 and 80. It also first runs
   `findWorkingGenomeSeed` (up to `MAX_GENOME_ATTEMPTS` = 20 seeds) and builds the scene
   twice. The sleeps are fixed at 17 s. The 100 full GCs depend on the heap size and
   should be measured in step 2 rather than estimated. The 0.77 task review
   (`docs/plans/0.77/TASK_REVIEW.md`) already lists a proposal to gate these pauses and
   GCs on monitoring, waiting on owner approval because it edits test timing.

## Scope

In scope:

1. **Establish the current failure rate and timing** of `multiGenomePatternRender` on
   master's GPU media lanes since the fixes listed under "Prior work" and in fact 4. Use the
   surefire reports or logs of recent `analysis.yaml` runs, and record the test's wall time
   per lane.
2. **Reproduce and classify** on a macOS/Metal host with the curated sample library. Run
   the single method several times and collect the per-genome time series. Take an `ar-jmx`
   thread dump during a slow or stalled genome. Capture an `OperationProfile` of a profiled
   reproduction and read it with `ar-profile-analyzer`.
3. **Fix the cause in production code**, in the branch the diagnosis selects (see
   Approach, step 3).
4. **Add a regression test**, as a new test method, that fails if the diagnosed defect
   returns.
5. **Correct the tracker task's description** if the diagnosis confirms that the
   render-ahead/`renderLock` hypothesis does not apply (facts 1 and 2), so later readers
   are not misled. Planning already appended a "Correction from planning" paragraph to
   the task saying so; what remains is to replace its hypothesis with the confirmed
   diagnosis and to name the batched-dispatch prior work, which that paragraph omits.

Out of scope:

- Raising the test's `timeout`, reducing `NUM_GENOMES`, `RENDER_SECONDS` or
  `BUFFERS_PER_GENOME`, raising its `@TestDepth`, or adding an assumption or skip guard.
  All of these weaken an existing test and are forbidden.
- Changes to `.github/workflows/analysis.yaml`, such as lane sharding or per-lane
  timeouts. Those are under the CI-file lock.
- The sibling `multiGenomeFullRunner` and the `GenerateAudioFileTest` timing margin,
  except where the same root cause clearly covers them. Otherwise they become follow-up
  tasks.
- The Metal command-buffer leak in the native library. If the evidence leads there, it
  becomes its own task.

## Approach

**Files involved**

- `studio/compose/src/test/java/org/almostrealism/studio/pattern/test/AudioSceneMultiGenomeTest.java`:
  the test. Its existing methods are not edited. A new regression method may be added.
- `studio/compose/src/test/java/org/almostrealism/studio/pattern/test/AudioSceneTestBase.java`:
  scene construction, `requireSampleLibrary`, `applyGenome`, `findWorkingGenomeSeed`.
- `studio/music/src/main/java/org/almostrealism/music/pattern/PatternSystemManager.java`:
  `sum`, `init`, the generation guard, and genome refresh.
- `studio/music/src/main/java/org/almostrealism/music/pattern/PatternLayerManager.java`:
  `sum`, `sumInternal`, the cache epoch (`currentCacheEpoch`), note-cache clearing and
  eviction, `nextNotePositions`, `enableBatched`.
- `studio/music/src/main/java/org/almostrealism/music/pattern/PatternFeatures.java`:
  `render` (the batched/per-note switch), `renderPerNote`, and
  `accumulateBatchedOutput`, where the recorded stack waits.
- `studio/music/src/main/java/org/almostrealism/music/pattern/BatchedPatternLayerRenderer.java`:
  the default render path (`render`, `dispatchWindowPercussion`) and its per-epoch
  gather cache.
- `engine/audio/src/main/java/org/almostrealism/audio/BatchedPatternRenderer.java` and
  `engine/audio/src/main/java/org/almostrealism/audio/BatchedSourceRows.java`: the
  batched SSS and percussion kernels and their source buffers. Note that a change here
  lands in `engine/audio`, not `studio/`.
- `studio/music/src/main/java/org/almostrealism/music/pattern/NoteAudioCache.java`:
  cache growth and release (`evictBefore`, `clear`) across genomes.
- `base/hardware` semaphore and completion classes, only if the parked frame points there.

**Step 1: CI evidence on master.** List the `analysis.yaml` runs on master for the three
GPU media lanes, in two windows. The first runs from 2026-11-05 up to the "bounded FIR
taps" commit (PR #1378, merged 2026-12-17) and shows the history. The second runs from
that merge onward and is the one that decides whether the flake is still present. If the
second window has too few runs, wait for more, or ask the owner for a test run, before
reproducing anything. For each run, first confirm that the test **executed** rather than
skipped. The surefire artifacts are `surefire-media-mac-group-*`,
`surefire-media-cl-group-*` and `surefire-media-cuda-group-*`. The test sits in one
group per lane. A `<skipped>` element or a missing testcase means it did not run there.
A testcase that surefire reports as passed is not enough either. When
`findWorkingGenomeSeed` returns a negative seed, `multiGenomePatternRender` logs
"No working genome found - skipping test" and returns. Surefire reports that as a pass
with a short wall time, and no genome is rendered. A run counts as executed only if its
log has the `=== Multi-Genome Pattern Render ===` line and, for a pass, 100
`Genome g (seed=...): ... time=<ms>` lines followed by `=== All 100 genomes evaluated ===`.
A "pass" without them is an early return. Record it as such, and never count it toward
"passed with a wide margin". For each run that executed the test, record its wall time and pass, fail or timeout status. Use
the run artifacts and job logs through the ar-manager `github_*` tools. The test logs a per-genome `time=` line, so a passing
log also gives the time series and the margin to 600 s. Store the table as a branch
memory. If no run has timed out and every run finishes with a wide margin (for example
under 50 % of the budget), report that the flake is resolved by the fixes. Name them,
attach the evidence, and move to step 4 only to add a guard against regression. Do not
invent a fix.

**Step 2: reproduce and classify on Metal.** On a macOS node with the curated library,
run `AudioSceneMultiGenomeTest#multiGenomePatternRender` through `ar-test-runner`
(`test_methods`, `depth: 2`, `jmx_monitoring: true`, explicit timeout) at least three times.
The driver stays unset so the default hybrid routing is used. That matches the CI lane,
which passes `AR_HARDWARE_DRIVER=*`. `AR_PATTERN_BATCHED` also stays unset, so the
batched path that CI runs is the one measured.
For each run:
- confirm from the log that the run rendered all 100 genomes (the step 1 log-line check),
  so that an early return is not counted as a passing run;
- extract the per-genome `time=` series and the heap-after-GC series. Classify the run
  using fact 3;
- if a genome runs past about 3x the median genome time, take an `ar-jmx`
  `get_thread_dump`. Record the exact parked frame and the class that owns the waited-on
  object (latch, semaphore or future), and check whether any thread is in a position to
  signal it;
- capture an `OperationProfile` over an early genome and a late genome. Compare
  per-kernel invocation counts and average times with `ar-profile-analyzer` (`find_slowest`,
  `get_timing_breakdown`). A growing average time for the same kernel means argument or
  working-buffer growth, the signature of the April multi-channel investigation. More
  invocations per buffer means note-overlap or cache-miss growth. A per-buffer wall time
  far above the summed kernel time means Java orchestration cost.

Before any fix, store the classification and its evidence as a branch memory.

**Step 3: fix according to the classification.**

- **Hang.** The thread dump names the waiter. Fix the receiver that fails to signal it,
  in the class that owns the wait. That follows the asynchronous-submission rule: a
  receiver that never completes is a broken receiver. Do not add a timeout or a
  caller-side workaround in the test or in `PatternLayerManager`. If the waiter is a
  completion latch in `base/hardware`, the fix lands there and the plan's file set
  grows. The reviewer should be told.
- **Slowdown that grows with genome count.** Find what accumulates across genomes. The
  likely suspects are `NoteAudioCache` entries not released when the arrangement epoch
  changes, the destination and working-buffer range that the profile shows growing, and
  per-genome note-context state held by `PatternLayerManager` or `PatternSystemManager`
  after `applyGenome` refreshes the patterns. Release or bound it where it is owned. Each
  genome's render time must then be independent of how many genomes came before.
- **Steady but borderline cost.** Cut per-buffer cost in production code, guided by the
  profile. That might mean less Java orchestration per `sum` call, or no repeated
  per-buffer work that is fixed for the whole genome. Stop when the test runs with a
  clear margin on the slowest GPU lane. If the only way to a margin would change the
  test itself, for example building the render operation once per genome instead of once
  per buffer, stop and raise it as an open question. That is a change to an existing test.

**Step 4: regression guard.** Add a new test method (no existing method is changed) that
fails if the diagnosed defect returns:
- for a hang: a small, focused reproduction of the missed signal with a short timeout,
  ideally at the `studio/music` level (for example in `PatternLayerManagerTest`) so it
  also runs on CPU lanes;
- for a growth-type slowdown: a test that renders the same genome before and after N
  genome switches and asserts that the later render is not materially slower, or that
  the cache and working-buffer sizes return to their baseline. Assert on the measured
  quantity, not on a wall-clock budget that varies by host.

## Success criteria

- A branch memory holds the step 1 CI table and the step 2 classification. The
  classification is backed by the per-genome time series, a thread dump, and
  `ar-profile-analyzer` output.
- The production change addresses the classified cause. A reviewer can trace it from the
  evidence to the code.
- `AudioSceneMultiGenomeTest#multiGenomePatternRender` passes in at least three
  consecutive runs on the macOS/Metal host. Each run's wall time leaves a clear margin
  under 600 s, and per-genome times show no upward trend.
- The new regression test fails on master without the fix, or on a reproduction of the
  defect, and passes with it.
- The existing tests on the changed path still pass: `PatternLayerManagerTest`,
  `PatternSystemManagerTest`, `PatternRenderTest`, `NoteAudioCacheTest`,
  `BatchedRealtimeTickTest` (and, if `engine/audio` changes, `BatchedSourceRowsTest`), and in
  `studio/compose` `AudioSceneMultiGenomeTest#multiGenomeFullRunner` and
  `AudioSceneRealTimeCorrectnessTest`.
- No existing test is weakened: no change to timeout, dimensions, depth, assertions or
  skip guards. The build validator is clean.
- CI: the GPU media lanes pass with the test included.

## Dependencies

- **`test-media-mac` runs this test.** A CI survey from 2026-10-18 saw the test skipped
  on `test-media-mac`. That no longer holds by configuration. Since "Fail, never pass,
  when a test's required resource is missing" (2026-10-18), the `test-media-mac` job
  declares `AR_RINGS_LIBRARY=/Users/Shared/Music/Samples` and verifies the library before
  any test runs. `requireSampleLibrary()` goes through
  `TestFeatures.requireResourceDirectory`, which fails rather than skips on a host that
  declares the property or has a GPU. The lane runs `studio/compose` with
  `AR_TEST_PROFILE=pipeline`, and the class carries no `@TestProperties` exclusion. So on
  current master the test executes on one of the lane's two groups, as on the CL and CUDA
  lanes (see `docs/ci/hardware-lanes.md`, "Every GPU media lane declares and verifies the
  curated library"). Step 1 still checks this against the surefire artifacts. The
  `platform: macos` label therefore points at a lane that runs the test. Whether
  that lane times out is a separate question (open question 2).
- **Hardware.** Reproduction and the profile need a GPU backend and the curated sample
  library. The test fails without the library, and CPU lanes do not run this path the way
  the GPU lanes do. Among FlowTree nodes, Metal hosts (macOS) are the ones that carry
  the library, so `docs/plans/task-20261217-230418-workstream.yaml` requires
  `platform: macos`. If the CI evidence in step 1 shows that the timeouts occur only on
  the CL or CUDA lanes and never on `test-media-mac`, a Metal host may not reproduce the
  failure. See open question 2.
- **CI history access.** Step 1 needs the artifacts or logs of recent master runs
  through the ar-manager GitHub tools.

## Open questions

1. **What if master no longer fails?** If step 1 shows no timeout since the fixes and
   a wide margin, the defect was fixed by changes already merged. Should the task close
   with that evidence plus a regression guard, or does the owner still want the remaining
   per-buffer orchestration cost reduced? Given "Prior work", this is the expected
   outcome. A cheaper order may be to run step 1 alone first, with no GPU host and no
   label. Then schedule steps 2 to 4 only if the second CI window still shows a timeout.
   Which regression guard would fit "already fixed" is also open. The fixes were
   performance fixes, not a missed signal, and step 4's growth-type guard tests a defect
   nobody has found.
2. **Lane coverage.** Every recorded timeout with a stack is from `test-media-cuda`, and
   the completed batched-FIR plan measured 94.7 s on an Apple host. A macOS node may
   therefore pass comfortably and still fail to reproduce a CUDA-only timeout. In that
   case it can classify the shared cost only by analogy. Should the implementation also
   run on a CL or CUDA host, if one carries the library? That would change the required
   label in `task-20261217-230418-workstream.yaml`.
3. **Per-buffer operation building in the test.** The test rebuilds the
   `PatternSystemManager.sum` operation on every buffer. If that orchestration turns out
   to be what makes the test borderline, building it once per genome would be the natural
   fix. That edits an existing test, though it does not weaken what the test checks. Does
   the owner accept that change, or must the margin come from production code alone?
4. **Sibling timing margins.** `GenerateAudioFileTest` has been reported at 781 s against
   a 900 s timeout. If the same cost is behind it, should it be covered here or filed as
   its own task?
5. **The test's own pauses (fact 6).** The 17 s of sleeps and the 100 forced GCs are
   test-side cost. Gating them on monitoring is already proposed in the 0.77 task review
   and needs owner approval because it edits an existing test. If step 2 shows that they
   are a material share of a borderline run, that approval, not a production change, may
   be the honest margin. The owner should decide it together with open question 3.
6. **The early return is a silent pass.** `multiGenomePatternRender`, like
   `multiGenomeFullRunner`, `AudioSceneBaselineTest` and several tests in
   `AudioSceneRealTimeCorrectnessTest` and `AudioSceneBufferConsolidationTest`, returns with only a log line when
   `findWorkingGenomeSeed` finds no seed. CI reports that as a pass. This is the
   failure-to-skip shape described in `docs/internals/test-skip-gating-prevention.md`, and
   it can hide a regression that makes every seed render silent. Newer tests such as
   `AudioScenePdslCutoverTest` and `RenderAheadLifecycleTest` assert `seed >= 0` instead.
   Changing the older tests to assert would edit existing tests. It makes them stricter,
   not weaker, but it is outside this plan's scope and is the owner's decision. Until
   then, step 1 and step 2 must check the log lines described in step 1, so that a run
   which returned early is never counted as a pass.

## Estimated complexity

Medium. The likely code change is small. Most of the effort is evidence: CI history, a
repeated reproduction on a GPU host with the library, thread dumps and profile analysis.
The outcome could range from "already fixed, add a guard" to a fix in `base/hardware`
completion signalling, so the reviewer should expect the file set to be settled by the
diagnosis.

## Implementation outcome

**Step 1 (CI evidence).** In the master push runs from 2026-12-15 to 2026-12-18,
`test-media-cuda (1)` executed the test 10 times and timed out every time, at genome 79 to
81. Its per-genome time was a flat 7 to 8 s. `test-media-cl (1)` passed every run in 192 to
204 s, and `test-media-mac (1)` passed every run it executed in 65 to 76 s. No run returned
early. The CUDA time did not change when PR #1378 landed. So open question 1 is answered:
master still fails, but only on CUDA, and deterministically, not as a flake. Open question
2 is answered too: a Metal host cannot reproduce the timeout.

**Step 2 (classification).** The cost is steady and over budget (fact 3, third case). The
per-genome series is flat, the heap is flat, and the ar-jmx thread dump on Metal shows the
JUnit thread RUNNABLE in the batched accumulate, not waiting on a missed signal. The CUDA
timeout stack is in `BatchedSourceRows.zeroLeadingRows` →
`MemoryReplacementManager` staging → `CudaMemoryProvider.setMem` → `CU.memcpyHtoD`. Under
`native,cuda` the native and CUDA contexts do not share memory: sharing has been off since
"Do not share memory with CUDA by default", and turning it back on is tracker task
`c406152b`. So every batched kernel stages each bound buffer in a temporary on the CUDA
provider on every dispatch. A Metal breakdown of the test's loop measured about 2.3
dispatches per buffer, each with about 1.5 notes reading about 1027 frames of a 1024-frame
window. Yet every dispatch bound 64 rows × 16384 frames per source layer, about 700 times
what it read. Temporaries above `CudaMemoryProvider.maxCachedAllocation` (64 KB) are
allocated and freed on every dispatch, and the free synchronizes the device. That fixed
per-dispatch cost is why the CUDA time did not move when PR #1378 cut the clear's byte
count.

**Step 3 (fix).** `BatchedPatternLayerRenderer` now sizes each dispatch's shape close to
its work. The note buckets are {4, 16, 64, 128, 256, 512}, and `sourceBucketFor` rounds the
source length to a power of two of at least 1024 up to `SOURCE_BUCKET`, and to multiples of
it beyond that. A typical streaming dispatch now binds 4 × 2048 frames per layer (32 KB, so
128 times less), and its temporaries fit the CUDA allocation cache. The
`boundSourceFrames` and `requiredSourceFrames` counters measure the ratio.

**Step 4 (guard).** `PatternRenderTest#batchedBufferBindsSourcesSizedToTheWindow` asserts
that bound source frames are at most 16 times the frames the notes need. It fails with the
old sizing (12 582 912 bound for 49 182 needed, 256 times) and passes with the fix.
`BatchedNoteInputsLayoutTest` covers the new buckets and `sourceBucketFor`.

**Local results (Apple Silicon).**

- Metal: `multiGenomePatternRender` passed three runs in a row, at 81 to 83 s each, with
  per-genome time flat at about 0.55 s and no heap growth.
- `-DAR_HARDWARE_DRIVER=native,cl` (non-shared, staging arguments like CUDA): the steady
  per-genome time fell from about 2.9 s to about 1.95 s.

**Still open.** The CUDA lane result has to come from CI, because no FlowTree host has
CUDA and the curated library. The remaining per-dispatch cost on non-shared backends is
the synchronous source clear, the request and the accumulate, each a round trip. It goes
away when CUDA memory is shared (`c406152b`).
