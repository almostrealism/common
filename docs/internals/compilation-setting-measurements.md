# Compilation Setting Measurements

Two compilation features sat in the code for months, disabled and with no decision:
expression **leaf interning** and the **`ExpansionWidthTargetOptimization`** isolation
strategy. This document records what each one did when measured on representative
compile-heavy workloads, and the decision that followed. The measurements are repeatable:
the harness and the test classes that produced them are part of the tree.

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
| `treeNodes` | `Expression.countNodes()` summed over every expression root of every compiled scope |
| `medianWallMs` | building the graph, compiling and running it, cold |
| `medianCompileMs` | native compile time, summed over kernels |

Test classes (each at most four methods, run one class at a time):

- `engine/ml` `CompilationSettingMeasurementTest`: `ropeRotation` (lazy `freqCis`, 2 heads),
  `mraRopeRotationAtMoonbeamScale` and `mraRopeRotationAfterQProjection` (the reproducers of
  `RopeCompilationRegressionTest`), and `attentionKeys` (attention scores, 128 positions ×
  12 heads × 64).
- `engine/audio` `FilterCompilationSettingMeasurementTest`: `multiOrderLowPass` and
  `multiOrderHighPass` (order-40 `MultiOrderFilter`, optimized, as in `MultiOrderFilterTest`),
  and `biquadResponseRows` (a 41-tap response-table gather, as in `BiquadResponseTableTest`).

**Machine:** Apple M5 Ultra, 36 cores, 512 GB, macOS 27.2, JDK 17. **Backends:** the
default auto-selected set on that host (Metal for GPU kernels, OpenCL, and the JNI native
backend for CPU kernels); `AR_HARDWARE_DRIVER` unset. All numbers come from single test-runner
invocations of the classes above. Wall-time differences under about 10% are within
round-to-round noise on this host.

## Leaf interning: removed

**What it was.** `LeafInternTable`, a process-wide table, canonicalized `Constant`,
`InstanceReference` and `KernelIndex` leaves into shared instances as each parent `Expression`
was constructed (gated by `ScopeSettings.enableLeafInterning`, default off).
`ExpressionDuplicationScanner` was the diagnostic used to count duplicates.

**Measured, interning on versus off** (the numbers come from the run that still had the
setting):

| Workload | kernels | sourceChars | treeNodes | medianWallMs off / on | signatures |
|---|---|---|---|---|---|
| ropeRotation | 2 = 2 | 3015 = 3015 | 124 = 124 | 558 / 573 | unstable in both (see below) |
| mraRopeMoonbeam | 25 = 25 | 45982 = 45982 | 2419 = 2419 | 5863 / 5904 | unstable in both |
| mraRopeAfterQProjection | 26 = 26 | 49910 = 49910 | 2852 = 2852 | 5183 / 5370 | unstable in both |
| attentionKeys | 1 = 1 | 10950 = 10950 | 999 = 999 | 30.1 / 29.9 | identical, stable |
| multiOrderLowPass | 3 = 3 | 3288 = 3288 | 67 = 67 | 387 / 384 | identical, stable |
| multiOrderHighPass | 3 = 3 | 3561 = 3561 | 79 = 79 | 407 / 396 | identical, stable |
| biquadResponseRows | 33 = 33 | 35978 = 35978 | 557 = 557 | 950 / 973 | unstable in both |

Outputs were identical (mean absolute difference 0.0) in every case.

The one quantity interning did change is how many distinct expression *objects* a compiled
scope holds (counted by identity; nodes that are structurally distinct did not change):

| Workload | node objects off → on | structurally distinct nodes | table entries after one compile |
|---|---|---|---|
| attentionKeys (128 × 12 × 64) | 748 → 544 | 417 → 417 | 326 |
| rmsnorm (768) | 30 → 28 | 26 → 26 | 15 |

**Decision: remove.** Interning made no measurable difference to compile time, kernel count,
generated source, expression node count, outputs or kernel signatures. What it saved was a
few hundred small leaf objects per compiled scope. In exchange it kept a process-wide table
of up to 4096 leaves that one attention compile filled to 326 entries, after which it
stopped interning new values. No measurement showed a benefit to set against that, or
against the cost of keeping the `KernelIndex` strict-key special case correct. The table, the
scanner, the hook in the `Expression` constructor, the two `ScopeSettings` fields, and the
tests that exercised them are deleted. `ScopeExpressionCollector` remains; the measurement
harness uses it to count tree nodes.

The `KernelIndex` loose-compare contract that the interning table had to work around is now
documented on `KernelIndex` itself. A kernel index's equality ignores its context. Code that
must keep contexts apart compares `getKernelAxis()` and `getStructureContext()` itself.

**Unstable signatures are not caused by either setting.** The `Model.compile` workloads
(`ropeRotation`, both `mraRope` cases) and `biquadResponseRows` produce a different signature
set in every round *under the default settings too*. Where a workload's signatures are
stable (`attentionKeys`, both `multiOrder` filters), every setting reproduces the default's
digest exactly.

## ExpansionWidthTargetOptimization: measured, removal recommended, not applied

**What it is.** A `ProcessOptimizationStrategy` that isolates the children of a process when
the accumulated expansion width exceeds `EXPANSION_THRESHOLD` (32), the context depth exceeds
a limit (12), and every child has parallelism of at least `PARALLELISM_THRESHOLD` (16). It is
not in the cascade `Hardware` configures. The measurements place it **in front of** the
default cascade, which gives it the most opportunity to fire.

**As shipped (threshold 32, depth limit 12) it never fires.** Across every workload it was
consulted between 9 and 313 times per build and fired zero times. The deepest context it was
consulted in was depth 6 (ML) and depth 3 (audio), well short of the limit. That is why
every metric equals the default's under this setting.

| Workload | consulted per build | max accumulated width | max depth |
|---|---|---|---|
| mraRope (both cases) | 305–313 | 2048 | 6 |
| attentionKeys | 12 | 128 | 6 |
| ropeRotation | 9 | 1 | 4 |
| biquadResponseRows | 183 | 1024 | 3 |
| multiOrderHighPass | 40 | 32 | 1 |
| multiOrderLowPass | 31 | 16 | 1 |

**Rebaselined: with the depth limit removed**, so that only the width threshold decides:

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

When it fires, the strategy splits the graph into more kernels. That made every workload
except `attentionKeys` (unchanged within noise) slower to compile and run cold: 1.3× to 2.1×
slower for the RoPE graphs and up to 3× for the high-pass filter. Its stated purpose is to keep kernels from growing too large, yet the
largest kernel never got smaller, except in `attentionKeys`, which was 30 ms either way. In
several cases the largest kernel got *larger*. Where it fired it also changed outputs in the
last bits (floating-point reassociation across the new kernel boundary). That is well within
tolerance, but it is a change. Signature stability was unaffected: where the default's
signatures are stable, every expansion-width setting's are stable too. Cache reuse did not
improve either. On a second build of `mraRopeMoonbeam` the default recompiled 4 of its 25
kernels, and the expansion-width settings recompiled between 2 and 6 of their 32–45.

A second, independent run of the ML class after leaf interning was removed reproduced these
figures. Kernel counts, sizes, tree nodes and output differences were identical, and the
wall times agreed to within the noise stated above.

The compile blow-up that motivated the strategy (the lazy `freqCis` gather in RoPE) was fixed
by restructuring the producer. The new kernel-size assertion tests in
`RopeCompilationRegressionTest`, `mraRopeRotationKernelSizeIsBounded` and
`mraRopeRotationAfterQProjectionKernelSizeIsBounded`, pin that. They assert that no kernel of
either reproducer exceeds 32768 characters of generated source; on this host the largest is
about 6.5 thousand.

**Recommendation: remove the strategy.** No threshold and depth limit we measured gives a
benefit. With the shipped values it never fires, and every value that lets it fire costs
compile time and kernel count with no smaller kernels in return.

**Not applied here.** The task deferred the wiring decision until two related pieces of work
settled. The faithful expansion-width overrides are done. Selection-aware isolation (collapse
subset projections to a gather), which proposes to use the same width signal, is still open.
The strategy therefore stays in the tree, out of the cascade, with this recommendation
recorded on its javadoc and beside the cascade in `Hardware`. Once selection-aware isolation
is designed, delete `ExpansionWidthTargetOptimization`, unless that design needs a
width-triggered isolation rule. If it does, the rule should be re-measured with the classes
above rather than inherited with these thresholds.
