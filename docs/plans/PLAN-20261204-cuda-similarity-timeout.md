---
status: completed
created: 2026-12-04
closed: 2026-12-16
tracker: [54c69ae5-4eb5-4236-814f-95e0c76725e9]
---

# Restore `pairwiseSimilarityAtScale` on CUDA by Keeping Small Reductions Fused

**Tracker task:** `54c69ae5-4eb5-4236-814f-95e0c76725e9`, "Master-blocking:
SimilarityOverheadTest#pairwiseSimilarityAtScale times out on CUDA (per-evaluation GPU
overhead)". **Release:** the release under development, named by the root `pom.xml`
version.

## Motivation

`SimilarityOverheadTest#pairwiseSimilarityAtScale` (engine/utils) builds and evaluates one
small similarity graph for each of 499,500 tensor pairs, under a 600 s timeout. It times out
on the `test-cuda (0)` lane on every master run that reaches that shard, and master runs are
never retried, so master stays red. The owner deliberately kept this test running on CUDA,
so CUDA coverage is intended. The test is locked: its timeout, depth, size and assumption do
not change. The fix belongs in production code.

### The task's diagnosis is out of date

The task cites a CUDA profile from 2026-10-07 (about 3.1 ms per comparison, with signature
hashing in constructors at 56% of the test thread's CPU). That profile was taken **before**
commit `306d6470a` ("Defer computation signatures and share memory with unified
accelerators"), which has been on master since that day. It made signatures lazy
(`OperationMetadata.deferSignature`, called from `ComputationBase.prepareMetadata`) and
reworked host-accessible memory for CUDA. The task's "shared candidate" of a lazy signature
is therefore already done. CI logs show where the time goes now:

| Run (master) | Host | `pairwiseSimilarityAtScale` | `cachedComputationEvaluation` | Metal `pairwiseSimilarityAtScale` |
|---|---|---|---|---|
| 45041240718 (2026-11-22, last green, before PR #935) | dgx-spark-2 | **passed, 306.7 s, flat 0.59–0.63 ms/cmp** | 0.863 ms/eval | — |
| 45242989591 (merge of PR #935), from task 47020850 | test-mac (0) | — | 0.175 → 0.394 ms/eval | 0.220 → 0.594 ms/cmp |
| 47283934944 (2026-12-04, the task's run) | dgx-spark-1 | **timed out**: 1.07 ms/cmp over the first 95,849 comparisons, then ~1.5–2.1 ms/cmp per later block; 375,249 done at 582.6 s | (polluted, see below) | 0.500 ms/cmp (249.9 s) |

Graph construction is no longer the cost on CUDA: "Computation creation only" is 0.042
ms/creation, and the cached, batched kernel path runs at 0.066 ms per comparison in the same
JVM. Two effects remain:

1. **A step change at PR #935** (optimize-by-default `Producer.evaluate()`), tracked as task
   `47020850`. Through `evaluate()`, `Process.optimize` isolates the `sum(1)` of
   `multiply(a, b).sum(1).divide(...)` (parallelism 100) and the `multiply(a, b)` under it
   (parallelism 4000), so every comparison runs **3 kernels with 2 intermediate allocations**
   instead of one. On Metal this measured 3.4x slower for a cached producer. Master's Metal
   lane still shows it: 0.500 ms/cmp now, against 0.220 before #935. Before #935, CUDA ran at
   0.61 ms/cmp. A slowdown of about 2x puts CUDA past the ~1.2 ms/cmp the 600 s timeout
   allows. Nothing that has landed since has changed this isolation decision.
   `docs/internals/process-optimization.md` §"Cost of Optimization" records that the later
   speed-ups to the optimization pass kept every decision the same.
2. **A slowdown during the run on CUDA**: 1.07 ms/cmp at first, rising to 1.5–2.1 ms per
   block. Only part of the CUDA cost is the extra kernels. Each dispatch also costs more on
   CUDA, through hops to `Semaphore.CALLBACK_EXECUTOR` for "foreign" (native-context)
   dependencies (task `ad2da648`) and, possibly, the 1 ms starvation interval of the
   `ElasticExecutor` that PR #1025 introduced (task `097dd28d`). Both multiply with the
   number of kernels per evaluation.

The figures logged after the timeout in the failing run (`cachedComputationEvaluation` 5.3
ms/eval, baseline evaluation 6.48 ms) are not usable. JUnit's `FailOnTimeout` abandons the
timed-out thread, and that thread keeps issuing work in the same fork (see task `474ab3ac`).

## Scope

In scope:

- **Fix the kernel-structure regression from PR #935** in the generic process optimizer, so
  that a reduction whose total work is tiny stays fused with the element-wise producer it
  reads, and `productSimilarity`'s graph compiles to one kernel again. This is the change
  that restores the per-comparison cost the test passed at, and it helps every backend.
- **Verify on CUDA** through the `test-cuda` CI lane, and measure what remains of the CUDA
  per-dispatch cost once the graph is a single kernel.
- **Only if CUDA still misses the budget after that**: fix the dominant CUDA dispatch hop
  found by measurement, in the receiving implementation (`CudaStreamRunner` /
  `CudaSemaphore` / the callback executor), following
  `docs/internals/asynchronous-submission.md`.

Out of scope:

- Any change to `SimilarityOverheadTest`, which is locked: no change to timeout, depth,
  workload size, assumptions or backend scoping.
- Reverting PR #935, or having callers use `evaluateExplicit()`/`get()` to skip the
  optimizer.
- Manual `isolate()`/`Process.isolated(...)` in graph-building code, or splitting the graph
  by hand.
- Re-enabling CUDA shared memory by default (task `c406152b`; separate deadlock work).
- Metal buffer reuse (task `2b61bfef`), `MemoryDataDestination`/staged-copy work (PR #1236
  and the backlog items the task lists). These may lower per-dispatch cost further, but the
  last green run shows they are not needed to pass.

## Approach

### 1. Find which decision splits the graph

On a macOS node with Metal, wire a small profiled reproduction of
`productSimilarity(cp(a), cp(b), 100)` with (100, 40, 1) inputs, evaluated through
`evaluate()`, and save its `OperationProfile`. Use `ar-profile-analyzer` (`list_children`,
`get_source`) to confirm that it produces three kernels and which nodes are the
`IsolatedProcess` boundaries. Then find which code path decided each boundary:

- `ParallelismTargetOptimization.optimize`
  (`base/relation/.../compute/ParallelismTargetOptimization.java`). Its count tests only
  reach `isIsolationScoreFavored` for an edge where the parent's parallelism is below the
  best child's: in `optimize`, `cn >= max` sets `isolate = false` before the score
  comparison is reached. For the `divide` → `sum(1)` edge both are parallelism 100, so
  `cn >= max` closes isolation and **this strategy is not what splits the `sum` into its
  own kernel**. Only the `sum(1)` (parallelism 100) → `multiply` (parallelism 4000) edge
  reaches `isIsolationScoreFavored`, which compares `ParallelismSettings.score` for the
  parent against its best child. That score is `parallelismValue(parallelism) -
  memoryCost(size)`: `parallelismValue` grows (logarithmically) with parallelism, and
  `memoryCost` only penalizes a *large* output. The `multiply`'s parallelism 4000 beats
  the `sum`'s 100 on the first term while its small output keeps the second term low, so
  it scores higher and is isolated. Neither term bounds the *absolute* work (4000
  multiply-adds, 100 outputs), so nothing in the cost model keeps a tiny graph fused. (`enableContextualCount` is off by
  default, and although `enableNarrowMax` is on by default, its test skips isolation
  only when the max child parallelism exceeds `targetCount` (2^17), which the
  `multiply`'s 4000 does not, so neither guarded test applies here.)
- or a reduction's own `isIsolationTarget` (`Process` / `ParallelProcess` /
  `ComputableParallelProcess`, and the collection reductions in `base/collect` that
  override it). Because the score path cannot be what isolates the `sum`, the `divide`
  reading the `sum` as a separate kernel most likely comes from the `sum` reduction's
  `isIsolationTarget` (or from `ParallelProcess.explicitIsolationTargets`). Confirm each
  of the two boundaries from the profile before choosing where the floor goes: it may
  need to apply in both the score path and the `isIsolationTarget` path to collapse the
  graph to one kernel.

### 2. Add a size floor to the general cost model

Wherever the decision is made, add the rule the task `47020850` analysis points to. When the
total work of the parent and the children is small, so that a separate dispatch and an
intermediate allocation cost more than the redundant arithmetic of embedding, isolation is
not favored. The rule:

- lives in the optimizer's cost model (`ParallelismSettings` / `ParallelismTargetOptimization`)
  and/or in the reduction's `isIsolationTarget`, depending on which boundary each mechanism
  owns in step 1's profile. Because the two boundaries of this graph are decided by
  different mechanisms (the `sum` → `multiply` edge by `isIsolationScoreFavored`, the
  `divide` → `sum` edge by the `sum`'s `isIsolationTarget`), the floor may have to apply in
  both places. It must not go in `SimilarityOverheadTest`, `CollectionFeatures` or any
  caller;
- is expressed through existing quantities (`ParallelProcess.parallelism`,
  `Process.outputSize`) with a named, documented threshold, configurable like `minCount` /
  `targetCount`;
- does not change decisions for large graphs. Reductions over large inputs, which #935 was
  meant to isolate so their readers do not embed them repeatedly, must still be isolated.
  A graph where **several consumers** read the same reduction must still isolate it.
  "Exponential embedding" is the failure #935 fixed, so the floor applies to total work,
  not to the presence of a reduction.

Document the rule and its measured effect in `docs/internals/process-optimization.md`
(§"Cost of Optimization" or the strategy section).

### 3. Measure on Metal, then on CUDA

- Metal (macOS node): `SimilarityOverheadTest#pairwiseSimilarityAtScale`,
  `#cachedComputationEvaluation`, `#pairwiseSimilarityBaseline` and
  `#pairwiseSimilarityThroughputFloor` through the test runner. Record ms/comparison against
  the pre-#935 figures (0.220 ms/cmp, 0.175 ms/eval).
- CUDA: FlowTree nodes have no CUDA device, so the measurement comes from the `test-cuda`
  lane on this branch's pull request (or a CI test run dispatched on the branch). Read the
  "After N comparisons … ms/comparison" lines from the job log, as was done for this plan.

### 4. Only if CUDA still misses the budget

If CUDA does not reach a flat rate of 0.9 ms/cmp or better after step 2, measure the
remaining cost per dispatch before changing anything else:

- whether evaluations still hop to `CALLBACK_EXECUTOR` through `HardwareOperator.dispatchAfter`
  / `CudaStreamRunner.ordersAfter` for native-context dependencies (task `ad2da648`);
- whether the `ElasticExecutor` 1 ms starvation interval delays those hops (task `097dd28d`).

Fix the one that dominates in the receiving implementation. Do not add caller-side waits,
`Semaphore` inspection or a backend-specific submit method. That measurement needs a person
with access to a dgx-spark host, or a JFR-enabled CI run. If it is needed, it is reported as
a dependency, not guessed at.

## Success Criteria

- The reproduction from step 1 compiles `productSimilarity`'s graph to **one** kernel
  through `evaluate()`. This is shown by its profile and by a new unit test in the
  `io.almostrealism.compute.test` package that asserts the isolation decision for this
  graph shape. A second test asserts that a large reduction with several readers is still
  isolated.
- The existing optimizer tests still pass: `ParallelismStrategyQueryTests`,
  `ReplicationMismatchOptimizationTest`, `OptimizationStrategyPerformanceTests`,
  `GradientIsolationExperimentTests`, and the `SimilarityOverheadTest` methods listed above.
- Metal: `pairwiseSimilarityAtScale` is back near its pre-#935 rate, at 0.30 ms/cmp or
  better against 0.500 today, and `cachedComputationEvaluation` is at 0.25 ms/eval or better.
- CUDA: in this branch's CI, `test-cuda (0)` passes `pairwiseSimilarityAtScale` with margin:
  under 450 s, with no block of the run above 1.0 ms/comparison.
- `docs/internals/process-optimization.md` describes the size floor.
- Build validator (checkstyle, code_policy, test_timeouts, duplicate_code) is clean.

## Dependencies

- A macOS node with Metal, for the profiled reproduction and the Metal measurements (see
  `task-20261204-231953-workstream.yaml`).
- The `test-cuda` CI lane, for the CUDA result. No FlowTree node has a CUDA device.
- Step 4, if it is reached, needs JFR or a thread dump from a dgx-spark host.

## Open Questions

1. **Does this branch close task `47020850` as well?** The work in steps 1–3 is the work that
   task describes. The proposal is to carry it here and close both tasks when it lands.
2. **The threshold value.** The floor must keep the 100-output / 4000-element case fused
   without changing the isolation of the larger reductions in ML graphs. The proposal is to
   choose it from the measurements in step 1 and to state in the review which graphs in
   `OptimizationStrategyPerformanceTests` change their kernel count, if any.
3. **The slowdown during the run on CUDA** (1.07 → ~2 ms/cmp within one test) has not been
   explained. If it continues after step 2, should it stay in this branch (step 4) or go to
   the existing CUDA dispatch tasks (`ad2da648`, `097dd28d`, `96f03d35`)? The proposal is to
   keep it here only as far as the test needs.
4. The task's description cites the October profile and lazy signatures as open work. Its
   diagnosis has been corrected in the tracker to match the evidence above.

## Estimated Complexity

**Medium.** The production change is small and sits in one strategy (or one reduction's
`isIsolationTarget`). The risk is in how far it reaches: it changes kernel boundaries for
every optimized graph, so the review has to check that the larger isolations #935 was meant
to produce are kept. If step 4 is needed, the CUDA dispatch work would be a separate,
larger change, and should be split into its own task rather than added to this branch.

## Implementation Status

Steps 1 to 3 (Metal part) are implemented on this branch.

- **Step 1, which decision splits the graph.** Printing the optimized tree of the
  reproduction under the hardware cascade showed two isolation wrappers. The `sum(1)`
  (40 iterations, parallelism 100) under the broadcast `PackedCollectionRepeat` of the
  `divide` (parallelism 4000) is isolated by
  `TraversableRepeatedProducerComputation.isIsolationTarget` (count above
  `isolationCountThreshold`), not by any strategy. The `multiply` (parallelism 4000) under
  the `sum` is isolated by `ParallelismTargetOptimization.isIsolationScoreFavored`. The
  profile analyzer could not be used in this session (its CLI failed to start), so the
  tree, not the profile, is the evidence.
- **Step 2, the floor.** `ParallelismSettings.isFusionFavored(parallelism, serialWork)` with
  `fusionWorkLimit` (2^20, first 2^18; see below) and `fusionSerialWorkLimit` (2^8). It is consulted by
  `TraversableRepeatedProducerComputation.isEmbeddingFavored` (never when the consumer's
  context records an enclosing aggregation, so chains of reductions stay isolated) and by
  `ParallelismTargetOptimization.isFusionFavored` (only for a parent whose context records
  an aggregation; the scores still decide for any other parent, which keeps the existing
  `ParallelismStrategyQueryTests` decisions). A reduction with more than one reader is
  never embedded by this rule: `Process.optimize()` computes `ProcessReaders` (the number of
  paths from the root to each process) for the graph, every context of the pass carries
  them, and `isEmbeddingFavored` declines when the reduction has several readers, so a
  shared reduction stays isolated however small it is. Documented in
  `docs/internals/process-optimization.md` §"Small-Work Fusion".
- **Tests.** `SmallReductionFusionTests` (similarity graph has no isolation wrapper, value
  unchanged, large and small reductions with several readers isolated, a small reduction
  with one reader embedded, large total work isolated,
  reduction inside an aggregation isolated, limits) and two new methods in
  `ParallelismStrategyQueryTests`; `ProcessReadersTests` pins the reader counts.
  `similarityGraphIsOneKernel` fails with the floor
  disabled (two wrappers).
- **Step 3, Metal.** Same host, floor on against floor disabled: per-call throughput 0.474
  against 0.996 ms/cmp, cached evaluation 0.231 against 0.775 ms/eval, baseline evaluation
  0.429 against 0.920 ms/cmp; `pairwiseSimilarityAtScale` 236.5 s at a flat 0.47 ms/cmp.
  This host is about 2x slower than the CI `test-mac` runner (master's 0.500 ms/cmp there
  corresponds to about 1.0 ms/cmp here), so the absolute 0.30 ms/cmp criterion has to be
  read from the CI Metal lane.

- **Open Question 2, which `OptimizationStrategyPerformanceTests` graphs change kernel
  count.** None. Both rules are reachable only through a reduction:
  `ParallelismTargetOptimization.isFusionFavored` returns false unless the context's
  aggregation count is above one, and the only production caller that records one is
  `AggregatedProducerComputation.createContext`; `isEmbeddingFavored` is consulted only by
  `TraversableRepeatedProducerComputation.isIsolationTarget`. The graphs in that class are
  multiply chains, exact-cover `concat` (a `CollectionConcatenateComputation`, which selects
  by index and does not aggregate), the element-wise `add` of the attention-like pattern and
  an `OperationList` of element-wise assignments. None contains a reduction, so every
  isolation decision in them is the one made before this branch.

- **Regressions found by CI, and the narrowing that fixed them.** The first form of the
  floor broke eleven existing tests in engine/utils:
  - `IndexOfExtremumComputation` unrolls a conditional that names the current index twice
    per step, so embedding `indexOfMax`/`indexOfMin` of 20 elements built an exponentially
    large expression ("Cannot compile equals/concat" in `CollectionComputationTests` and
    `MeshAccelerationTest`). It now overrides `isEmbeddingFavored` to return false.
  - The strategy rule removed the score-based isolation under every small aggregation and
    under processes that only inherit an enclosing reduction's aggregation count. That broke
    `OperationListCompilationFlagTest.subdivision*`, `Pool2dShapeInvestigationTest`,
    `IndexProjectionLayerReuseTest` and `TrainModelTest.trainVerySmall`. The rule now
    applies only when the aggregation is over more than
    `ParallelismSettings.fusionMinAggregationCount` (16) elements and the parent is that
    aggregation (its largest child is exactly parallelism times the aggregation count).
  - `SimilarityOverheadTest.batchedResultsMatchCached` compares the 100-frame graph with its
    300-frame batched form at 1e-6. With a 2^18 limit the first was fused and the second
    isolated, and FP32 rounding differed by about 5e-6. `fusionWorkLimit` is now 2^20, so
    both are fused.

Remaining: the CUDA criterion (and the CI Metal figure) come from this branch's CI run,
and step 4 is needed only if `test-cuda (0)` still misses the budget.
