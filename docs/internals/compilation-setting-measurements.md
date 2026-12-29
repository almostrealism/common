# Compilation Setting Measurements

Two compilation features sat in the code for months, disabled and with no decision:
expression **leaf interning** and the **`ExpansionWidthTargetOptimization`** isolation
strategy. This document records what each one did when measured on representative
compile-heavy workloads, and the decision that followed: both are removed. It also records how
long expression trees stay in memory after a kernel is compiled, which is what any future
proposal to save expression memory has to be measured against. The harness and the
measurement classes that produced these numbers are part of the tree.

## How the measurements are taken

`CompilationMeasurementFeatures` (`engine/utils`) measures one workload under several
compilation settings:

- Every measured run starts with an **empty instruction cache**
  (`DefaultComputer.evictAllInstructions()`), so every kernel compiles cold.
- A `CompilationTimingListener` records every `Scope` the compute context compiles, its
  generated source and its native compile time.
- Each setting is first run once and discarded (class loading, JIT). Then the settings are
  measured in **alternating rounds** (three rounds), so slow drift in JVM state affects all of
  them alike. Times are medians over the rounds.
- **Kernel signature stability** is measured as a digest of the sorted `Scope.signature()`
  values: the keys the instruction cache stores kernels under. Generated source is not
  digested, because it carries per-process generated names and differs on every run
  whatever the setting. `distinctFingerprints=1` over three rounds means the signatures were
  identical in every round.
- **Cache reuse** (`warmRecompiles`): after a cold build under a setting, the workload is built
  again under the same setting without clearing the cache. This counts how many kernels had to
  compile again anyway.
- **Correctness**: the output under each setting is compared with the default's output (mean
  absolute difference). The harness fails if it exceeds `1e-5`.

| Field | Meaning |
|---|---|
| `kernels` | kernels compiled by one cold build |
| `sourceChars` / `maxSourceChars` | generated source summed over all kernels / for the largest kernel |
| `treeNodes` | `Expression.countNodes()` summed over every expression root of every compiled scope. This walks the trees, so a node shared by several parents is counted at every position: it cannot show sharing |
| `distinctExpressions` | distinct expression objects, by identity, across every expression tree of every compiled scope of the build: a shared node counts once |
| `medianWallMs` | building the graph, compiling and running it, cold |
| `medianCompileMs` | native compile time, summed over kernels |

### Memory figures

Each measured round runs through `measureCompilationMemory`, which takes three live-heap class
histograms (`HeapHistogram`, from the HotSpot `GC.class_histogram` diagnostic command, run inside
the test JVM). Every histogram performs a full collection first, so it counts only objects that
are still reachable, independently of when the collector would otherwise have run.

1. **Before** the build, after the instruction cache was emptied.
2. **After** the build, with the kernels the build compiled still in the instruction cache, and
   after the harness has dropped its own references to the compiled scopes.
3. **After eviction**: after `evictAllInstructions()` once more.

| Field | Meaning |
|---|---|
| `retainedExpressions` / `retainedExpressionBytes` | expression objects (instances of any `Expression` subclass), and their shallow bytes, reachable after the build less those reachable before it |
| `retainedBytes` | shallow bytes of every reachable object after the build less before it |
| `evictedExpressionBytes` / `evictedBytes` | the same after eviction (histogram 3 less histogram 1): what the build leaves behind once its kernels are no longer cached |
| `peakUsedBytes` | the sum, over the heap memory pools, of each pool's peak usage during the build (`HeapHighWaterMark`, after `System.gc()` and a peak reset) |
| `peakLiveBytes` | the largest heap occupancy any garbage collection left during the build; zero when no collection ran |

**Repeatability.** The histogram figures are counts of reachable objects. They were
**identical in all three rounds** of every workload, to the byte, and identical between separate
JVM runs of the same class, with two exceptions of a few hundred bytes (`ropeRotation` with
interning; `retainedBytes`, which includes unrelated JVM structures and varies by up to about
10%). Sizes are **shallow**: an object's own header and fields. An array an expression owns, such
as the backing array of its list of children, is a row of an array class and is not attributed to
expressions, so the expression bytes understate the trees' full footprint. The peak figures
depend on when the collector ran: `peakUsedBytes` includes uncollected garbage and adds peaks of
pools that may occur at different moments, and `peakLiveBytes` is sampled only at collections.
They varied by up to a third between rounds of the same setting (`wideLeafHeavySum512`
`peakUsedBytes` 55.7 to 85.4 MB), so only differences larger than that would mean anything.

Measurement classes (all `@TestDepth(3)`; run one class at a time):

- `engine/ml` `CompilationSettingMeasurementTest`: `ropeRotation` (lazy `freqCis`, 2 heads),
  `mraRopeRotationAtMoonbeamScale` and `mraRopeRotationAfterQProjection` (the reproducers of
  `RopeCompilationRegressionTest`), and `attentionKeys` (attention scores, 128 positions ×
  12 heads × 64).
- `engine/audio` `FilterCompilationSettingMeasurementTest`: `multiOrderLowPass` and
  `multiOrderHighPass` (order-40 `MultiOrderFilter`, optimized, as in `MultiOrderFilterTest`),
  and `biquadResponseRows` (a 41-tap response-table gather, as in `BiquadResponseTableTest`).
- `engine/utils` `ExpressionMemoryMeasurementTest`: `rmsnorm` (one rmsnorm layer over 768
  elements) and `wideLeafHeavySum512`, `…4096`, `…16384`. The wide sum is a deliberately large,
  leaf-heavy synthetic workload: one kernel summing `n` shifted reads of one input, each scaled by
  one of eight weights, so the same input variable, the same kernel index and the same eight
  constants repeat thousands of times. When the figures below were taken, 16384 terms compiled
  to one kernel of about 900 thousand characters whose expression objects alone occupied 14.6 MB;
  [Wide sums as loops](#wide-sums-as-loops) shows what it compiles to now. The unrestructured RoPE
  gather that once produced a 44 MB kernel expression was not used: it no longer exists in the
  code, and rebuilding it would mean reintroducing the defective producer in production code.

**Hosts.** The first measurements (the duration table under leaf interning, and the
expansion-width tables) were taken on an Apple M5 Ultra, 36 cores, 512 GB, macOS 27.2, JDK 17,
with the default backends of that host (Metal, OpenCL and the JNI native backend). The memory
measurements were taken on a Linux aarch64 container, JDK 17, where only the JNI native backend
is available (OpenCL failed to load), with the test runner's default JVM settings. Kernel counts
and tree sizes agree between the two hosts; wall times do not and are not compared across them.
`AR_HARDWARE_DRIVER` was unset on both.

## How long expression trees live

**They live as long as their compiled kernel stays in the instruction cache, not just while it
compiles.**

From the code: `AcceleratedComputationOperation` compiles through its `ComputationScopeCompiler`,
which keeps the compiled `Scope` (with every expression tree of the kernel, after simplification)
in its `scope` field until the compiler is destroyed. When instruction-set reuse is on (the
default), the operation obtains its instructions from `DefaultComputer`'s instruction cache, a
`FrequencyCache` of up to 500 `ScopeInstructionsManager`s keyed by signature. A new manager is
created with the operation's `this::getScope` as its scope supplier, which is a strong reference
to the operation, and so to its compiler and its `Scope`. Destroying a manager releases its
native instructions but does not drop that supplier; the trees become unreachable only when the
manager itself leaves the cache (eviction, or `evictAllInstructions`) and no operation that
compiled them is still referenced.

Measured: every workload's expression objects stay reachable after its build while the kernels
are cached, and **all** of them are released when the cache is emptied (`evictedExpressionBytes`
is 0, within ±5 KB of unrelated noise, for every workload with interning off):

| Workload | kernels | expression bytes retained while cached | after eviction |
|---|---|---|---|
| wideLeafHeavySum16384 | 1 | 14,598,240 | 0 |
| wideLeafHeavySum4096 | 1 | 3,649,632 | 0 |
| mraRopeAfterQProjection | 26 | 139,032 | 4,552 |
| mraRopeMoonbeam | 25 | 128,696 | −1,568 |
| attentionKeys | 1 | 88,712 | 0 |
| biquadResponseRows | 33 | 64,064 | 0 |

So retained expression memory is a sum over the cached kernels, bounded by the cache's 500
entries. A process that keeps many large kernels cached holds all of their trees.

### Wide sums as loops

An assignment whose value contains a floating-point sum of more than `ScopeSettings.maxSumTerms`
terms (1024) now simplifies into a scope that accumulates the sum in a local variable: by a loop
over groups of terms when the terms repeat, as those of the wide sums do, and by several
statements of at most that many terms when they do not. `AR_SCOPE_MAX_SUM_TERMS` sets the limit,
so the same build measures both forms: a limit above the number of terms keeps the sum in one
statement, as before the change. Measured on the Apple M5 Ultra host above (macOS 27.2, JDK 17,
its default backends, `AR_HARDWARE_DRIVER` unset), one run of each form, three rounds each; the
one-statement run set the limit through the forked JVM's `argLine`:

| Workload | form | `sourceChars` | `treeNodes` | `medianCompileMs` | `medianWallMs` | `retainedExpressionBytes` | `peakLiveBytes` (median) |
|---|---|---|---|---|---|---|---|
| wideLeafHeavySum512 | one statement (below the limit) | 32,505 | 2,945 | 18.0 | 100.0 | 493,368 | 29,619,216 |
| wideLeafHeavySum4096 | one statement | 250,055 | 23,553 | 192.1 | 1,878.4 | 3,944,688 | 69,818,320 |
| | loop | 6,359 | 480 | 7.8 | 1,223.2 | 2,575,536 | 69,632,152 |
| wideLeafHeavySum16384 | one statement | 1,040,320 | 94,209 | 1,903.8 | 29,872.2 | 15,778,032 | 226,593,672 |
| | loop | 6,571 | 480 | 8.3 | 22,829.2 | 10,206,384 | 210,336,016 |

`meanAbsDiffVsBaseline` was 0.0 and `distinctFingerprints` 1 in every row, and each workload has
the same fingerprint in both forms. The kernel of the loop does not grow with the number of terms,
and its native compile time no longer does either. The whole sum is still built and simplified as
an expression before the loop is made from it, which is why most of the wall time remains and the
peak barely moves: what the loop saves is the native compile and about a third of the expression
memory the compiled kernel keeps. The expression bytes that remain belong to the operation's process
tree and argument bindings.

## Leaf interning: removed

**What it was.** `LeafInternTable`, a process-wide table, canonicalized `Constant`,
`InstanceReference` and `KernelIndex` leaves into shared instances as each parent `Expression`
was constructed (gated by `ScopeSettings.enableLeafInterning`, default off; capped by
`ScopeSettings.maxLeafInternTableSize`, 4096). `KernelIndex` leaves were keyed separately, by axis
and by the identity of their structure context, because `KernelIndex` equality ignores the
context. The first decision removed it on duration alone. It was restored, unchanged from its
last version on `master`, and measured again for memory; the measurements below were taken with
it restored, and it is removed again on them.

**Duration and kernels** (first host; unchanged by the second): interning on versus off gave
identical kernel counts, generated source, tree node counts, outputs (mean absolute difference
0.0) and, where stable, signatures. Wall times were within noise, for example `mraRopeMoonbeam`
5863 / 5904 ms and `attentionKeys` 30.1 / 29.9 ms. The second host reproduced all of this.

**Memory, interning off → on** (second host; three rounds each, the figures identical in every
round):

| Workload | distinct expressions | retained expression objects | retained expression bytes | retained bytes, all objects | expression bytes left after eviction (on) | table entries |
|---|---|---|---|---|---|---|
| ropeRotation | 65 → 52 | 34 → 9 | 2,416 → 632 | 471,536 → 470,768 | within noise | 17 |
| mraRopeMoonbeam | 2,004 → 1,223 | 1,852 → 1,248 | 128,696 → 85,224 | 870,280 → 835,984 | 14,848 | 197 |
| mraRopeAfterQProjection | 2,389 → 1,465 | 1,996 → 1,212 | 139,032 → 82,600 | 902,480 → 863,064 | 10,976 | 294 |
| attentionKeys | 748 → 544 | 1,239 → 1,050 | 88,712 → 76,128 | 576,464 → 577,040 | 70,288 | 326 |
| multiOrderLowPass | 51 → 47 | 73 → 69 | 5,280 → 4,992 | 457,984 → 457,944 | 2,208 | 19 |
| multiOrderHighPass | 61 → 55 | 84 → 78 | 6,056 → 5,624 | 487,368 → 485,736 | 2,496 | 21 |
| biquadResponseRows | 351 → 305 | 886 → 842 | 64,064 → 60,904 | 1,076,808 → 1,076,848 | 19,640 | 107 |
| rmsnorm | 32 → 29 | 22 → 29 | 1,624 → 2,120 | 463,600 → 465,536 | 968 | 15 |
| wideLeafHeavySum512 | 2,433 → 1,992 | 3,970 → 3,530 | 285,864 → 254,184 | 1,061,824 → 1,062,616 | 184,840 | 1,032 |
| wideLeafHeavySum4096 | 19,457 → 15,880 | 50,689 → 47,113 | 3,649,632 → 3,392,160 | 9,866,872 → 9,740,432 | 707,056 | 4,097 |
| wideLeafHeavySum16384 | 77,825 → 63,496 | 202,753 → 188,425 | 14,598,240 → 13,566,624 | 38,313,480 → 37,395,080 | 707,056 | 4,097 |

Peak heap during the build did not change beyond its own noise: for example `attentionKeys`
34.59 / 34.60 MB used, `mraRopeAfterQProjection` 32.7 / 33.8 MB, `wideLeafHeavySum4096`
527 / 531 MB used and 120 / 121 MB live after collection, `wideLeafHeavySum16384`
1,046 / 1,192 MB used (rounds ranged 1,025–1,049 off and 1,046–1,205 on) and 393 / 404 MB live
(390–411 off, 376–409 on).

What the numbers show:

- **The saving is small at every scale.** Interning removes 8–39% of the distinct expression
  objects inside the compiled scopes. But a build retains more expression objects than its scopes
  hold, because the operations' process trees and argument bindings carry expressions too. So
  the retained expression bytes fall by 5–41% on the real workloads, by 7–11% on the large
  synthetic ones, and by 1.8 KB (74%) on the tiny `ropeRotation`. On `rmsnorm` they rise. The
  total retained heap falls by at most 4.4% (`mraRopeAfterQProjection`, 39 KB). At the largest
  scale measured, 14.6 MB of expressions, interning saved 1.0 MB.
- **It does not multiply with the number of cached kernels.** A kernel's `InstanceReference`
  leaves name its own variables and its `KernelIndex` leaves its own structure context, so they
  are never shared with another kernel. Only constants are. The ML workloads put 200 to 330
  entries in the table per build, so the table fills after about a dozen such builds and then
  interns nothing new. Measured with the table first filled to its cap with unrelated leaves,
  the wide sums at 512 and 4096 terms had exactly as many distinct expression objects as with
  interning off (2,433 and 19,457): no sharing at all.
- **Once kernels are evicted it costs more than it saved.** The table holds strong references.
  After the cache is emptied the default releases every expression; with interning, the table
  still pins the leaves of the evicted kernels and everything they reference: an
  `InstanceReference` pins its `Variable` and through it the producer and the physical scope,
  and a `KernelIndex` pins its `KernelStructureContext`, which for a compiled kernel pins the
  `Computation`. At 4096 and 16384 terms that is 707 KB of expressions and about 1.0 MB in total
  (`evictedBytes` 1.81 MB against 0.79–0.81 MB off): eight times the 0.13 MB saved while the
  4096-term kernel was cached, and about the 0.92 MB saved while the 16384-term one was. `attentionKeys` leaves 70 KB of expressions pinned to save 13 KB while
  cached.
- On the smallest workloads (`rmsnorm`) it retains more than it saves even while cached,
  because the table's own copies outnumber the duplicates it removes.

**Cost of the table itself.** Filled to its cap with 4096 distinct integer constants, which
nothing else references, the table retained 868,992 bytes, of which 294,912 are the constants
and the rest the table's entries (about 140 bytes per entry). When it is full, `canonical`
returns a new leaf unchanged and adds nothing (verified by the measurement), and existing
entries are never evicted, even when the kernels they belong to are. The cap is applied to each
of its two internal tables separately, so it actually holds up to twice the configured size; the
measurements observed 4,097 entries against a cap of 4096.

**Correctness of the `KernelIndex` special case.** The strict key compares a kernel index's axis
and its structure context with `Objects.equals`, on the stated assumption that no context
overrides `equals`. That assumption does not hold. `CompiledKernelStructureContext`,
`DefaultKernelStructureContext` and `NoOpKernelStructureContext` use identity, but `Scope` also
implements `KernelStructureContext`, and its `equals` compares scope names (two unnamed scopes are
equal) after an unchecked cast to `Scope`. So two kernel indices bound to different scopes with
the same name would be merged into one canonical index carrying the wrong context. And a key whose
context is a `Scope` compared with a key whose context is another implementation, which happens
whenever their hash codes collide, throws `ClassCastException` while an expression is being
constructed. Neither was observed: every output in every measurement was identical. Both follow
from the code, and they are latent only as long as interning is off. The other leaf types are
sound: `DoubleConstant` equality uses `Double.compare`, so `-0.0` and `0.0`, and NaN payloads,
are not conflated. The larger practical risk is the retention described above: a context destroyed
with its instruction set stays reachable from the table, with its computation, until the table is
cleared, and nothing clears it outside tests.

**Decision: remove.** Measured in bytes, at every scale from a few kernels to a 900-thousand
character kernel, interning saves at most 41% of the expression memory a build retains while its
kernels are cached on any workload retaining more than a few kilobytes, and 7% at the largest
scale, and 4.4% or less of the heap the build
retains in total. It never changes
peak heap measurably and does not scale with the number of cached kernels. Once those kernels
are evicted it costs as much memory as it saved, or more, because the table pins their
variables, contexts and computations. Its strict key for kernel indices also carries the two
latent defects above. `LeafInternTable`, the hook in the `Expression` constructor and the
two `ScopeSettings` fields are deleted again, with `LeafInternTableTests`.
`ExpressionDuplicationScanner` was not restored; the measurement did not need it.

Expression memory is real, as the lifetime section shows: it is held for as long as the kernel
stays cached. A future attempt to reduce it should start from that retention, for example by
not keeping the simplified `Scope` reachable from a cached instruction set once its arguments
and metadata have been read. It should not start from leaf sharing. Any such change can be
measured with `measureCompilationMemory` and the classes above.

The `KernelIndex` loose-compare contract that the interning table had to work around is
documented on `KernelIndex` itself. A kernel index's equality ignores its context. Code that
must keep contexts apart compares `getKernelAxis()` and `getStructureContext()` itself.

**Unstable signatures are not caused by either setting.** The `Model.compile` workloads
(`ropeRotation`, both `mraRope` cases, `rmsnorm`) and `biquadResponseRows` produce a different
signature set in every round *under the default settings too*. Where a workload's signatures are
stable (`attentionKeys`, both `multiOrder` filters, the wide sums), every setting reproduced the
default's digest exactly.

## ExpansionWidthTargetOptimization: removed

**What it was.** A `ProcessOptimizationStrategy` that isolated the children of a process when
the accumulated expansion width exceeded `EXPANSION_THRESHOLD` (32), the context depth exceeded
a limit (12), and every child had parallelism of at least `PARALLELISM_THRESHOLD` (16). It was
never in the cascade `Hardware` configures. The measurements placed it **in front of** the
default cascade, which gives it the most opportunity to fire.

**As shipped (threshold 32, depth limit 12) it never fired.** Across every workload it was
consulted between 9 and 313 times per build and fired zero times. The deepest context it was
consulted in was depth 6 (ML) and depth 3 (audio), well short of the limit.

| Workload | consulted per build | max accumulated width | max depth |
|---|---|---|---|
| mraRope (both cases) | 305–313 | 2048 | 6 |
| attentionKeys | 12 | 128 | 6 |
| ropeRotation | 9 | 1 | 4 |
| biquadResponseRows | 183 | 1024 | 3 |
| multiOrderHighPass | 40 | 32 | 1 |
| multiOrderLowPass | 31 | 16 | 1 |

**Rebaselined: with the depth limit removed**, so that only the width threshold decided (first
host):

| Workload | setting | fired | kernels | maxSourceChars | medianWallMs | mean abs diff |
|---|---|---|---|---|---|---|
| mraRopeMoonbeam | default | – | 25 | 6552 | 5863 | – |
| | width 4 | 164 | 45 | 6552 | 12141 | 0.0 |
| | width 32 | 138 | 37 | 7697 | 10111 | 0.0 |
| | width 256 | 69 | 32 | 6552 | 7872 | 0.0 |
| mraRopeAfterQProjection | default | – | 26 | 6161 | 5183 | – |
| | width 4 | 164 | 46 | 6161 | 9842 | 0.0 |
| | width 32 | 138 | 38 | 7474 | 7875 | 0.0 |
| | width 256 | 69 | 33 | 6161 | 6832 | 0.0 |
| attentionKeys | default | – | 1 | 10950 | 30.1 | – |
| | width 4 or 32 | 1 | 2 | 6563 | 35.5 / 27.7 | 2.0e-7 |
| | width 256 | 0 | 1 | 10950 | 29.8 | 0.0 |
| biquadResponseRows | default | – | 33 | 1536 | 957 | – |
| | width 4 | 86 | 63 | 2116 | 1223 | 4.9e-7 |
| | width 32 | 33 | 45 | 2313 | 1061 | 4.3e-7 |
| | width 256 | 4 | 34 | 1597 | 981 | 1.4e-7 |
| multiOrderHighPass | default | – | 3 | 1502 | 382 | – |
| | width 4 | 6 | 7 | 1853 | 1127 | 9.7e-9 |
| | width 32 or 256 | 0 | 3 | 1502 | 395 / 386 | 0.0 |
| multiOrderLowPass | default | – | 3 | 1269 | 429 | – |
| | width 4 | 3 | 4 | 1366 | 567 | 1.3e-8 |
| | width 32 or 256 | 0 | 3 | 1269 | 373 / 387 | 0.0 |
| ropeRotation | any | 0 | 2 | 1883 | within noise | 0.0 |

When it fired, the strategy split the graph into more kernels. That made every workload
except `attentionKeys` (unchanged within noise) slower to compile and run cold: 1.3× to 2.1×
slower for the RoPE graphs and up to 3× for the high-pass filter. Its stated purpose was to keep
kernels from growing too large, yet the largest kernel never got smaller, except in
`attentionKeys`, which was 30 ms either way. In several cases the largest kernel got *larger*.
Where it fired it also changed outputs in the last bits (floating-point reassociation across the
new kernel boundary). Signature stability and cache reuse were unaffected.

The compile blow-up that motivated the strategy (the lazy `freqCis` gather in RoPE) was fixed
by restructuring the producer. The kernel-size assertion tests in `RopeCompilationRegressionTest`,
`mraRopeRotationKernelSizeIsBounded` and `mraRopeRotationAfterQProjectionKernelSizeIsBounded`,
pin that fix. They assert that no kernel of either reproducer exceeds 32768 characters of
generated source; the largest measured is about 6.5 thousand.

**Decision: removed.** No threshold and depth limit measured gives a benefit. With the shipped
values it never fires, and every value that lets it fire costs compile time and kernel count
with no smaller kernels in return. Deleted with it: its diagnostics (the diagnostic file and
`diagnosticsSummary`) and their test `ExpansionWidthDiagnosticsSummaryTests`, the comment beside
the cascade in `Hardware`, and the parts of this harness that existed only to drive it (the
expansion-width settings, `withOptimizationStrategy`, and
`ProcessContextBase.getDefaultOptimizationStrategy`, which was added for it). The strategy is not
a prerequisite of selection-aware isolation, which has no design yet and does not need it.

### The expansion-width signal stays

`Process.getExpansionWidth()` and its accumulation in `ParallelProcessContext` were not
introduced for this strategy alone, and removing them would change which kernels the default
cascade builds. Two decisions in the default path read them:

- `ParallelismTargetOptimization.isFusionFavored`, in the cascade `Hardware` configures, decides
  whether an aggregating parent and its children stay in one kernel. The serial work per thread
  it estimates is the larger of the aggregation count and the parent's own
  `Process.expansionWidth(parent)`, multiplied by
  `ParallelProcessContext.getInheritedExpansionWidth()` (the width of the positions enclosing
  the parent).
- `TraversableRepeatedProducerComputation.isEmbeddingFavored`, called from its
  `isIsolationTarget`, which `Process.optimize` consults, decides whether a small reduction is
  embedded in its single reader: the work is the iteration count multiplied by the consumer
  context's `getExpansionWidth()`.

Both depend on the accumulation rule selected by `ParallelProcessContext.enableProductExpansionWidth`
(product by default), and on the per-class overrides of `getExpansionWidth()` (`CollectionAddComputation`,
`CollectionProductComputation`, `InequalityComparisonComputation`, `PackedCollectionPad`,
`ReshapeProducer`, `AggregatedProducerComputation`, `Choice`, `WeightedSumComputation`,
`SegmentedWeightedSumComputation`, `LoopedWeightedSumComputation`). The signal, those overrides,
the setting and their tests (`ExpansionWidthTests`, `SmallReductionFusionTests`,
`InequalityComparisonComputationTests.expansionWidthIsTwoForBothOperators`) therefore remain.

`AggregationDepthTargetOptimization`, the predecessor named in the removed strategy's javadoc, is
also in no cascade; its only users are `OptimizationStrategyPerformanceTests` and the strategy
guides (`optimization-strategies.md`, `isolation-patterns.md`, `process-optimization.md` and the
process-optimization tutorial), which present it as an option. The aggregation count it reads is
used by both decisions above, so it stays. Whether to delete the strategy and rewrite those
guides is left open.
