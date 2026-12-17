---
status: proposed
created: 2026-12-17
closed:
tracker: [fcaf8950-1018-4bb0-ac8d-19115c0f2bb2]
---

# Diagnose and fix the intermittent multi-genome pattern render timeout

Plans tracker task **fcaf8950-1018-4bb0-ac8d-19115c0f2bb2**: *"Flaky GPU-media-lane
timeout: AudioSceneMultiGenomeTest#multiGenomePatternRender (600s)"*. Release: Common 0.79.

## Motivation

`AudioSceneMultiGenomeTest#multiGenomePatternRender` (`studio/compose`) sometimes fails
on the GPU media lanes (`test-media-mac`, `test-media-cl`, `test-media-cuda`) with
`TestTimedOutException` after 600 000 ms. At the timeout the test thread is parked in
`LockSupport.park`. The failure first appeared on an unrelated branch (PR #747), and that
branch was shown not to cause it. So this is a pre-existing flake on master. It turns
unrelated pull requests red and wears down trust in the media lanes, which are the only
CI coverage for real-library pattern rendering. The test is also the only automated check
on Java-heap retention across many genome evaluations on the per-note render path.

The task asks for two things. First, decide whether the 600 s is a **hang** (a wait that
is never signalled) or a **borderline slowdown** (a render that is correct but too slow
for the budget). Second, fix the cause in production code.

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
   latch, a semaphore, a `Future`, or a lock. On this path the likely candidate is waiting
   for device completion during note-audio evaluation (`PatternFeatures.render`, then the
   compiled note kernels). That has to be confirmed. It must not be assumed.
3. **A thread dump at the timeout does not tell a hang from a slowdown.** A loop that is
   GPU-bound spends most of its time waiting for device completion. A `TestTimedOutException`
   taken at any moment of a slow run therefore usually shows the same parked frame. What
   decides it is the **per-genome time series**, which the test already logs as
   `Genome g (...): ... time=<ms>`:
   - flat times followed by one genome that never finishes means a hang;
   - times that rise steadily across genomes means a slowdown that grows with genome count;
   - flat times whose total is close to 600 s means a steady cost that is merely borderline.
4. **The failure predates two fixes on this exact path.** PR #747 failed around 2026-10-25.
   After that, master received two changes. One moved redundant per-repetition work out of
   `PatternLayerManager.sumInternal`. The other answers next-note lookups from a per-render
   onset snapshot (`PatternLayerManager.nextNotePositions`), which removed a CPU-bound cost
   from every `sum` call. The budget is about 35 ms per buffer (600 s / 17 000 calls,
   including scene setup). Both fixes cut exactly that per-buffer cost, so the flake may
   already be gone or rarer on current master. The first step measures this. It does not
   assume it.
5. **The test builds a new render operation on every buffer.** It calls `patterns.sum(...)`
   inside the buffer loop, so every buffer builds a new `OperationList` (with
   `updateDestination` and a generation guard). That is the test's own structure and it is
   not a production defect. It does put orchestration cost on every buffer, and that cost
   counts against the budget.

## Scope

In scope:

1. **Establish the current failure rate and timing** of `multiGenomePatternRender` on
   master's GPU media lanes since the two fixes in fact 4. Use the surefire reports or logs
   of recent `analysis.yaml` runs, and record the test's wall time per lane.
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
   are not misled.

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
  `sum`, `sumInternal`, `NoteAudioCache` epoch, clearing and eviction, `nextNotePositions`.
- `studio/music/src/main/java/org/almostrealism/music/pattern/PatternFeatures.java`:
  `render` and `renderPerNote`, where note audio is evaluated and copied into the cache.
- `studio/music/.../NoteAudioCache`: cache growth and release across genomes.
- `base/hardware` semaphore and completion classes, only if the parked frame points there.

**Step 1: CI evidence on master.** List the `analysis.yaml` runs on master since
2026-11-05 for the three GPU media lanes. For each run that included the test, record
its wall time and pass, fail or timeout status. Use the run artifacts and job logs through
the ar-manager `github_*` tools. The test logs a per-genome `time=` line, so a passing
log also gives the time series and the margin to 600 s. Store the table as a branch
memory. If no run has timed out and every run finishes with a wide margin (for example
under 50 % of the budget), report that the flake is resolved by the two fixes. Name them,
attach the evidence, and move to step 4 only to add a guard against regression. Do not
invent a fix.

**Step 2: reproduce and classify on Metal.** On a macOS node with the curated library,
run `AudioSceneMultiGenomeTest#multiGenomePatternRender` through `ar-test-runner`
(`test_methods`, `depth: 2`, `jmx_monitoring: true`, explicit timeout) at least three times.
The driver stays unset so the default hybrid routing is used, as on the CI lane.
For each run:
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
  `PatternSystemManagerTest`, `PatternRenderTest`, `NoteAudioCacheTest`, and in
  `studio/compose` `AudioSceneMultiGenomeTest#multiGenomeFullRunner` and
  `AudioSceneRealTimeCorrectnessTest`.
- No existing test is weakened: no change to timeout, dimensions, depth, assertions or
  skip guards. The build validator is clean.
- CI: the GPU media lanes pass with the test included.

## Dependencies

<!-- TODO(review): confirm test-media-mac executes (not skips) this test before pinning platform: macos; see Open question 2. -->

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

1. **What if master no longer fails?** If step 1 shows no timeout since the two fixes and
   a wide margin, the defect was fixed by changes already merged. Should the task close
   with that evidence plus a regression guard, or does the owner still want the remaining
   per-buffer orchestration cost reduced?
2. **Lane coverage.** If the timeouts are concentrated on `test-media-cl` or
   `test-media-cuda`, a macOS node can classify the shared cost only by analogy. Should
   the implementation also run on a CL or CUDA host, if one carries the library? That
   would change the required label.
3. **Per-buffer operation building in the test.** The test rebuilds the
   `PatternSystemManager.sum` operation on every buffer. If that orchestration turns out
   to be what makes the test borderline, building it once per genome would be the natural
   fix. That edits an existing test, though it does not weaken what the test checks. Does
   the owner accept that change, or must the margin come from production code alone?
4. **Sibling timing margins.** `GenerateAudioFileTest` has been reported at 781 s against
   a 900 s timeout. If the same cost is behind it, should it be covered here or filed as
   its own task?

## Estimated complexity

Medium. The likely code change is small. Most of the effort is evidence: CI history, a
repeated reproduction on a GPU host with the library, thread dumps and profile analysis.
The outcome could range from "already fixed, add a guard" to a fix in `base/hardware`
completion signalling, so the reviewer should expect the file set to be settled by the
diagnosis.
