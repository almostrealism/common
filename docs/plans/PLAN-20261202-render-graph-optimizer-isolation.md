---
status: in-progress
created: 2026-12-02
closed:
tracker: [532b9a28-190d-4c89-9efa-85a219aa36c1, 80b892da-f079-456c-b7e3-059bbed7db65]
---

# Let the optimizer isolate rendering-graph nodes so a refractive sphere renders the floor

**Category:** Code Quality (correctness), with a general optimizer-robustness payoff

## Motivation

`ReflectionRefractionRenderTest#refractiveSphereShowsFloor` (`engine/render`) is still
`@TestProperties(knownIssue = true)`: the engine ships no asserting refraction render test. Three
consecutive cycles have walked down this path:

1. The argument-reset traversal was memoized (PR #1001) — the compile no longer times out.
2. The next wall, `ExpressionException: Large expression not improved by simplification`, was
   diagnosed on PR #1036 to root-cause family (c): `LightingEngineAggregator.evaluate`, in its
   kernel-mode host selection, compiles the chosen engine's colour through the **unoptimized**
   `best.get().evaluate(args)`. Without `Process.optimize`, the shared refraction sub-graph (the exit
   ray feeds the ranked-choice rank twice through `greaterThan(rank, e, rank.minus(), ...)` and the
   colour once) is inlined once per reader, and the expression exceeds `ScopeSettings.maxNodeCount`.
   This is exactly the failure the root `CLAUDE.md` describes under "Optimization before evaluation".
3. Switching that call to the optimizing `evaluate(args)` removes the expression-size throw, but the
   optimizer then **crashes before scope generation**, because three rendering-graph node types do
   not participate correctly in `Process.optimize`. That is the defect this plan fixes.

The three gaps, each verified on `master` while writing this plan:

- **`ProducerWithRankAdapter`** (`compute/algebra`, `org.almostrealism.algebra.computations`) is a
  `Producer` but not a `Process`. `ComputationBase.getChildren()` maps each input through
  `Process.asProcess`, which wraps a non-`Process` in a `Process.of(...)` shell that is not a
  `Producer`, and `PackedCollectionSubset.generate` — which
  casts its children back to `Producer` — throws `ClassCastException`. (Example: the
  `ShadableIntersection` normal.)
- **`GeneratedColorProducer`** (`domain/color`) presents its wrapped producer's children through
  `getChildren()` but inherits `generate(...)` from `CollectionProducerComputation`, which throws, and
  its inherited `isolate()` returns a `Process.of` shell rather than a usable producer.
- **The zero default of the ranked-choice selection.** `RankedChoiceEvaluableForMemoryData.getClosestChoice`
  seeds `best` with `zeros(...)`. `ProcessOptimizationStrategy.generate(parent, children, true)` bulk
  isolates every child through `parent.isolate(child)` → `Process.isolationPermitted`, so the zeros is
  isolated, and `CollectionZerosComputation.isolate()` throws "A zeros computation must never be
  isolated". That invariant is deliberate (it was restored to fix the upsample compile timeout) and
  must stay. `SingleConstantComputation.isolate()` already answers the same question differently — it
  returns `this` — so the platform has two inconsistent answers to "what does bulk isolation do with a
  constant leaf?".

The first two are interface-honesty defects (a type that sits in a `Process` tree must be a
well-behaved `Process`); the third is an optimizer-core defect (bulk isolation must not ask a
constant to become its own kernel). None is specific to rendering: any graph that routes a
`ProducerWithRank`, a `Generated` colour producer, or a zero default through an isolating strategy
hits the same crashes. Rendering is simply the first workload that evaluates such a graph through
the optimizer.

Why it matters for the larger vision: every proof-of-value workload — the ferrofluid glossy render,
the self-hosted LM, the connectome — depends on one promise, that `evaluate()` on an arbitrary
composite graph is safe and optimizing. Today that promise has holes in the optimizer's handling of
adapter and constant nodes, and code paths fall back to the unoptimized `get()` to avoid them. This
task closes those holes and removes one such fallback.

## Scope

1. **`ProducerWithRankAdapter` becomes a transparent `Process`.** `getChildren()` presents the wrapped
   producer, `generate(children)` rebuilds the adapter around the (possibly optimized) child with the
   same rank, and `isolate()` returns an adapter around the isolated producer (never a non-`Producer`
   shell). Honour the interface: no `instanceof` on a particular wrapped implementation beyond
   `Process`, and every member stays correct for any wrapped `Producer`. The adapter has a
   protected self-referencing constructor (`p = this`) used by `LightingEngine`
   (`engine/render`), which overrides `getProducer()`/`getRank()`; the new members must read the
   wrapped producer through `getProducer()`, never the `p` field (which would make the adapter its
   own child), and must not silently turn a `LightingEngine` into a plain adapter — see Open
   questions.
2. **`GeneratedColorProducer` becomes a transparent `Process`.** `generate(children)` delegates to the
   wrapped producer's `generate` and re-wraps the result with the same generator; `isolate()` re-wraps
   the wrapped producer's isolated form. Its `getChildren()`/`getInputs()` already present the
   wrapped producer's view and stay consistent with the new `generate`.
3. **Bulk isolation leaves constant leaves inline.** Make one rule, in `base/relation`, that a process
   which can never usefully be a kernel of its own (a constant: zeros or a single value) is not
   isolated by `ProcessOptimizationStrategy.generate(..., true)`. Preferred home: the existing
   `Process.isolationPermitted` gate (or a `Process`-level predicate it consults), so the rule applies
   to every strategy and every caller of `isolate(Process)`, not just one strategy. Then reconcile
   the constants: `CollectionZerosComputation.isolate()` **keeps throwing** (direct isolation of a
   zeros is still a bug); `SingleConstantComputation` should be governed by the same predicate rather
   than by its own `return this`, if that can be done without behaviour change elsewhere — record the
   decision in both classes' javadoc. Also correct the stale javadoc on
   `CollectionZerosComputationTest.isolateAlwaysThrows`, which claims `isolate()` returns `this`.
4. **Route the aggregator's host selection through the optimizer.** Replace `best.get().evaluate(args)`
   in `LightingEngineAggregator.evaluate` with the optimizing `evaluate(args)` (and audit the same
   class's other `get()` calls, e.g. the rank producer's `get().into(...)`, for the same hazard —
   switch any that evaluate a composite graph, leave any that are purely element-wise and say why).
   Never add a manual `isolate()`/`Process.isolated(...)`.
5. **Clear the known issue.** Remove `@TestProperties(knownIssue = true)` from
   `refractiveSphereShowsFloor` once it passes, and update its javadoc to describe what now makes it
   work. `reflectiveSphereShowsFloor`, which shares the aggregator call site, must stay green.
6. **Regression tests (new, not edits to existing ones):**
   - `engine/utils` (beside the existing `CollectionZerosComputationTest`) or `compute/algebra`:
     optimizing a graph whose isolating strategy reaches a zeros child succeeds, the zeros stays
     inline, and `CollectionZerosComputation.isolate()` still throws when called directly. (The test
     references `CollectionZerosComputation` directly, so it cannot live in `base/relation`, which is
     layer 1 and below `compute/algebra`; the constant-leaf rule itself still lives in `base/relation`
     as a class-agnostic `Process`-level predicate — see step 3.)
   - `compute/algebra`: `Process.optimize` over a graph containing a `ProducerWithRankAdapter` under a
     `PackedCollectionSubset` produces an evaluable whose result matches the unoptimized one.
   - `domain/color`: the same for `GeneratedColorProducer` (optimize, isolate, generate round-trip;
     value unchanged).
   - `engine/render`: a structural bound that the refraction selection compiles with a node count well
     under `ScopeSettings.maxNodeCount` (mirroring the reset-traversal cycle's once-per-node test).
7. **Documentation.** Add the "a constant leaf is never bulk-isolated" rule and the "adapters must be
   transparent processes" rule to `docs/internals/isolation-patterns.md` (and the
   `ProcessOptimizationStrategy.generate` javadoc). When the known issue clears, update the
   "Known limits" and "Tests" sections of `docs/internals/ray-traced-reflection-and-refraction.md`,
   which still list refraction as not rendering. (`engine/render/README.md` describes only the
   on-device `getClosestColor()` selection, not the host path, so it needs no change unless the
   implementation alters that.) Mark the two tracker tasks done, and close
   `PLAN-20261123-refraction-expression-size-blowup.md` (see Relationship to existing work), when
   the known issue clears.

## Approach

1. **Reproduce first, with the profile.** Switch the aggregator call (step 4) locally and run
   `refractiveSphereShowsFloor` to reproduce the optimizer crash cascade in order. Per Rule 3b the
   question "is this graph optimized?" is answered by evaluating through `evaluate()`; use
   `ar-profile-analyzer` on the resulting profile once it compiles to confirm the node counts and that
   the refraction sub-graph now appears once per kernel, not once per reader.
2. **Fix the crashes bottom-up:** the constant-leaf rule in `base/relation` (step 3), then the two
   adapters (steps 1–2). After each, re-run the render test; each fix should move the failure to the
   next gap the tracker task lists, or past it.
3. **Prove the fix is the optimizer, not luck:** the structural node-count test (step 6) must fail on
   the unoptimized path and pass on the optimized one.
4. **Validate the base-layer change broadly but within limits.** The constant-leaf rule touches
   `base/relation`, so run the targeted suites that exercise isolation and constants (e.g.
   `CollectionZerosComputationTest`, the `SingleConstantComputation` tests, the isolation /
   `ProcessOptimizationStrategy` tests in `base/relation` and `compute/algebra`, the upsample test whose
   compile timeout motivated forbidding zeros isolation, and `ReflectionRefractionRenderTest`), each a
   bounded selection; leave the full matrix to CI.

### Constraints (non-negotiable)

- Do **not** raise `ScopeSettings.maxNodeCount`, change expression rendering, or hand-split the graph.
- Do **not** re-enable isolation of a zeros computation; `CollectionZerosComputation.isolate()` keeps
  throwing.
- Kernel boundaries remain the optimizer's decision: no manual `isolate()`/`Process.isolated(...)` in
  render or color code.
- `Expression.java` is near its file-length limit; nothing in this plan should need to touch it.
- If the refraction render still cannot pass after the three gaps are closed (for example because
  per-pixel surface selection needs kernelization, ferrofluid Phase 4), the task is still complete when
  the optimizer gaps are fixed and tested, the aggregator uses the optimizing path, and the remaining
  cause is diagnosed with profile evidence and filed as a tracker follow-up. The test is never weakened
  to make it pass.

## Success Criteria

- `refractiveSphereShowsFloor` passes with `knownIssue` removed and its existing `assertDiscShowsScene`
  assertion unchanged; `reflectiveSphereShowsFloor` still passes.
- `LightingEngineAggregator` evaluates its chosen colour through the optimizing path.
- `ProducerWithRankAdapter` and `GeneratedColorProducer` survive `Process.optimize`, `generate` and
  `isolate` with values identical to the unoptimized evaluation (new tests).
- Bulk isolation leaves constant leaves inline, by one rule in `base/relation`; a direct
  `CollectionZerosComputation.isolate()` still throws (new test); the stale test javadoc is corrected.
- `isolation-patterns.md` documents both rules.
- Build validator (checkstyle, code_policy, test_timeouts, duplicate_code) passes.

## Dependencies

None blocking. Builds directly on the reset-traversal memoization (PR #1001) and the diagnosis
recorded on PR #1036. Synthetic 32×32 host render — no curated library, no model download, no Metal —
so it runs on any node.

## Estimated Complexity

Medium. Two small adapter classes, one `base/relation` rule with careful targeted validation, one
call-site change, four new tests, and a documentation update. The risk is concentrated in the
`base/relation` rule, which is why it is a single predicate on the existing permission gate rather
than a per-strategy special case.

## Relationship to existing work

- [`PLAN-20261123-refraction-expression-size-blowup.md`](PLAN-20261123-refraction-expression-size-blowup.md)
  is still `status: in-progress` and carries the same symptom tracker task (`80b892da`). Its
  "Session findings" section is the diagnosis this plan's Motivation summarizes; this plan is the
  follow-up that section names. Nothing in it is already implemented on `master`: the
  `best.get().evaluate(args)` call, the non-`Process` adapter, the throwing `generate` and the
  zeros-isolation crash are all still present. When this plan completes (or ends in the
  "diagnosed, filed" outcome), the 11-23 plan should be closed with it rather than left open.
- The argument-reset memoization (PR #1001) is merged; `ProducerWithRankAdapter` already takes
  part in it through `resetArguments(Set<ScopeLifecycle>)`.

## Open questions

1. **`LightingEngine` and the self-referencing adapter.** `LightingEngine` extends
   `ProducerWithRankAdapter` through the `p = this` constructor and returns its own `color` and
   `distance` from `getProducer()`/`getRank()`. Step 1's "`generate` rebuilds the adapter" does not
   say what a rebuilt `LightingEngine` is. Either the generated form is a plain adapter (losing
   `getSurface()` and anything else callers read from the engine — check whether any caller does
   so after optimization), or `generate`/`isolate` become overridable so the subclass rebuilds
   itself. The implementer should establish whether a `LightingEngine` ever sits *inside* a
   `Process` tree (as opposed to the aggregator reading its `getProducer()`/`getRank()`) before
   choosing; if it never does, say so in the javadoc rather than adding an override.
2. **Is a constant leaf the right predicate?** Step 3 exempts constants from bulk isolation. An
   alternative is to have strategies skip any child whose `isolate()` would not produce a kernel.
   The constant-leaf rule is narrower and easier to validate, which is why it is preferred here,
   but the approver should confirm that a class-agnostic "constant" predicate is expressible on
   `Process` without `base/relation` knowing the `compute/algebra` constant classes.
3. **`SingleConstantComputation.isolate()` returning `this`.** Folding it under the shared
   predicate is optional in step 3 ("if that can be done without behaviour change elsewhere"). If it
   cannot, two answers to the same question remain; the plan accepts that, but it should be
   recorded in both classes' javadoc as a known inconsistency rather than left implicit.

## Implementation outcome

Implemented on this branch (the plan's "diagnosed, filed" outcome, not the full one):

- **Constant-leaf rule (step 3):** `Process.isConstantLeaf()` (default `false`, `true` for
  every `CollectionConstantComputation`) is refused first by `Process.isolationPermitted`, so
  every optimizer isolation path leaves a constant inline. `CollectionZerosComputation.isolate()`
  still throws; `SingleConstantComputation.isolate()` still returns itself; both javadocs record
  the shared rule and the remaining difference. The stale test javadoc is corrected. Tests:
  `ConstantLeafIsolationTest`.
- **`ProducerWithRankAdapter` (step 1), deviation:** it is a `Process`, but a *leaf* one
  (`getChildren()` is empty, `generate`/`isolate()` return it, `optimize` optimizes the wrapped
  producer and rebuilds with the same rank). Presenting the producer as a child, as step 1
  proposed, exposed the shared ray-traced sub-graph to path-enumerating walks of the parent's
  tree, and the optimized colour compile hung or ran out of memory. The adapter is never inlined
  (not a `TraversableExpression`), so it is an argument position, which a leaf describes
  correctly. `LightingEngine` is never inside a process tree (the aggregator reads its producer
  and rank), recorded in the adapter javadoc. Tests: `ProducerWithRankAdapterProcessTest`.
- **`GeneratedColorProducer` (step 2):** `generate` regenerates the wrapped computation and
  keeps the generator. `isolate()` returns itself: the `block-manual-isolation` hook forbids
  both delegating `isolate()` to the wrapped producer and constructing an `IsolatedProcess`, and
  the producer is never inlined, so it already is a kernel argument. Tests:
  `GeneratedColorProducerProcessTest`.
- **Exponential signature walk (found during step 1):** `ComputationScopeCompiler.signature`
  counted distinct descendants with `children().collect(toSet())`, enumerating every path;
  replaced with the linear `Tree.countDistinctNodes()`. Tests: `TreeDistinctNodesTest`.
- **Structural test (step 6):** `refractionSelectionKernelsAreBounded` asserts a concrete bound
  (at most 1,000 inlined positions per kernel; measured about 123 optimized, about 51 million
  unoptimized) and fails if optimizing the colour crashes.
- **Docs (step 7):** `isolation-patterns.md` documents both rules;
  `ray-traced-reflection-and-refraction.md` describes the remaining limit.

Not achieved:

- **Step 4:** the aggregator still evaluates through `get()`.
- **Step 5:** `refractiveSphereShowsFloor` stays `knownIssue`.

Profile evidence: evaluating the optimized colour per pixel splits it into thousands of tiny
kernels, about 38 s per pixel for the mirror sphere (11,684 compiled operations for 4 pixels).
Refraction did not finish one pixel in 9 minutes. Switching would have broken
`reflectiveSphereShowsFloor` and `MirrorReflectionTest`. Compiling the rank cache through the
optimizer also gives wrong ranks.

Filed follow-ups:

- `c1efc7cb` — kernelize per-pixel selection, or stop the optimizer over-isolating
  count-1 graphs.
- `18e12b79` — the optimized rank path gives wrong ranks.
- `c521f6a3` — `ProcessArgumentMap.addProducers` walks positions exponentially.

The sibling blow-ups ("What this sets up") were not re-measured, because the aggregator did not
switch paths.

## What this sets up

- The sibling render blow-ups — the non-identity-transform reflection and the `renderTwoSpheres`
  compile timeout — should be re-measured on the optimizing aggregator path; report whether they clear.
- The ferrofluid glossy render (Phase 2) needs exactly this CI-guarded refraction path.
- The open render-correctness follow-ups (`RefractionShader` IOR/TIR handling, one per-light contract
  for secondary-ray shaders, multi-light primary aggregation) become testable once refraction renders.
