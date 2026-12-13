---
status: completed
created: 2026-12-05
closed: 2026-12-05
tracker: [7c5c3cd0-e5b1-4b37-a03d-adb30f97b285]
---

# Materialize the batched per-sample FIR input once instead of recomputing it per tap

Plans tracker task **7c5c3cd0-e5b1-4b37-a03d-adb30f97b285** —
*"Master-blocking: BatchedRealtimeTickTest#sustainedBatchedDispatch times out on
CPU media (per-sample FIR recomputes input per tap)"* — in the release currently
under development (the `common` version in the root `pom.xml`).

## Motivation

`org.almostrealism.music.pattern.BatchedRealtimeTickTest#sustainedBatchedDispatch`
times out on the CPU-media lane (x64, native, linux; `test-media` shard of
`studio/music`), and has done so on every master `Build-and-Test` run whose change
set exercises that shard since commit `c271ceaac1f0` (2026-12-04). The failure is a
deterministic performance timeout, not a flake: the test issues
`SUSTAINED_TICKS = 3000` consecutive batched dispatches of a populated note window
(`BUFFER = 4096`) and asserts that the mean per-tick cost stays under the real-time
budget (`BUFFER / sampleRate` ≈ 93 ms). The 300 s test timeout means the fused
batched dispatch now averages more than ~100 ms/tick on that runner. Because master
runs are never retried, the lane stays red.

The slowdown was introduced — correctly — by the per-sample FIR fix (2026-11-22,
*"Check batched SSS paths against a double reference; fix per-sample FIR"*). Before
it, a per-sample time-varying `[samples, taps]` coefficient bank was misread as
`samples` one-sample channels, collapsing the FIR window to its centre tap; that fix
made `MultiOrderFilter` a genuine time-varying `[samples, taps]` filter again. That
fix is correct and **must not be reverted** — it is pinned by
`MultiOrderFilterConvolutionTest` and `BatchedSssFromScalarsTest`. The regression to
repair is purely a *performance* one in how the fused batched render path feeds the
filter, not in the filter's numerics.

## Root cause (confirmed in code)

Two facts combine:

1. **The per-sample FIR reads its input once per tap.** In
   `MultiOrderFilter.getScope` (`compute/time`,
   `org.almostrealism.time.computations.MultiOrderFilter`), the single-channel branch
   emits a `Repeated` loop over `i = 0 .. filterOrder` whose body reads
   `input.getValueAt(index)` (with `index = kernel + i - filterOrder/2`). The loop body
   contains the input read once in the generated source, but the loop runs
   `filterOrder + 1` times at runtime, so the input expression is evaluated that many
   times per output sample.

2. **The batched render path feeds that FIR an inlined composite, and compiles it
   without optimization.** In `BatchedPatternRenderer.filterVolume2D`
   (`engine/audio`), the FIR's `series` argument is
   `lowPass(traverseEach(flatPaddedAudio), flatPaddedCutoff, sampleRate, filterOrder)`
   where `flatPaddedAudio` is a `reshape(pad(...))` of the merged resample + layer-envelope
   chain — an uncompiled composite producer, not a materialized buffer. The batched
   dispatch is then compiled in `BatchedPatternRenderer.sssDispatch` with a plain
   `producer.get()`, chosen **deliberately** (its comment: *"Plain get() (not
   Process.optimized) is used deliberately: the chain's reshape nodes trip the
   optimizer's isolation pass, and the compile-once win comes from caching this
   Evaluable, not from graph optimization."*).

`Producer.get()` does not optimize (per the project compile discipline:
`Producer.get()` and `Producer.evaluateExplicit()` skip `Process.optimize`). With no
optimization pass, nothing is isolated, so the resample + envelope chain is inlined
into the FIR kernel and re-evaluated inside the 41-iteration tap loop for every output
sample. With `MultiOrderFilterEnvelopeProcessor.filterOrder = 40` (41 taps), that
multiplies the per-sample cost of the whole upstream chain by roughly the tap count —
the ~4× net slowdown that pushes the sustained run over the real-time budget on the
media runner.

This is exactly the "family (c): the failing graph never goes through
`Process.optimize`" shape already catalogued for the refraction expression blow-up
(`docs/plans/PLAN-20261123-refraction-expression-size-blowup.md`): the fix is to make
the graph materialize the repeatedly-read input at a kernel boundary, which only
`Process.optimize` may decide (via `isIsolationTarget`) — never a hand-written
`isolate()` or a manual graph split.

## Scope

In scope:

- A change to how the batched SSS render path (`BatchedPatternRenderer`, with its FIR
  construction in `filterVolume2D` and compile site in `sssDispatch`) and/or the
  per-sample `MultiOrderFilter` cause the FIR's input series to be **computed once
  into a buffer** and read from there by the time-varying convolution, instead of
  inlined and recomputed per tap. The boundary must be placed by `Process.optimize`
  through an `isIsolationTarget` declaration — not by a graph-building `isolate()` /
  `Process.isolated(...)` call and not by a manual hand-split.
- Resolving whatever made the reshape-heavy chain *"trip the optimizer's isolation
  pass"* so that the chosen approach does not reintroduce the first-compile slowness the
  current `producer.get()` was avoiding (the dispatch Evaluable is cached and reused
  every tick, so a one-time compile cost is acceptable only if bounded — see open
  questions).
- A backend-independent regression test proving the input chain is evaluated once per
  output sample rather than per tap.

Out of scope (name as dependencies / follow-ups, do not widen):

- Reverting or altering the per-sample FIR numerics from 2026-11-22.
- Any change to `MultiOrderFilter`'s multi-channel branch or to the centre-tap /
  trailing-dimension tap-count detection.
- A general rewrite of the FIR into a different convolution formulation, or kernelizing
  other stages of the batched chain for speed. If the evidence shows the proper fix
  needs a *new, generic* optimizer rule (see open questions), that rule is a dependency
  to size separately, not something to bolt on here.

## Approach

Investigation-first, per CLAUDE.md Rule 3b ("is this graph being optimized?") and the
refraction precedent.

1. **Profile the compiled dispatch to confirm the mechanism, not assume it.** Wire a
   small profiled reproduction of the batched SSS dispatch (or reuse an existing
   `OperationProfile` from a `BatchedSssFromScalarsTest` / `BatchedRealtimeTickTest`
   run) and read the generated kernel source and argument bindings with
   `ar-profile-analyzer` (`get_source`, `list_children`). Confirm that the resample +
   envelope chain appears **inside** the FIR tap loop body (recomputed per tap) and
   record the per-tap cost and tap count as the measurable "before".

2. **Make the FIR's input a kernel boundary via the optimizer.** The repeatedly-read
   input must be computed once into a buffer that the convolution gathers from. Because
   isolation is decided only by `Process.optimize` — `ParallelProcess.optimize(ctx,
   child)` isolates a child only when `child.isIsolationTarget(ctx)` is true (or an
   explicit target matches) — the dispatch has to reach the optimizer for this to take
   effect. The implementation session must choose, with profiling evidence, between:

   - **(A) Compile the batched dispatch through the optimizing entry point**
     (`Process.optimized(producer).get()` / `evaluate()`) instead of the bare
     `producer.get()` in `sssDispatch`, and ensure the resample/envelope input of the
     per-sample FIR is isolated by the optimizer. This is the family-(c) fix and is the
     most idiomatic: it keeps the kernel-boundary decision in the optimizer. It requires
     diagnosing and fixing the reshape-node behaviour the current comment blames for the
     "tripped isolation pass" — that slowness is itself a graph symptom to fix at its
     source (per *"Generated code is a symptom; fix the expression that produced it"*),
     not a reason to keep skipping optimization. The compiled Evaluable is still cached
     once per shape, so a bounded one-time optimize cost is acceptable.

   - **(B) Have a computation declare `isIsolationTarget` so only the FIR input is
     materialized.** If running the whole chain through the full optimizer is too costly
     even after (A)'s diagnosis, the narrower expression is: the input feeding a
     per-sample time-varying `MultiOrderFilter` (read `filterOrder + 1` times by a
     runtime index) exhibits the same *structural* blow-up as a large constant read by
     index, which `TraversableExpressionComputation` isolates above
     `isolationConstantSizeThreshold` (isolation-patterns case 5). The analogy is to the
     shape of the problem, not to the existing rule: that rule fires only for a
     **constant** computation (no runtime inputs), and the FIR input here *does* have
     runtime inputs (the per-layer source buffers and scalars), so
     `isolationConstantSizeThreshold` does not cover it. Approach B therefore needs a
     *new* isolation criterion — an `isIsolationTarget` declaration on the right
     computation, reached by a minimally-scoped optimize of the dispatch — rather than
     the existing constant threshold. The implementation must settle **which**
     computation owns that declaration — see open questions — and must not reach around
     the optimizer.

   Whichever is chosen, the boundary placement stays in `Process.optimize`; no
   graph-building `isolate()` and no manual split (enforced by
   `.claude/hooks/block-manual-isolation.py` and `CodePolicyViolationDetector`).

3. **Pin with a backend-independent regression test.** The failing lane's *timing* is
   x64 CPU-media and cannot be reproduced on the aarch64 implementation host (see
   dependencies), so correctness of the fix must be provable without that runner. Add a
   test (most naturally in `engine/utils`'s
   `MultiOrderFilterConvolutionTest`, or an `engine/audio` batched-SSS test) that
   builds a per-sample time-varying FIR over an input chain instrumented to be countable
   (for example a composite whose evaluation count or emitted read count is observable),
   and asserts the input is read **once per output sample, not once per tap** — a
   structural property, independent of wall-clock and backend. Prefer asserting on the
   compiled operation structure / read count over asserting on timing.

4. **Keep the existing correctness pins green.** Re-run `MultiOrderFilterConvolutionTest`
   and `BatchedSssFromScalarsTest` to confirm the time-varying per-sample numerics are
   unchanged, and `BatchedSssChainTest` / `BatchedRealtimeTickTest#batchedTickByTickMatchesPerNote`
   for the batched path agreement. None of these may be weakened.

Primary files involved:

- `compute/time/src/main/java/org/almostrealism/time/computations/MultiOrderFilter.java`
  — the per-sample `getScope` tap loop; candidate site for an `isIsolationTarget`
  declaration (approach B).
- `engine/audio/src/main/java/org/almostrealism/audio/BatchedPatternRenderer.java`
  — `filterVolume2D` (FIR construction) and `sssDispatch` (the deliberate `producer.get()`
  compile site; candidate for approach A).
- `engine/audio/src/main/java/org/almostrealism/audio/filter/MultiOrderFilterEnvelopeProcessor.java`
  — `filterOrder`/`filterPeak`, for the tap-count context.
- Regression test home: `engine/utils/.../MultiOrderFilterConvolutionTest.java` and/or
  `engine/audio/.../BatchedSssFromScalarsTest.java`.

## Success criteria

A reviewer can confirm the task is done when:

- The compiled batched SSS dispatch evaluates the resample + layer-envelope input chain
  **once per output sample**, not once per FIR tap — demonstrated with
  `ar-profile-analyzer` on the generated kernel source (the input chain no longer
  appears inside the tap loop, or the input is bound as a materialized buffer argument)
  and captured as a before/after in the implementation notes.
- A new backend-independent regression test asserts that structural property and fails
  against the pre-fix graph.
- `MultiOrderFilterConvolutionTest` and `BatchedSssFromScalarsTest` still pass unchanged
  (per-sample time-varying correctness preserved), as do `BatchedSssChainTest` and
  `BatchedRealtimeTickTest#batchedTickByTickMatchesPerNote`.
- No graph-building `isolate()` / `Process.isolated(...)` call and no manual hand-split
  is introduced; the build validator (`checkstyle`, `code_policy`) passes and the
  manual-isolation hook does not fire.
- On the x64 CPU-media CI lane, `BatchedRealtimeTickTest#sustainedBatchedDispatch`
  completes within its 300 s budget with `avgPerTick < BUFFER / sampleRate` and no
  fallback — confirmed by a green `test-media` shard on master (the lane this session
  cannot reproduce locally).

## Dependencies and open questions

- **Verification platform.** The timing failure is only reproducible on the x64
  CPU-media (native, linux) runner; the master-fix / implementation host is aarch64
  CPU-only, so the wall-clock assertion in `sustainedBatchedDispatch` cannot be
  reproduced in-session. This is why the plan's primary proof is the backend-independent
  structural test plus the profile evidence; the end-to-end timing confirmation is the
  CI `test-media` shard's job. No FlowTree node label reproduces that runner, so **no
  `*-workstream.yaml` is written** — the implementation and its structural verification
  run anywhere; only the final timing confirmation waits for CI. The approver should be
  aware the green CPU-media lane is the last gate and is not observable from the
  implementation session.
- **Where the `isIsolationTarget` declaration belongs (approach B).** Isolation is
  decided on the *child* (the input), but the knowledge that the input is read
  `filterOrder + 1` times lives in `MultiOrderFilter`. The implementation must settle
  whether (i) the SSS dispatch running through the optimizer lets the existing
  scoring/depth strategies isolate the input without any new declaration (approach A
  alone), or (ii) a new, explicitly-scoped rule is needed so that an input read multiple
  times by a runtime index is materialized — analogous to the existing constant
  materialization in `TraversableExpressionComputation`. If (ii), decide whether that
  rule is generic (belongs in the optimizer / the input computations) or specific to the
  per-sample FIR, and confirm it does not regress other lanes that use `MultiOrderFilter`
  across audio. This is the genuinely owner-sized decision the task flags.
- **The reshape-isolation slowness (approach A).** The current `producer.get()` exists
  because the chain's reshape nodes *"trip the optimizer's isolation pass"*. Before
  switching to `Process.optimized`, the implementation must reproduce and bound that
  slowness and fix it at its source rather than accept it; if it proves to be a separate
  large defect in the optimizer's handling of reshape nodes, file it as a dependency task
  rather than widening this one.
- **Possible split.** If diagnosis shows (A) requires a non-trivial optimizer fix for
  reshape handling, this task naturally splits into: (1) the reshape-isolation optimizer
  fix (dependency), and (2) this performance fix that then compiles the dispatch through
  the optimizer. The approver should decide whether to sequence them or pursue the
  narrower approach (B) first.

## Estimated complexity

**Medium.** The change is localized to two or three files, but the correct fix is a
careful expression-graph / optimizer decision (isolation placement without
reintroducing compile-time cost), and end-to-end timing confirmation depends on a CI
lane the implementation session cannot run — so the work leans heavily on profiling
evidence and a structural regression test rather than a quick local pass/fail.
