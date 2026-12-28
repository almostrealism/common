---
status: completed
created: 2026-12-11
closed: 2026-12-16
tracker: [1f3e865d-b3d8-4c09-a9e0-35b34384d09f, d9a6a875-0028-4446-8dfa-98f1a74687ec, 944c8592-cc35-4572-a073-cc25de7923d8]
---

# Batched FIR dispatch — stop re-evaluating the upstream chain per FIR tap

## The decision the owner is being asked to make

The cause is settled (below) and the fix shape is settled: the per-sample
time-varying FIR must read its input window and its per-sample cutoff **once per
output sample**, not once per tap, and whatever buffers that requires must be
**renderer-owned and reused across ticks** rather than allocated per evaluation.
Two things are genuinely the owner's call, because both are placement/memory
policy with real trade-offs rather than correctness questions:

1. **Materialization granularity — how much to precompute per dispatch.**
   - **A1 (series + cutoff only):** materialize the merged audio and the
     per-sample cutoff curve into renderer buffers; the FIR reads those. Removes
     the expensive per-tap recompute (the three resample gathers and the ADSR
     envelopes) and leaves only the windowed-sinc arithmetic per tap, now driven
     by a single buffer read. Footprint ≈ `2 × paddedTotal` doubles per renderer
     shape (≈ **4.2 MB** at the 64-note / 4096-frame reference shape).
   - **A2 (series + full coefficient bank):** additionally materialize the whole
     `[paddedTotal, filterOrder+1]` coefficient bank, so nothing is recomputed
     per tap. A2 keeps A1's two buffers (audio + cutoff) and adds the bank, so
     its footprint ≈ `(filterOrder+3) × paddedTotal` doubles per renderer shape
     (≈ **91 MB** at the reference shape).

   A1 is far cheaper on memory and is expected to be sufficient; A2 is the
   fallback if per-tap sinc arithmetic still dominates after A1. The
   recommendation below is **A1, measured, with A2 held in reserve**.

2. **Where the materialization lives.**
   - **In `BatchedPatternRenderer`** (recommended): split `sssDispatch` into a
     compile-once *materialize* stage (resample + envelopes → audio buffer; ADSR
     → cutoff buffer) and a compile-once *FIR + scatter* stage over those
     buffers. Both stages are renderer-owned, compiled once per shape, reused
     every tick, and freed in `destroy()` beside the existing buffers.
   - **In `MultiOrderFilter`** via the existing `optimize()` / `perSampleTimeVarying`
     isolation path, driven by `Process.optimized(...)`. This is already in the
     tree (merged from PR #1247) but is **dormant** and has been **reverted twice**
     for `sssDispatch`; see "Candidate B" for why it is not recommended without a
     deeper framework change.

Everything else in this plan follows once (1) and (2) are chosen.

---

## 1. Cause, confirmed in code

### 1.1 The SSS path re-evaluates its whole upstream per FIR tap

Production melodic rendering flows:

`BatchedPatternLayerRenderer.dispatchWindow` → `BatchedPatternRenderer.sssDispatch(layers)`
→ `buildBatchedSssChainPlacedFromScalars(...)` → `voicedSss(...)` → `filterVolume2D(...)`.

- `sssDispatch` compiles the whole chain with **plain `producer.get()`**, not the
  optimizing entry point (`BatchedPatternRenderer.sssDispatch`, whose javadoc
  states this deliberately).
- `filterVolume2D` in `BatchedPatternRenderer` builds the FIR as
  `lowPass(traverseEach(flatPaddedAudio), flatPaddedCutoff, sampleRate, filterOrder)`.
  Here:
  - `flatPaddedAudio` is the **merged SSS chain** — three per-layer
    `resampleFlat(...)` gathers (`buildResampleProducer`-style fractional lerp,
    two gathers each) multiplied by three per-layer ADSR envelope curves
    (`buildLayerEnvelopeCurve`), summed — all **composite producers**, nothing
    materialized (`voicedSss` in `BatchedPatternRenderer`).
  - `flatPaddedCutoff` feeds `lowPass` → `MultiOrderFilter.create(series,
    lowPassCoefficients(cutoff, sampleRate, order))`
    (`lowPass` in `TemporalFeatures`). `lowPassCoefficients`
    in `TemporalFeatures` is a windowed-sinc composite
    (`sin(...)/k`, Hamming `cos(...)` window) over the cutoff curve, which is
    itself `buildVolumeEnvelopeCurve(filterAdsr...).multiply(filterPeak)` — another
    ADSR composite (`buildBatchedSssChainPlacedFromScalars` in
    `BatchedPatternRenderer`).
- `MultiOrderFilter.getScope` runs a
  `Repeated` loop `i = 0 .. filterOrder` per output sample, and **inside the
  loop body** reads both the input series (`input.getValueAt(index)`) and the
  coefficient (`coefficients.getValue(kernel(), i)` on the per-sample branch).
  Because both operands are inline composites,
  the compiler re-emits the entire gather-and-envelope expression **`filterOrder + 1`
  times per output sample** — 41 times for the production order-40 filter.

So each output sample pays 41× the cost of: three fractional-lerp source
gathers, three per-layer ADSR envelopes, the filter-cutoff ADSR envelope, and
the windowed-sinc evaluation. That is the 4× regression.

`MultiOrderFilter` already *knows* this shape: `perSampleTimeVarying`
in `MultiOrderFilter` is set when the coefficient bank is
`[samples, taps]` with one row per output sample, which is exactly what a cutoff
*curve* produces. The constructor and `create` classify the bank correctly;
this is the correct per-sample FIR that commit
`2b1b38b08` restored and that **must stay**.

### 1.2 Why the fix is correct and must stay

Before `2b1b38b08`, `MultiOrderFilter.create` mis-read the `[samples, taps]`
cutoff bank as `[channels, taps]` and collapsed the filter to its centre tap
(≈ identity). `BatchedSssFromScalarsTest` and `MultiOrderFilterConvolutionTest`
pin the per-sample FIR against a double-precision host oracle (the collapsed
filter produced ≈ 0.14 RMS error against ≈ 6e-7 for the correct filter). Both
pass on current HEAD (see §3). Nothing in this plan changes the FIR's math,
tap count, or per-sample semantics — only *when* its inputs are evaluated.

### 1.3 The percussion path has a DIFFERENT structure

This is important and partially corrects the diagnosis recorded in task
d9a6a875. The percussion dispatch

`BatchedPatternLayerRenderer.dispatchWindowPercussion` →
`BatchedPatternRenderer.percDispatch` → `buildBatchedPercussionChainPlaced`

has **no FIR stage at all**: it is resample + (optional wet volume envelope) +
`scatterAddFlat`. There is no `filterVolume2D`, no `MultiOrderFilter`, no
per-tap loop. The per-tap re-evaluation that slows the SSS path **cannot** occur
on the percussion path.

Therefore the 600 s timeout in `AudioSceneMultiGenomeTest#multiGenomePatternRender`,
whose captured stack happens to sit in `dispatchWindowPercussion →
accumulateBatchedOutput`, is best explained not by percussion being slow in
itself but by the **melodic SSS dispatches dominating total render time across
100 genomes** — the single stack snapshot at the 600 s mark is wherever the last
tick's thread happened to be parked, not proof that percussion is the
bottleneck. `AudioSceneMultiGenomeTest` renders a 100-genome population with
melodic channels, and each melodic window pays the 41× FIR cost. Fixing the SSS
path is expected to bring total render time back under 600 s.

Phase 2 verifies this explicitly rather than assuming it. If, after the SSS fix,
the CUDA lane still times out with the thread genuinely in a percussion
dispatch, that is a **separate** cause (candidate: per-genome compile / shape
churn, which is the hypothesis in the older backlog task 944c8592) and gets its
own follow-up; it is not solved by the FIR materialization and must not be
conflated with it.

### 1.4 Relationship to the prior plan — this supersedes its direction

`PLAN-20261205-batched-fir-input-materialization.md` (tracker
`7c5c3cd0-e5b1-4b37-a03d-adb30f97b285`, marked `completed`) was the first plan for
this same master-blocker — the same `sustainedBatchedDispatch` timeout and the same
per-tap re-evaluation root cause. Its implementation (PR #1247) added the
`MultiOrderFilter.optimize` / `isIsolationTarget` mechanism described in Candidate B
below and briefly compiled `sssDispatch` through the optimizer, but that optimizer
route proved non-viable for `sssDispatch` (the compile blow-up and per-evaluation
memory growth documented in Candidate B and recorded in the `sssDispatch` javadoc),
so the dispatch was reverted to a plain `producer.get()` and the mechanism is now
dormant. The blocker it targeted is therefore still open — which is why tasks
`1f3e865d` / `d9a6a875` exist and this plan proposes the renderer-owned-buffer
direction (Candidate A) instead. The practical consequence for the owner: the
optimizer direction has been **tried, not left untried**, despite PLAN-20261205's
`completed` status, which predates the revert.

---

## 2. Candidate fixes and trade-offs

The reference shape used for all footprints below is the task's measured case:
`bucketN = 64` notes, `targetLength = 4096` frames, `filterOrder = 40`
(`padHalf = 20`, `paddedNoteSize = 4136`), so
`paddedTotal = 64 × 4136 = 264704` samples and the coefficient bank is
`[264704, 41]` — exactly the `(264704, 41)` intermediate the task reported the
optimizer isolating.

### Candidate A — renderer-owned materialized buffers, reused across ticks (recommended)

Split `sssDispatch` into two (A1) or three (A2) compile-once stages, all owned
by `BatchedPatternRenderer`, all sized to the renderer's fixed shape, all reused
every tick, all released in `destroy()`:

1. **Materialize stage(s):**
   - *A1:* one kernel produces the merged, padded audio into a renderer buffer
     `[paddedTotal]`, and the per-sample cutoff curve into a renderer buffer
     `[paddedTotal]`. (These can be one kernel writing two outputs or two small
     kernels; either batches into one command-buffer commit.)
   - *A2:* additionally a kernel expands the cutoff buffer into the full
     `[paddedTotal, filterOrder+1]` coefficient-bank buffer via
     `lowPassCoefficients`.
2. **FIR + scatter stage:** `MultiOrderFilter` reads the *materialized* audio
   buffer as its series and the *materialized* cutoff (A1) or coefficient bank
   (A2) as its coefficients, then `scatterAddFlat` places and sums. Because the
   operands are now constant leaves, the per-tap loop reads buffer memory instead
   of re-emitting the upstream composite.

**Memory footprint per renderer shape (allocated once, reused every tick):**

| | buffers | reference shape |
|---|---|---|
| A1 | `2 × paddedTotal` doubles | ≈ 4.2 MB |
| A2 | `(filterOrder+3) × paddedTotal` doubles | ≈ 91 MB |

A2's `(filterOrder+3)` counts A1's audio and cutoff buffers plus the
`[paddedTotal, filterOrder+1]` bank: the materialize stage still produces the
cutoff buffer, and the bank-expansion kernel reads it (step 1, A2 above), so the
cutoff buffer persists alongside the bank rather than being subsumed by it. If a
future implementation produced the bank directly from scalars without a
persistent cutoff buffer, the footprint would drop to `(filterOrder+2) ×
paddedTotal` (≈ 89 MB); the plan assumes the simpler A1-plus-bank layout.

Both are **bounded** — one allocation per distinct renderer shape, reused across
all 3000+ ticks — which is the decisive difference from Candidate B (see below).
The existing source/scalar buffers are already renderer-owned on exactly this
basis (`sssSources`, `sssScalars`, freed in `destroy()`); the new buffers slot
into the same lifecycle.

**Ownership / freeing:** `BatchedPatternRenderer` allocates the buffers lazily in
`sssDispatch(layers)` (as it already does for `sssScalars`/`sssSources`) and
adds them to the `releases` list in `destroy()`. The renderer is JVM-shared and
`dispatchWindow` already holds the renderer monitor from the first buffer write
through `accumulateBatchedOutput`, so the materialize and FIR stages run under
the same lock with no new concurrency surface.

**Backend behaviour:**
- *Native (CPU):* straightforward; the extra kernel is plain. This is the lane
  `BatchedRealtimeTickTest#sustainedBatchedDispatch` runs on and the one that
  reproduced the timeout locally (§3).
- *OpenCL / Metal / CUDA:* each dispatch becomes 2 (A1) or 3 (A2) kernel
  launches per tick instead of 1. The launch overhead is negligible against the
  41× compute saved. The materialize stage writes contiguous buffers and
  batches into one command-buffer commit (the same pattern `clearSssSources`
  already uses to avoid per-layer commits).
  No per-eval allocation on any backend — the win that matters on Metal/CUDA,
  where the reverted optimizer path exhausted device memory.

**Cost:** more application-level kernel structure; the chain is no longer a
single fused kernel. The `sssDispatch` javadoc argues the single fused kernel is
fastest — that argument is exactly what the measurement in Phase 1 must settle,
because it predates the per-sample FIR becoming a real 41-tap filter.

### Candidate B — `MultiOrderFilter` declares its inputs isolated; compile via `Process.optimized`

This mechanism **already exists in the tree** (merged from
PLAN-20261205 / PR #1247): `MultiOrderFilter.optimize(ProcessContext, Process)`
isolates the non-destination children of a
`perSampleTimeVarying` filter, so `Process.optimize` materializes the
repeatedly-read series and coefficients at a kernel boundary. It is a sanctioned
per-child optimizer hook (the default `ParallelProcess` behaviour is
`isolate(process.optimize(ctx))`), not a manual-isolation violation.

It is **dormant for `sssDispatch`** because `sssDispatch` compiles with plain
`.get()`. PR #1247 compiled `sssDispatch` through `Process.optimized(...)`, and the
reshape-wrapped FIR input isolated cleanly there. The route was reverted on master
by commit `bbed8195e` for a different reason: the optimizer also isolated every
large constant index table the envelope and placement stages derive from
`integers(...)` (the materializable-constant rule of
`TraversableExpressionComputation`), **once per consumer**, with each consumer
kernel evaluating and holding its own copy (≈ 135 isolations and 200 constant
buffers per renderer), and its depth-target strategy split the deep envelope
expressions into further kernels. Measured on Metal for one 64-note, 4096-frame
dispatch: 15–24 ms per evaluation optimized against 3–4 ms fused, and 216 MB of
constants allocated on the first evaluation; per-genome device memory peaked at
several× that of the fused form. The `sssDispatch` javadoc records the same.

**Trade-off:** conceptually the cleanest placement (the filter declares its own
materialization need), but **not usable as-is**: the optimizer's isolation of the
`integers()`-derived constants is per consumer and the buffers it isolates are
its own rather than the renderer's, which is unbounded exactly where Candidate A
is bounded. Making B viable needs a framework change so the optimizer does not
re-materialize shared constant tables per consumer and backs isolated
per-sample-FIR inputs with reused buffers. That is a larger, compute-layer change
than this master-blocker should carry.

**Footprint:** as observed on Metal, 216 MB of constants on the first evaluation
of one dispatch and per-genome device memory peaking at several× the fused form.
Not acceptable for the real-time lane.

### Why A over B

A keeps the kernel-boundary decision where the renderer already manages buffer
lifecycle and reuse, is bounded in memory on every backend, and does not depend
on changing how the optimizer isolates constants. B is the better *design* but
is blocked on that framework change and has no reuse story; it should remain the
dormant mechanism it is until that is addressed independently.

---

## 3. Measurement

### 3.1 Current-HEAD baseline measured in this planning job

Host: aarch64 CPU-only Linux docker (native backend) — the only backend
available in this environment. Seed/shape as the tests define them.

| test | result on current HEAD |
|---|---|
| `BatchedSssFromScalarsTest` | **PASS** (1/1) — per-sample FIR correct |
| `MultiOrderFilterConvolutionTest` | **PASS** (9/9) — FIR convolution correct |
| `BatchedRealtimeTickTest#batchedTickByTickMatchesPerNote` | **PASS**: `perNote ≈ 35.7 ms / 3 ticks` (≈ 11.9 ms/tick), `batched ≈ 218.2 ms / 3 ticks` (`perTickBatched = 72.7 ms`), split `gather ≈ 0.03 ms / marshal ≈ 21.0 ms / eval ≈ 197.0 ms` over 3 ticks → **eval ≈ 65.7 ms/tick dominates**; equivalence `relative = 0.013 < 0.05` |
| `BatchedRealtimeTickTest#sustainedBatchedDispatch` | **TIMES OUT at 300 s** — reproduces the master-blocking failure on this host |

Two facts fall straight out of this baseline:
- The batched path is **slower than the per-note path it replaces**
  (72.7 ms vs ≈ 11.9 ms/tick), and the cost is almost entirely in **kernel
  evaluation**, not gather/marshal — consistent with the per-tap re-evaluation
  being the cause rather than host marshalling.
- `sustainedBatchedDispatch` reproduces the timeout here, so the leading option
  can be validated for *direction* on this host even though the absolute
  real-time budget is calibrated for the Apple / CI hosts.

The authoritative A/B numbers remain those recorded in task 1f3e865d (Apple
host, native driver, same test/seed): pre-fix `MultiOrderFilter`
`avgPerTick = 10.1 ms`, sustained loop 32.9 s; current master
`avgPerTick = 40.5 ms`, sustained loop 123.6 s; CI pre-fix master logged
`avgPerTick ≈ 42–47 ms`.

### 3.2 Prototype measurement — Phase 1 gate (not done in this planning job)

This planning job did **not** build the Candidate A prototype: it is substantial
kernel-structure work, it is explicitly not to be committed here, and an
absolute real-time-budget number is only meaningful on a representative host
(Apple native, or the CI CPU-media and CUDA-media lanes), not on this aarch64
CPU docker host. The prototype-and-measure step is therefore a **Phase 1
acceptance gate**, with this protocol:

1. Implement Candidate A1 behind a local toggle (no committed flag).
2. On one fixed host and seed, run `BatchedRealtimeTickTest` on current master
   and on the prototype back-to-back; report `avgPerTick`, `max`, the
   first/last-decile drift, and the sustained-loop wall time from
   `sustainedBatchedDispatch`, plus `perTickBatched` from
   `batchedTickByTickMatchesPerNote`.
3. Target: `avgPerTick` back to the pre-fix ≈ 10 ms class on the Apple host
   (equivalently under the `BUFFER / sampleRate` ≈ 92.88 ms budget on the CPU
   media lane with comfortable margin), with equivalence RMS still < 0.05.
4. If A1 does not clear the budget with margin because per-tap sinc arithmetic
   still dominates, measure A2 and compare the memory footprint against the
   win.

Use only bounded runs: `-Dtest=BatchedRealtimeTickTest`,
`-Dtest=BatchedSssFromScalarsTest`, `-Dtest=MultiOrderFilterConvolutionTest`.

### 3.3 Phase 1 result — Candidate A1 implemented and measured

Candidate A1 is implemented in `BatchedPatternRenderer.sssDispatch` as one
compile-once `OperationList` of three assignments: the merged padded audio into a
renderer-owned `[paddedTotal]` buffer, the padded cutoff curve into a second
`[paddedTotal]` buffer, then the FIR + volume + scatter over those two buffers into a
renderer-owned `[targetLength]` window. All three buffers are released in `destroy()`.
The fused builders (`buildBatchedSssChainPlacedFromScalars` and the others) are
unchanged in behaviour; they share the same private stage builders.

Measured back-to-back on one Apple host, native driver (`AR_HARDWARE_DRIVER=native`),
`BatchedRealtimeTickTest`, same seed:

| | master | A1 |
|---|---|---|
| `sustainedBatchedDispatch` `avgPerTick` (3000 ticks) | 31.4 ms | **12.4 ms** |
| `sustainedBatchedDispatch` `max` | 191.8 ms | 177.8 ms |
| `batchedTickByTickMatchesPerNote` `perTickBatched` | 13.5 ms | **5.3 ms** |
| equivalence `relative` (limit 0.05) | 0.0014 | 0.0023 |

On the default backend of the same host (GPU), A1 measured `avgPerTick` 4.7 ms.
`avgPerTick` is back in the pre-fix ≈ 10 ms class and at ≈ 13 % of the 92.88 ms
budget, so per-tap sinc arithmetic does not dominate and **Phase 3 (A2) is not
triggered**. `AudioSceneMultiGenomeTest#multiGenomePatternRender` passed on the same
host (default backend) with all 100 genomes in 94.7 s against its 600 s limit.

Correctness is pinned by `BatchedSssFromScalarsTest#testSssDispatchMatchesReference`,
which drives the production dispatch through its bound buffers on two consecutive
ticks against the double-precision host reference (difference RMS ≈ 3.3e-6), and
checks the materialized buffers' pad zones and their release on `destroy()`.

---

## 4. Recommendation

**Candidate A1** — materialize the merged padded audio and the per-sample cutoff
curve into renderer-owned buffers inside `BatchedPatternRenderer`, reused across
ticks, and run the FIR + scatter over those buffers — with **A2 held in
reserve** if Phase 1 shows per-tap sinc arithmetic still over budget. This is
bounded in memory on every backend (≈ 4.2 MB per shape for A1), reuses the
renderer's existing buffer-lifecycle machinery, and does not depend on the
per-consumer constant isolation that blocks Candidate B.

The two owner decisions restated: **(1) A1 vs A2 granularity** (recommend A1,
measure, escalate to A2 only if needed); **(2) placement in
`BatchedPatternRenderer`** (recommended) rather than reviving the dormant
`MultiOrderFilter.optimize` + `Process.optimized` path.

---

## 5. Implementation phases and acceptance criteria

### Phase 0 — Reproduce and baseline (no production change)
- Confirm the §3.1 baseline on the target measurement host; capture `avgPerTick`
  and sustained-loop time on current master for the chosen host/seed.
- **Acceptance:** `sustainedBatchedDispatch` reproduces the over-budget /
  timeout behaviour on the measurement host; both correctness tests pass on
  current HEAD.

### Phase 1 — Candidate A1 in `BatchedPatternRenderer`
- Add renderer-owned materialize buffers (`[paddedTotal]` audio, `[paddedTotal]`
  cutoff), allocated lazily in `sssDispatch(layers)`, released in `destroy()`.
- Split `sssDispatch` into a compile-once materialize stage and a compile-once
  FIR + scatter stage reading the materialized buffers; keep the whole thing
  under the existing renderer monitor. No change to `MultiOrderFilter` math, tap
  count, or per-sample semantics.
- Prototype-measure per the §3.2 protocol (the Phase 1 gate).
- **Acceptance:**
  - `BatchedRealtimeTickTest#sustainedBatchedDispatch` passes within its
    real-time budget on the **CPU media lane**.
  - `BatchedSssFromScalarsTest` and `MultiOrderFilterConvolutionTest` still pass
    (per-sample FIR unchanged and correct).
  - Device memory stays bounded across the sustained loop (no climb toward the
    `Memory max reached` ceiling the optimizer path hit).

### Phase 2 — Verify the percussion / multi-genome CUDA lane
- Confirm on the CUDA media lane that
  `AudioSceneMultiGenomeTest#multiGenomePatternRender` passes once the SSS path
  is fixed, validating §1.3 (that the 100-genome timeout was dominated by
  melodic SSS cost, not by the FIR-free percussion path).
- If the CUDA lane still times out with the thread genuinely in a percussion
  dispatch, file a separate follow-up (per-genome compile / shape churn, cf.
  944c8592) — do **not** extend this change to chase it.
- **Acceptance:** `AudioSceneMultiGenomeTest#multiGenomePatternRender` passes on
  the **CUDA media lane**. If it passes, 944c8592 (the older intermittent report
  of the same failure) can be closed by the same change.

### Phase 3 — Escalate to A2 only if Phase 1 falls short
- If and only if Phase 1 measurement shows per-tap sinc arithmetic still over
  budget, add the `[paddedTotal, filterOrder+1]` coefficient-bank buffer and
  feed it to the filter as materialized coefficients; re-measure and weigh the
  ≈ 91 MB-per-shape footprint against the win.
- **Acceptance:** same three criteria as Phase 1, now cleared with A2.

### Global acceptance (all tasks)
- `BatchedRealtimeTickTest#sustainedBatchedDispatch` passes within its real-time
  budget on the CPU media lane (closes 1f3e865d).
- `AudioSceneMultiGenomeTest#multiGenomePatternRender` passes on the CUDA media
  lane (closes d9a6a875; likely closes 944c8592).
- `BatchedSssFromScalarsTest` and `MultiOrderFilterConvolutionTest` pass — the
  per-sample FIR fix from `2b1b38b08` is preserved exactly.

---

## 6. Open questions and risks for the owner

None of these block the decision in §0, but each should be weighed alongside it:

- **The measurement that recommends A1 over A2 has not been taken on a
  representative host.** The §3.1 baseline comes from an aarch64 CPU docker host,
  which reproduces the *direction* of the regression but not the absolute
  real-time budget, which is calibrated for the Apple / CI lanes. The §3.2 Phase 1
  gate is therefore a real dependency: "A1 is expected to be sufficient" is an
  expectation, not a measured result, until that gate runs on the CPU-media (and,
  for Phase 2, CUDA-media) lane. If A1 does not clear the budget, the decision
  escalates to A2 and its ≈ 91 MB-per-shape footprint (Phase 3).
- **Candidate B stays blocked on the optimizer's constant isolation.** Reviving the
  `MultiOrderFilter.optimize` / `Process.optimized` path needs the optimizer to
  stop isolating the `integers()`-derived constant index tables once per consumer
  and to back isolated per-sample-FIR inputs with reused buffers. That is not in
  scope here; if it is addressed independently, the A-vs-B trade-off is worth
  revisiting, because B is the cleaner placement.
- **`PLAN-20261205-batched-fir-input-materialization.md` is marked `completed`
  while the blocker it targeted is still open.** As §1.4 records, that plan's
  optimizer route (PR #1247) was reverted, leaving `sssDispatch` on a plain
  `producer.get()` and the per-tap re-evaluation in place. Correcting another
  plan's status is out of scope for this branch, but the owner may want to do so:
  a `completed` plan for an unsolved blocker is easy to mistake for a solved
  problem.
