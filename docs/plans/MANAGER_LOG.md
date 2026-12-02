# Project Manager Log

The living journal of the Almost Realism project management process: current thinking about
where the platform is heading, why specific tasks are chosen, and how each piece of work
connects to the larger vision. This is a snapshot of current thinking, not an archive — older
entries are condensed or pruned to keep it under roughly 50,000 characters.

---

## Current State

### Strategic Direction

1. **Foundation** — documentation, clean code, comprehensive tests
2. **Performance** — hardware-accelerated computation that rivals dedicated frameworks
3. **Proof of Value** — model replication, audio generation, distributed training
4. **Self-Understanding** — training modest language models locally that understand the
   platform itself, so the software grows alongside its own capabilities

### Task Categories (priority order)

1. Documentation — can the platform be understood by humans and AI systems?
2. Code Quality — is the codebase clean, consistent, well-tested?
3. Performance — can it handle real workloads efficiently?
4. Proof of Value — can we demonstrate compelling capabilities?

---

## Planning History

### 2026-11-30 — Document the native CLAP2 audio–text model and zero-shot tagging pipeline

**Category:** Documentation
**Branch:** `project/plan-20261130-183153`
**Plan:** [`PLAN-20261130-clap-audio-text-tagging-docs.md`](PLAN-20261130-clap-audio-text-tagging-docs.md)

#### What changed since last cycle

The week since the 11-23 refraction-blow-up cycle was heavy on the platform, not just
infrastructure. The refraction cycle itself landed its diagnosis (commit `7bdcce822`: the
exit-ray blow-up is an unoptimized-compile path) but deliberately kept
`refractiveSphereShowsFloor` `@TestProperties(knownIssue = true)` — that correctness arc is
still open. Alongside it, a run of platform plans completed and merged: the connectome
throughput benchmark, sparse-matrix transpose / SpMV, the PDSL mixdown true-stereo and
all-channel render-timeout fixes, the MaleCNS/Shiu gate — and, most significantly, a **two-cycle
native CLAP2 port**: the audio-tagging feasibility spike
(`PLAN-20261123-audio-tagging-model-spike`) and then the full port
(`PLAN-20261125-native-audio-text-tagging`), both `completed`. The QA/CI track stayed busy
(master-fix known-failure gate, coverage/consolidate/defect rounds, flowtree host-node work),
and the eighth QA retrospective (`RETRO-20261128`) flagged a red master and an untriaged
follow-up backlog — both QA-round concerns, not PM-cycle platform work.

#### Category assessment (priority order)

- **Documentation — a reachable flagship gap, and it decided the cycle.** The corpus remains
  genuinely excellent and current (60+ internals pages). But the PM must verify, not assume, and
  a check of the subsystems that merged this window surfaced a real, first-order gap: the
  platform's **first native multimodal model**. `engine/ml`'s `org.almostrealism.ml.clap`
  (`Clap2`, `Clap2AudioEncoder`, `Clap2TextEncoder`, `Clap2Config`, `Clap2Tokenizer`,
  `TagVocabulary`, plus the `TiktokenBPETokenizer`/`ByteLevelBPETokenizer` lineage) is a
  numerically-exact, native (no-ONNX) CLAP2 contrastive audio–text model reproducing LAION
  CLAP2-S to a cosine of 0.999998, with a zero-shot, retraining-free tagging API
  (`Clap2.score`). It is named in **no internals page**, is **absent from `llms.txt`**, and has
  only README section 7 + a temporary feasibility spike doc + Javadoc. It is drift-guardable on
  **any** backend via `Clap2SyntheticTest` and `Clap2TaggingTest` (random weights, no download,
  no Metal). Chosen.
- **Code quality — owned by continuous QA and the still-open refraction arc.** The QA rounds are
  in flight, and the first reachable code-quality item is the 11-23 refraction follow-up (the
  `knownIssue` is still set), already diagnosed and handed off. The standing proposed plans
  (`jni-native-precision-symbols`, `manual-isolation-prevention`, `ordering-bypass-guards`) are
  unchanged. Proposing more would duplicate. Moved on.
- **Performance — no PM-level blocker this cycle.** The connectome throughput benchmark and the
  SpMV work just merged; the aggregate-copy arc is landed or standing. Moved on.
- **Proof of value — the category this ultimately serves, and this documents its newest asset.**
  The native CLAP2 tagger *is* a proof-of-value capability (native multimodal zero-shot scoring).
  Documenting it as a tested, drift-guarded worked example is the disciplined step before building
  the generative-audio and self-understanding work that will consume it.

#### Why this task

It is the disciplined pick under the priority order: documentation is category 1, and the first
reachable flagship gap is an actively-developed subsystem whose behaviour lives only in code, a
README section and a spike doc. The page is a clean, **tested** worked example — waveform + tag
strings → native tokenizer → fixed-window audio embedding → per-tag cosine — drift-guarded over
synthetic weights, so it runs on any backend with no download (no workstream settings file). It
is a crisp non-training exemplar of THE FUNDAMENTAL RULE (every numeric step of the scoring path
runs as compiled native code — the compiled tower models, device-side window/caption averaging, and
the returned `similarity` producer — with no element-wise Java math), and exactly what a model
studying the platform should be able to
read in one page. It continues the documentation arc (tokenizer → vector index → latent-audio
composition → native multimodal CLAP2) and plants the anchor page the generative-audio and
multimodal-grounding proof-of-value work grows from.

#### Balance across categories

The last two cycles were code quality (refraction). Returning to documentation now is not drift
toward an easier category: it targets a specific, verified gap in the platform's newest and most
ambitious subsystem, touches no production code, and runs on any node. The honest caveat is that
the refraction code-quality arc remains open (its `knownIssue` flag is still set); it is named in
"what comes next" so it is not lost. Low-to-medium task: one internals page whose snippets are
pinned by the existing synthetic `Clap2TaggingTest`/`Clap2SyntheticTest` (a review found they
already cover the tagging properties the page teaches), and index/cross-link updates.

#### What comes next

1. This plan: `docs/internals/clap-audio-text-tagging.md` pinned by the existing synthetic
   `Clap2TaggingTest`/`Clap2SyntheticTest` methods, the `llms.txt` entry, the
   tiktoken/`Clap2Tokenizer` addition to the `text-tokenization.md` `llms.txt` index line
   (its body already documents the lineage), and the README cross-link.
2. **Code quality, still open:** the 11-23 refraction exit-ray blow-up — un-flag
   `refractiveSphereShowsFloor` once the unoptimized-compile fix lands; and the sibling
   non-identity-transform reflection blow-up / `renderTwoSpheres` timeout.
3. **Proof of value, multimodal/generative audio:** build on this anchor toward a tested
   on-platform demonstration that *uses* CLAP2 scoring (e.g. tagging generated audio, or
   retrieval against the vector index), once a consumer-side path is reachable.
4. **Proof of value, self-hosted LM:** letting a trained model read the platform's own source —
   the deepest self-understanding aim; the vector index and now the multimodal embedding space
   are natural substrates for it.
5. **Documentation, when reachable:** the evolutionary generative arrangement pipeline, once a
   synthetic (non-curated-library) path through it exists to drift-guard a worked example.
6. **Code quality (standing, proposed):** `jni-native-precision-symbols`,
   `manual-isolation-prevention`, `ordering-bypass-guards`.
7. Still open from prior cycles: the reduced `matmul`/convolution-gradient forms;
   `TransformerResamplingFeatures`' buffered K/V; the `io.almostrealism.collect` split.

### 2026-11-23 — Fix the exit-ray selection's expression-size blow-up so a refractive sphere renders the floor

**Category:** Code Quality (correctness), with a general compilation-scaling payoff
**Branch:** `project/plan-20261123-185641`
**Plan:** [`PLAN-20261123-refraction-expression-size-blowup.md`](PLAN-20261123-refraction-expression-size-blowup.md)
**Tracker:** the follow-up task filed from the reset-traversal memoization work (PR #1001) for this exact expression-size wall

#### What changed since last cycle

The refraction compile-DAG memoization merged (PR #1001 into `master`): `ScopeLifecycle` gained
the visited-set reset overloads and the refraction graph no longer burns its compile budget
revisiting shared nodes once per path. Around it the expression-simplification machinery moved
heavily — `NAryExpression.mergeOperands`/`createMerged` with the int→long width guard
(PR #1028), "Refuse nested sum/product merges that widen int arithmetic to long" (#1022), the
unoptimized-path guard (#935) — plus CI/infra work (Java 25 upgrade, controller-driven build
runner selection, population-optimizer elitism, Metal interrupted-wait) and the standing QA
rounds (coverage, master-fix, per-sample FIR / `MultiOrderFilter`). None of these touched the
render path's remaining known issue.

#### Category assessment (priority order)

- **Documentation — current, checked not assumed.** The last several cycles filled the flagship
  gaps (tokenization, vector index, connectome, neural-population, latent-audio composition); no
  newly-merged subsystem this window is a new flagship needing an internals page — the merges
  were incremental fixes, CI, and the expression-merge machinery, all carried in Javadoc and
  module READMEs. The one still-unreachable platform gap (the evolutionary arrangement pipeline,
  gated on the curated sample library) is unchanged. No reachable flagship prose gap. Moved on.
- **Code quality (correctness) — a test-pinned defect, and it decided the cycle.**
  `ReflectionRefractionRenderTest#refractiveSphereShowsFloor` is still
  `@TestProperties(knownIssue = true)`, so the engine ships no asserting refraction render test.
  PR #1001 removed the first wall (the reset traversal); the prior session measured that the
  refraction render now **fails fast (~9s)** at a second, independent wall —
  `ExpressionException: Large expression not improved by simplification` while
  `ComputationScopeCompiler.compile` builds the `LightingEngineAggregator` exit-ray selection.
  Verified by inspection: `Expression.process()` throws exactly when `countNodes()` exceeds
  `ScopeSettings.maxNodeCount` and `simplify()` cannot reduce it. (Corrected in review: the
  exit-ray selection `RefractionShader` builds has only one candidate in this scene, the floor
  under the current light. The size therefore comes from the multiply-read
  refract/intersect stages feeding it, or from compiling through the unoptimized
  `Producer.get()` calls in `LightingEngineAggregator`'s host path. It does not come from many
  surface-light pairs.) Chosen.
- **Performance — this fix is a compilation-scaling lever, surfaced through a correctness test.**
  An irreducible, over-budget expression for a modestly-sized scene is a latent scaling wall for
  every heavily-shared graph (render workloads and the self-hosted LM both). As with the
  reflected-ray and reset-traversal cycles, it enters through a correctness gate, so it is
  classified code quality.
- **Proof of value — the category this serves, gated on exactly this fix.** The ferrofluid
  glossy render (Phase 2) needs a working, CI-guarded refraction path.

#### Why this task

It is the disciplined pick under the priority order and the explicit next step in a live
sequence: documentation has no reachable flagship gap, and the first reachable code-quality item
is the follow-up the previous cycle filed, measured, and handed off by name. The throw site and
the construction site are both already identified; the implementation session's real work is a
profiled diagnosis (Rule 3b, `ar-profile-analyzer` — the profile now exists because the graph
compiles far enough to throw) to decide among three root-cause families. They are: the graph is
compiled through a non-optimizing `get()` and never reaches `Process.optimize`, so the fix is
the compile entry point; a shared sub-expression is over-expanded per consumer, so the fix is
at the construction source; or a selection genuinely belongs behind a kernel boundary, declared
via `isIsolationTarget` and never a manual `isolate()`. Then apply the minimal fix at that
source. It keeps every project discipline: no raised
`maxNodeCount`, no renderer change, no hand-split, and — because `Expression.java` is already at
1597 of its 1600-line limit — the fix deliberately does not land there. Backend-independent
(synthetic 32×32 host render), so it runs on any node with no workstream settings file.

#### Balance across categories

The last cycle was code quality (reset traversal); this is its named sibling, not drift — it
attacks the second wall that cycle measured and deferred, on the same proof-of-value critical
path. The honest risk, carried forward from the prior plan, is that un-flagging cleanly may
depend on the per-pixel kernelization that is out of scope; the success criteria treat a
well-diagnosed, well-reported "not yet un-flaggable" outcome as complete rather than as a license
to weaken the test — the same stance the prior cycle took for its own second wall. Medium–large
task touching the expression/computation construction layer and one test flag plus one structural
regression test.

#### What comes next

1. This plan: the profiled diagnosis of the exit-ray selection blow-up, the construction-source
   (or `isIsolationTarget`) fix, the cleared `knownIssue` on `refractiveSphereShowsFloor`, and
   the node-count-bounded regression test.
2. **Code quality / performance, sibling:** the non-identity-transform reflection blow-up and the
   `renderTwoSpheres` compile timeout — report whether this fix incidentally resolves them.
3. **Proof of value, ferrofluid Phase 0/2:** the end-to-end vertical slice and the glossy look,
   once the owner settles the fluid-method choices (§6.1/§6.2) and with the refraction path CI-guarded.
4. **Performance:** kernelize the per-pixel surface selection and supersampling (ferrofluid Phase 4).
5. **Documentation, when reachable:** the evolutionary generative arrangement pipeline, once a
   synthetic (non-curated-library) path through it exists to drift-guard a worked example.
6. **Code quality (standing, proposed):** `jni-native-precision-symbols`,
   `manual-isolation-prevention`, `ordering-bypass-guards`.
7. Still open from prior cycles: the reduced `matmul`/convolution-gradient forms;
   `TransformerResamplingFeatures`' buffered K/V; the `io.almostrealism.collect` split; letting a
   trained model read the platform's own source.

### 2026-11-19 (later) — Render the floor through a refractive sphere by memoizing the argument-reset DAG traversal

**Category:** Code Quality (correctness), with a general compilation-performance payoff
**Branch:** `project/plan-20261119-180104`
**Plan:** [`PLAN-20261119-refraction-compile-dag-memoization.md`](PLAN-20261119-refraction-compile-dag-memoization.md)

#### What changed since last cycle

The audio-latent-composition documentation cycle merged (PR #990 into `master`), filling the
last cleanly-drift-guardable flagship documentation gap. Around it the agent-infrastructure and
CI track kept moving heavily — `github_update_pr`, the commit-subject-not-prompt work, the
dependent-repo auto-review, the ready-to-launch label, and the `fix/arrangement-records-rebuilt-
each-cycle` fix (#999: sync arrangement records once per cycle, not on first unmatched signature).
None of these touched the platform's render or compilation core.

#### Category assessment (priority order)

- **Documentation — genuinely excellent, and the one remaining platform gap is not reachable.**
  The corpus is current (60+ internals pages); the prior cycle had to hunt to find the
  audio-latent-composition gap and filled it. The one platform subsystem still lacking an
  internals page is the **evolutionary generative arrangement pipeline** (`ProjectedGenome` →
  `GenomicNetwork` → `AudioScenePopulation` → `ArrangementGenerationProcess`, spanning
  `domain/heredity`, `studio/spatial`, `studio/compose`). But its only end-to-end test,
  `ArrangementGenerationProcessTest`, is gated on the curated sample library
  (`requireCuratedScene` → `AR_RINGS_LIBRARY`/`AR_RINGS_PATTERNS`), so a worked example cannot be
  drift-guarded on an arbitrary node — exactly the portability the documentation discipline
  requires. Documenting it as a tested example is premature. No reachable flagship gap this
  cycle. Moved on.
- **Code quality (correctness) — a concrete, test-pinned defect, and it decided the cycle.**
  `ReflectionRefractionRenderTest#refractiveSphereShowsFloor` is still
  `@TestProperties(knownIssue = true)`, so the engine ships no asserting refraction render test
  in CI. The cause is identified by code inspection and documented in the test's own Javadoc and
  the glossy-reflection notes (runtime confirmation was pending at planning time):
  `RefractionShader.shade` builds a correct, diamond-shaped `Producer` graph, but
  `ComputationBase.resetArguments()` recurses into `getInputs()` through
  `ScopeLifecycle.resetArguments(Stream)` with **no visited set**, so every shared node is reset
  once *per path* that reaches it — exponential compile cost on a heavily-shared graph. The
  sibling `prepareScope` does not blow up because it carries a guard that stops re-descent into
  an already-prepared node; `resetArguments` is missing exactly that guard. Chosen.
- **Performance — this fix *is* the performance lever, surfaced through a correctness test.**
  Memoizing the reset traversal is a general compile-cost win for every deeply-shared graph (also
  the likely-related non-identity-transform reflection and `renderTwoSpheres` compile costs),
  but it enters through a correctness gate (a disabled CI assertion), so it is classified as code
  quality, matching the reflected-ray precedent.
- **Proof of value — the category this serves, gated on exactly this fix.** The ferrofluid glossy
  render track (Phase 2) needs a working, CI-guarded refraction path; the self-hosted-LM and
  render workloads both depend on fast compilation of shared graphs.

#### Why this task

It is the disciplined pick under the priority order: documentation has no reachable flagship gap,
and the first reachable code-quality item is a correctness defect pinned by an existing
known-issue test whose root cause is already diagnosed to a single missing memoization guard. The
fix is small and surgical — thread an identity visited set through the recursive
`resetArguments` descent so each node is reset once per pass — and it keeps every project
discipline: it is a deduplication of a cleanup walk, not a kernel-boundary decision, so it adds no
manual `isolate()`/`Process.isolated` and leaves the optimizer in charge. Clearing the
`knownIssue` flag restores a CI render assertion additively. Backend-independent — a synthetic
32×32 host render, no curated library, no Metal — so it runs on any node with no workstream
settings file.

#### Balance across categories

The last cycle was documentation; the two before were documentation and code quality (reflected
ray). Returning to code quality is not drift: it is the named open sibling of the reflected-ray
cycle, it attacks a foundational compilation-cost defect (not a symptom), and it unblocks the
proof-of-value render track. Medium task touching `base/code` (two files) plus one test flag and
one new structural test.

#### What comes next

1. This plan: the visited-set memoization in `ScopeLifecycle`/`ComputationBase`, the cleared
   `knownIssue` on `refractiveSphereShowsFloor`, and the structural once-per-node test.
2. **Code quality / performance, sibling:** the non-identity-transform reflection expression
   blow-up ("Large expression not improved by simplification") and the `renderTwoSpheres` compile
   timeout — an expression-*size* problem in simplification, distinct from the reset traversal;
   report whether this fix incidentally helps.
3. **Proof of value, ferrofluid Phase 0/2:** the end-to-end vertical slice and the glossy look,
   once the owner settles the fluid-method choices (§6.1/§6.2) and with the refraction path now
   CI-guarded.
4. **Documentation, when reachable:** the evolutionary generative arrangement pipeline, once a
   synthetic (non-curated-library) path through it exists to drift-guard a worked example.
5. **Code quality (standing, proposed):** `jni-native-precision-symbols`,
   `manual-isolation-prevention`, `ordering-bypass-guards`.
6. Still open from prior cycles: the reduced `matmul`/convolution-gradient forms;
   `TransformerResamplingFeatures`' buffered K/V; the `io.almostrealism.collect` split; letting a
   trained model read the platform's own source.

### 2026-11-19 — Document composing audio in latent space (the AutoEncoder blend pipeline)

**Category:** Documentation
**Branch:** `project/plan-20261119-010237`
**Plan:** [`PLAN-20261119-audio-latent-composition-docs.md`](PLAN-20261119-audio-latent-composition-docs.md)
**Tracker:** `232983ee-121b-4df8-8a28-b2c1acdc95ef` (optimization through the decoder, a follow-up to the docs work)

#### What changed since last cycle

The reflected-ray fix merged (PR #886 into `master` on 2026-11-18, carried through the
`project/plan-20261110-032517` merge), restoring a CI render assertion and landing the
`RefractionShader` graph rewrite alongside it. The agent-infrastructure track advanced
heavily: a new `ar-commit` MCP server that commits only a checked change and message (staged-
snapshot checks, plan-ledger and private-URL guards, structured timeout handling), the
master-failure-log fix round reader, and `feature/inference-memory-savings` (BranchBlock
allocates its gradient buffer only when a backward pass is built, with inference-only
coverage). The audio-composition subsystem had its own run of merges — `feature/composer-
normalized-blend` (#980: normalized weighted-mean blend with negative-contribution clamping),
`feature/batched-vector-selection` (#972) and the `HighestRank` loop-bound fixes, and
`feature/similarity-failure-trace` (#988). The standing QA rounds (consolidate, coverage,
performance, pdsl, concept, docs, defect) kept the foundation current.

#### Category assessment (priority order)

- **Documentation — a reachable flagship gap, and it decided the cycle.** The corpus is
  genuinely excellent and current: 60+ internals pages, and the render track's prior gaps are
  now filled (`ray-traced-reflection-and-refraction.md`, `per-pixel-rendering.md`,
  `grid-field-calculus.md`). But a check of the *actively-developed* subsystems surfaced one
  real gap: the latent-space **audio-composition** subsystem — `AudioComposer`,
  `ComposableAudioFeatures` (`studio/compose`), over the `AutoEncoder` abstraction
  (`engine/ml`, `org.almostrealism.ml.audio`) — took four pull requests in a month (#715,
  #972, #980, #988) and carries a subtle numerical contract (L2-normalized weights,
  negative-contribution clamping against a `NaN` divisor, weighted-mean-vs-sum, near-origin
  behaviour), yet is named in **no internals page** and is absent from `llms.txt`'s internals
  index. Its only prose is a few class-description sections in `studio/compose/README.md` plus
  Javadoc. Chosen.
- **Code quality — covered by continuous QA and three standing proposed plans.** The QA rounds
  are in flight, and the first reachable code-quality items are already written up as proposed
  plans (`jni-native-precision-symbols`, `manual-isolation-prevention`). Proposing a fourth
  would duplicate. Moved on.
- **Performance — no PM-level blocker this cycle.** The aggregate copy-in/copy-back arc is
  landed or standing; the `HighestRank` loop bounds just merged. Moved on.
- **Proof of value — the category this ultimately serves, gated here.** The generative-audio
  track's on-platform slice is exactly this latent-composition path; the fuller text→diffusion→
  audio path is ONNX/download-gated. Documenting the on-platform, tested slice first is the
  disciplined step before building further on it.

#### Why this task

It is the disciplined pick under the priority order: documentation first, and the first
reachable flagship gap is an actively-used subsystem whose behaviour lives only in code and
review notes. The page is a clean, **tested** worked example — encoded sources → latent blend →
decoded waveform — drift-guarded by `LatentAudioCompositionExamplesTest` over a synthetic
autoencoder (the `StubAutoEncoder` path `AudioComposerTest` already proves), so it runs on any
backend with no download. It is also a crisp non-training exemplar of THE FUNDAMENTAL RULE: the
whole blend is one `CollectionProducer` graph evaluated through `evaluateOptimized()` (the exact
lesson the #980 review had to teach); the autoencoder decode that follows it is a host-side model
call, not part of that graph (the plan's "Accuracy notes" record this and the other corrections
review made). That is precisely what a model studying the platform
should be able to read in one page.

#### Balance across categories

The last cycle was code quality (reflected-ray); the two before it were performance and
documentation. Returning to documentation now is not drift toward an easier category — it
targets a specific, verified gap in an actively-developed subsystem, touches no production code
beyond a package Javadoc correction, and runs on any node (no workstream settings file). It continues the documentation arc
(tokenizer → vector index → simulation pipelines) and plants the anchor page the generative-
audio proof-of-value track grows from.

#### What comes next

1. This plan: `docs/internals/latent-audio-composition.md`, the
   `LatentAudioCompositionExamplesTest` drift-guard, and the `llms.txt` /
   `studio/compose/README.md` / `sampling-loop-examples.md` cross-links.
2. **Code quality (proposed, awaiting pickup):** `jni-native-precision-symbols` (cross-precision
   JNI rebinding hazard) and `manual-isolation-prevention` (keep kernel-boundary decisions in
   the optimizer).
3. **Proof of value, generative audio:** build on this anchor toward a tested on-platform
   diffusion-audio generation demonstration, once an on-platform (non-ONNX) conditioner/decoder
   path is reachable.
4. **Proof of value, rendering:** the ferrofluid roadmap (`PLAN-20261106`), pending owner
   fluid-method decisions.
5. **Proof of value, self-hosted LM:** attention sinks if long rolling-cache generations
   degrade; long-form self-description at speed once the decode is no longer copy-bound.
6. Still open: the reduced `matmul`/convolution-gradient forms; `TransformerResamplingFeatures`'
   buffered K/V; the `io.almostrealism.collect` split; letting a trained model read the
   platform's own source.

### 2026-11-05 — Fold kernel arguments into the aggregate only when the kernel would exceed its argument limit

**Category:** Performance
**Branch:** `project/plan-20261105-221734`
**Plan:** [`PLAN-20261105-aggregate-only-over-argument-limit.md`](PLAN-20261105-aggregate-only-over-argument-limit.md)
**Tracker:** `7bf0af0f-6afc-4ae1-9b61-b49587531d9c`

#### What changed since last cycle

The skip-unread copy-in work merged (PR #839) after an owner review that reshaped
`MemoryDataArgumentMap` around one filtered `List<SliceCopy>`, and a review pass added coverage for
never-copied read-only slices and reused aggregate layouts. Its measured result is the important
fact: the Metal rolling-cache decode **still reports ~245 dispatches/byte**. About 92% of its
aggregating dispatches copy back, and the slices left in them are written destinations that must
keep their copy-in. The follow-up filed there (`a3725998`) would prove full overwrites to drop those
copy-ins. Alongside, QA rounds landed (`qa/consolidate`, `qa/defect`, `qa/coverage`) and CI work on
cancel-on-merge and the temporary-identifier detector.

#### Category assessment (priority order)

- **Documentation — current.** The one subsystem that changed (aggregate copies) carries its
  updated contract in `base/hardware/README.md`'s "Argument Aggregation" section and in the class
  Javadoc. The last three cycles before PR #839 included two documentation cycles. No fresh flagship
  gap. Moved on.
- **Code quality — owned by continuous QA**, which has three rounds in flight. The standing items
  are unchanged. Moved on.
- **Performance — decided the cycle again, and this time the lever is different.** Three
  consecutive cycles reduced *copies per folded slice* (copy-back limited to written slices,
  read-only slices copied once, unread slices skipped), and each left dispatches/byte where it was.
  Reading `MemoryDataArgumentMap.get` showed why. The fold itself is unconditional: every root
  argument of at most 1024 elements is folded, one `get` at a time, whether or not the kernel is
  anywhere near the only limit aggregation exists to respect (Metal binds at most 29 arguments, as
  `MetalOperator` documents). No `ComputeContext` exposes that limit. Several hardware tests turn
  aggregation off to get clean commit counts. The question had been how few copies a folded slice
  needs; the better question is whether it should be folded at all.
- **Proof of value — still gated by this same path.** Long-form self-description and the connectome
  simulation are both capped by aggregate copies.

#### Why this task

Folding only the overflow beyond the context's argument limit removes *all* copies of every slice
it stops folding, in both directions, without the delicate full-overwrite proof `a3725998`
requires. That proof would still leave the copy-backs. The change keeps the copy arc's rule:
decide from the compiled program's structure, since a kernel's argument count is structure. An
unknown limit keeps today's fold-everything behaviour, so no backend can newly exceed its limit.
The decision is a deterministic function of the eligible roots, their lengths and order, and the
limit, so `rebindAggregateForReuse`'s collision check replays it unchanged. The delicate part is
moving the decision from per-`get` to once-per-preparation, and the plan names that explicitly. A
backend-independent structural test pins the policy, and the Metal measurement records per-kernel
fold counts so the result is explained, not just reported.

#### Balance across categories

This is the fourth performance cycle on the copy path in five. That would be drift if it repeated
the same move, so it does not: it attacks the cause (unconditional folding) instead of the symptom
(copies per fold). If the measurement still does not move, the next cycle should stop this arc,
record why, and return to proof of value rather than pull a fifth lever. Medium task. It needs a
Metal node for the dispatch measurement and the buffer-table evidence (workstream settings file
present); correctness runs on any backend.

#### What comes next

1. This plan: the `ComputeContext` argument limit, the overflow-only fold in `MemoryDataArgumentMap`,
   the structural test, the doc updates, and the Metal measurement.
2. **Performance, conditional:** for kernels that must still fold, re-evaluate `a3725998`
   (full-overwrite copy-in skip) and a single multi-region Metal copy against this plan's
   measurement.
3. **Proof of value, self-hosted LM:** attention sinks if long rolling-cache generations degrade.
   Long-form self-description at speed should be demonstrable once the decode is no longer
   copy-bound.
4. **Proof of value, connectome:** build on the merged MaleCNS work toward the fuller whole-brain
   reproduction.
5. **Proof of value:** conditional diffusion training.
6. Still open: the reduced `matmul`/convolution-gradient forms; `TransformerResamplingFeatures`'
   buffered K/V; the `io.almostrealism.collect` split; letting a trained model read the platform's
   own *source*.

### 2026-11-10 — Fix the reflected-ray shading path so a mirror surface renders the scene (condensed)

**Category:** Code Quality (correctness) · **Branch:** `project/plan-20261110-032517` ·
**Plan:** `PLAN-20261110-reflected-ray-shape.md` · **Tracker:** `ec549648-4d2f-4515-b65e-cbb875098d3f`

The rings `raytracer`/`photonfield` libraries migrated into `engine/render` (PRs #869, #875) and the
ferrofluid roadmap (`PLAN-20261106`) opened, but the migration's only two end-to-end render tests were
both `@TestProperties(knownIssue = true)` — no asserting render test in CI. The reflection case failed
in `RayTracedScene.realize` for two verified reasons: `ReflectedRay` was a host-Java computation whose
output carried no `TraversalPolicy` (so `subset` threw), and the `shadeFront` branch called
`LightingEngineAggregator.getAccelerated()` → `RankedChoiceEvaluableForMemoryData.getAccelerated()`,
which threw `UnsupportedOperationException`, while `shadeBack` and the primary ray already used the
working host selection path. The cycle rebuilt `ReflectedRay` as a shape-carrying Producer graph
(`ray(point, reflect(incident, normal))`, also removing a FUNDAMENTAL RULE violation) and routed
`shadeFront` through the working selection path, clearing the `knownIssue` on
`reflectiveSphereShowsFloor`. Shipped via PR #886 (`feature/glossy-reflection`), merged 2026-11-18,
which also landed the `RefractionShader` graph rewrite but left `refractiveSphereShowsFloor` pinned
`knownIssue` — setting up the 2026-11-19 reset-traversal cycle and this 2026-11-23 cycle. Ran on any node.

### 2026-11-04 (later) — Skip the per-dispatch copy-in of an unread folded aggregate slice (condensed)

**Category:** Performance · **Branch:** `project/plan-20261104-182220` ·
**Plan:** `PLAN-20261104-aggregate-copy-in-skip-unread.md`

Applied the copy-back arc symmetrically to the copy-in: the rolling KV cache (PR #818) landed
correct but dispatch-bound, issuing a device copy-in before every dispatch even for a folded slice
the compiled kernel never reads. Copy-once-read-only (PR #825) had removed read-only weights from
that count; this cycle added the dual — a position-bounded *read* query (`getReadSlices(Scope)`
mirroring `getWrittenSlices`/`containsAssignment`) so `ensureCopyOperations` skips the copy-in of any
unread slice, inferred off the compiled scope and never a declared property
(`INVESTIGATION-20261031-declared-property-shortcut.md`). Localized to `MemoryDataArgumentMap` with a
structural regression test pinning the partition. Needed a Metal node for the dispatches/byte
measurement; correctness on any backend.

### 2026-11-04 — Document text tokenization, from a string to the token ids a model consumes (condensed)

**Category:** Documentation · **Branch:** `project/plan-20261104-133539` ·
**Plan:** `PLAN-20261104-text-tokenization-docs.md`

The input layer of every language model was undocumented: no internals page on tokenization,
`llms.txt`'s only tokenizer line pointed at the wrong class (the `extern/ml-djl` wrapper, not
`engine/ml`'s `SentencePieceBPETokenizer`), the package Javadoc omitted `ByteTokenizer` and
`SentencePieceBPETokenizer`, and `engine/ml/README.md`'s tokenization examples did not compile. The
cycle wrote `docs/internals/text-tokenization.md` with `TextTokenizationExamplesTest` (exact token-id
assertions over a synthetic `ARTK` binary, `ByteTokenizer`, and `Qwen3Tokenizer.createTestTokenizer()`,
no download), corrected the README, completed the `package-info`, and added the `llms.txt` entry.
Ran on any node. Merged (PR #838).

### 2026-11-03 (later) — Document the vector-index subsystem (HNSW + disk store + model-keyed rebuild) (condensed)

**Category:** Documentation · **Branch:** `project/plan-20261103-172701` ·
**Plan:** `PLAN-20261103-vector-index-docs.md`

A whole vector similarity-search subsystem reached `master` (PR #827 and surrounding commits) —
`engine/ml`'s `org.almostrealism.persist.index` (`HnswIndex`, `ProtobufDiskStore`, `SimilarityMetric`)
and `studio/compose`'s model-keyed `ProtobufWaveDetailsStore` rebuild — with only README + Javadoc,
and `llms.txt` named it nowhere. The cycle wrote `docs/internals/vector-index.md` (the index *is* a
computation graph — normalize/similarities as compiled Producers — a clean non-training exemplar of
THE FUNDAMENTAL RULE, plus the model-keyed rebuild contract), drift-guarded by
`VectorIndexExamplesTest` (top-1 recall, save/reload identity, model-change exclusion-then-inclusion;
no download), with the `llms.txt`/README cross-links. Ran on any node.

### 2026-11-03 — Copy read-only aggregate slices once per argument map instead of before every dispatch (condensed)

**Category:** Performance · **Branch:** `project/plan-20261103-041617` ·
**Plan:** [`PLAN-20261103-read-only-aggregate-copy-once.md`](PLAN-20261103-read-only-aggregate-copy-once.md)

The rolling KV cache (PR #818) had landed correct but dispatch-bound (~245 dispatches/byte on Metal
against the sliding window's ~123), with argument-aggregation copies named as the binding lever.
The cycle chose the most self-contained piece: a read-only source the compiled scope never writes
is copied into the aggregate once, `unordered()`, read off the same `getWrittenSlices` evidence that
governs copy-back. Merged as PR #825 with a structural regression test; its dispatches/byte
criterion was not met because the decode benchmark's weights are writable.

### 2026-11-02 (later) — Decode the self-hosted LM past its trained context with a rolling key/value cache (condensed)

**Category:** Proof of Value · **Branch:** `project/plan-20261102-174749` ·
**Plan:** [`PLAN-20261102-sliding-kv-cache.md`](PLAN-20261102-sliding-kv-cache.md)

With the KV-cache decode faster than the sliding window (PR #783), the cycle lifted its `seqLen`
cap: a ring-buffer cache storing each key rotated once at its absolute position (RoPE scores depend
only on relative position), an arbitrary-position rotary, and `SlidingKeyValueCacheAutoregressiveModel`.
Implementation corrected the byte-for-byte claim to a single block — deeper models get per-layer
(Mistral-style) window attention, pinned by the eviction property. Merged as PR #818; correct, but
it missed its throughput criterion, which opened the aggregate-copy arc that followed.

### 2026-11-02 — Document the neuron-level connectome simulation pipeline (condensed)

**Category:** Documentation · **Branch:** `project/plan-20261102-014251` ·
**Plan:** `PLAN-20261102-neuron-level-connectome-simulation-docs.md`

The neuron-level connectome subsystem had merged (PRs #806, #809) — `NeuronConnectome` (CSR
synapse counts through `StateDictionary`, synaptic input as one sparse `matmul`), `ConnectomeNetwork`
(the Shiu et al. (2024) whole-brain model in `/pdsl/connectome.pdsl`, stepped by `SimulationRunner`),
the `domain/biology` neuron `Block`s and the `studio/bioscience` ingest/oracle scripts — reproducing a
published experiment's spikes, spike for spike, with only READMEs and Javadoc to explain it, and
`llms.txt` naming only the older `CellTypeConnectome`. The cycle wrote
`docs/internals/neuron-level-connectome-simulation.md`, drift-guarded by
`NeuronLevelConnectomeSimulationExamplesTest` over the committed synthetic connectome (PR #814,
merged). Ran on any node.

### 2026-10-29 — Make the key/value-cache decode faster than the sliding window (condensed)

**Category:** Performance (self-hosted LM generation arc) · **Branch:** `project/plan-20261029-151904` ·
**Plan:** [`PLAN-20261029-kv-cache-decode-host-copies.md`](PLAN-20261029-kv-cache-decode-host-copies.md)

The decode-throughput measurement (PR #768) had found the cache path ~4× slower than the sliding
window on Metal: the single-position decode issued ~30 host-blocking aggregate copy-backs per byte
where the sliding path issued one, so it was dispatch/host-wait bound. The fix makes the copy-back a
property read off the compiled `Scope` rather than something copied back unconditionally —
`AssignmentSupport.containsAssignment` asks each assignment whether it may write an element of an
aggregated argument, so arguments a kernel does not write are not copied back. An initial version
declared this through a new `Computation.getWrittenDestination()`; the owner rejected it (it
duplicated `OutputSupport.getOutputVariable()` and let an implementor contradict the scope) and it was
replaced by the scope-inferred form, with the episode recorded in
`INVESTIGATION-20261031-declared-property-shortcut.md`. Landed as PR #783 with the measured figures in
`training-a-language-model.md`; the decode now issues strictly fewer kernels per byte than the sliding
window. Needed a Metal node for the measurement.

### 2026-10-28 (later) — Give the attention key/value caches an owner the caller can clear and release (condensed)

**Category:** Code Quality (correctness) · **Branch:** `project/plan-20261028-165007` ·
**Plan:** `PLAN-20261028-attention-cache-ownership.md`

The decode-throughput measurement (PR #768) had cashed the KV-cache arc with an unexpected result
and exposed a correctness defect beneath the flagship LM generation path: `CausalLanguageModel.decodeModel`
allocated per-layer caches and handed them back, but the `attention(...)` overload it built took no
cache arguments, so the compiled decode read and wrote the caches `AttentionFeatures.attentionArguments`
allocated internally. The generator's `reset()` therefore cleared orphan buffers (passing its guard
only because the causal mask hides unwritten rows and decode overwrites in order) and `destroy()`
leaked the real caches. The root cause was general — `attentionArguments` allocated caches with no
owner, so every Java `attention(...)`/`transformer(...)` caller (`Llama2`, `MoonbeamMidi`) was in the
same position. The plan added a caller-supplied-cache `attentionArguments`/`attention` overload, used
it from `decodeModel`, deleted the orphan allocation, corrected the javadoc/doc, and added a
fail-on-`master` ownership guard (PR #773, merged). It runs on any backend and hands the performance
follow-up (`d8ad5001`) a decode graph whose cache buffers have a clear owner.

### 2026-10-28 — Measure the self-hosted LM's key/value-cache decode speed (condensed)

**Category:** Proof of Value (self-hosted LM generation) · **Branch:** `project/plan-20261028-004435` ·
**Plan:** [`PLAN-20261028-lm-decode-throughput.md`](PLAN-20261028-lm-decode-throughput.md)

The KV-cache decode had landed byte-identical to the full forward but its throughput — the claim
the whole cycle was justified by — was never measured. The cycle added
`CausalLanguageModelDecodeThroughputTest`, asserting only the robust structural property (fewer
kernels per decoded byte) and reporting wall-clock figures without a host-dependent threshold. The
measurement (PR #768) found the cache ~4× *slower* on Metal and exposed the cache-ownership defect,
which set up the 10-28 (later) and 10-29 cycles. Needed a Metal node.

### 2026-10-27 — Document simulating a spiking neural population, from state to recorded spikes (condensed)

**Category:** Documentation · **Branch:** `project/plan-20261027-081706` ·
**Plan:** `PLAN-20261027-neural-population-simulation-docs.md`

A whole simulation substrate had arrived through the connectome Phase-1 tracker tasks with only
Javadoc — `CounterRandom`/`AR_RANDOM`, `SimulationRunner`, `LeakyIntegrateAndFirePopulation`, the
PDSL move to `domain/graph`, and the new `domain/biology`/`studio/bioscience` modules, none in any
Markdown file — and `shape-and-traversal.md` still predated `TraversalOrdering.bind`. The reference
existed, the connective tissue did not. The cycle wrote `docs/internals/neural-population-simulation.md`
(one spiking population from device-resident state through the LIF step, ring-buffer delay,
connectivity, in-kernel Poisson drive and a `SimulationRunner` run with a device-resident spike
recording), drift-guarded by `NeuralPopulationSimulationExamplesTest`, and brought
`shape-and-traversal.md`, `llms.txt` and the graph/biology READMEs current. Ran on any node.

### 2026-10-26 (later) — Teach PDSL model authoring with a worked tutorial (condensed)

**Category:** Documentation · **Branch:** `project/plan-20261026-165814` ·
**Plan:** `PLAN-20261026-pdsl-authoring-tutorial.md`

The reference corpus was excellent and current (40+ internals pages; `pdsl-language.md` the complete
normative PDSL reference), but the tutorial series (`01`–`09`) taught no PDSL — the declarative
language every trained model states its computation in. With the KV-cache decode landed and the next
proof-of-value steps Metal-gated or heavy, the long-deferred teaching gap was the first category with
reachable work. The cycle wrote `docs/tutorials/10-pdsl-model-definitions.html` with
`PdslTutorialExamplesTest` (every complete PDSL program parses; the final model builds via
`PdslLoader.buildModel` from a synthetic `StateDictionary`), staying inside what already ships and
depending on none of the unbuilt `PDSL_FOR_RESEARCH_AND_EDUCATION.md` features. Ran on any node.

### 2026-10-26 — Decode the self-hosted LM one token at a time with a key/value cache (condensed)

**Category:** Proof of Value (self-hosted LM generation) · **Branch:** `project/plan-20261026-022005` ·
**Plan:** `PLAN-20261026-kv-cache-single-position-decode.md`

With sampling unified, the remaining ceiling on generation was the full-forward-per-byte decode. The
cached single-position `attention(...)` family and `causalMask(shape, position)` already existed; what
the self-hosted LM lacked was a decode path for its **weight layout** — each block stores a fused
`qkv` `(3·dim, dim)` weight and the model stores `rope_inv_freq` once, while the cached overloads want
separate `wq`/`wk`/`wv` and a position-indexed `freqCis`. The plan bridged those shapes (fused→split
projection, inverse-frequencies→position-indexed rotary), built `CausalLanguageModel.decodeModel` over
the same `StateDictionary`, and wrapped it in `KeyValueCacheAutoregressiveModel` sharing the top-p
sampling path, pinned by a byte-identical-to-full-forward assertion at every position (PR #753,
merged). The *measurement* was deferred to Metal — cashed, with a surprise, by the 2026-10-28 cycle,
which found the cache ~4× slower and exposed the cache-ownership defect the 2026-10-28 (later) cycle
plans to fix.

### 2026-10-25 — Expose nucleus (top-p) sampling through the autoregressive generators (condensed)

**Category:** Proof of Value (self-hosted LM generation) · **Branch:** `project/plan-20261025-022810`

`AutoregressiveModel.sampleToken` already implemented nucleus filtering, but no public API could set
`topP`, and `AutoregressiveModel.of(...)` applied a redundant second softmax that flattened the
tempered distribution. The plan measured the two paths' distributions first, then unified both
generators on one `sampleToken` call with the configured temperature and top-p (PR #741, merged).
That settled the sampling strategy and set up the KV-cache decode cycle.

### 2026-10-23 — Document the PDSL language (condensed)

**Category:** Documentation · **Branch:** `project/plan-20261023-025021` ·
**Output:** [`docs/internals/pdsl-language.md`](../internals/pdsl-language.md)

The three attention-correctness cycles all turned on what PDSL builtins do with their operands, yet
`consult` reported no complete PDSL reference. The cycle wrote `docs/internals/pdsl-language.md`
(grammar from `PdslParser`, definition kinds, resolution, imports, a builtin catalog with a
per-operand gradient column) with `PdslLanguageReferenceExamplesTest` parsing every example, and
completed the package Javadoc (merged 2026-10-24). Its teaching companion, Tutorial 10, followed on
2026-10-26.

### 2026-10-17 → 10-22 — Autodiff docs, the reference-gradient fix, readable generation, and honest attention gradients (condensed)

Five cycles that made the reference gradient trustworthy, cashed the first readable self-description,
and closed the attention-gradient arc. **10-17 (Documentation,** PR #670**)** wrote
`docs/internals/automatic-differentiation.md` and named the silent full-Jacobian fallback as a known
limit. **10-18 (Code Quality,** PR #675**)** fixed that fallback (`GradientFeatures.jacobianGradient`
produced a nondeterministically wrong weight gradient for the 256×64 output projection; hoisted
kernel-index variables now take a 64-bit type). **10-19 (Proof of Value,** PR #685**)** landed the first
readable self-description, establishing by investigation that an earlier space-collapse was the *model*,
not the decoder — so the only acceptable fix was a better-generalizing model, not a weakened assertion.
**10-21/10-22** (PRs #697, #716) made every learnable operand of every attention variant receive its
gradient: `sequenceCrossAttention` and `TransformerResamplingFeatures.resamplingLayerBlock` had buffered
K/V through fixed tensors (zero gradient to their projection weights), and the three
`differential_attention*` layers froze the per-head λ at initialization — both made trainable and pinned
by finite difference, apart from the SAME resampling site deferred to the cycle that first fine-tunes
that autoencoder.

### Earlier (Sep–Oct 2026, condensed) — the self-hosted LM track from feasibility to readable generation

The current self-hosted LM arc was set up by a run of cycles now fully cashed (plans since removed;
see git history). The **2026-09-26** native-runtime-lifecycle docs (PR #562) completed the internals
corpus from Producer to released memory and restarted this log (the prior one was deleted 2026-04-06).
**2026-09-29** overturned the February "fine-tune infeasible" verdict by re-measuring the transformer
backward pass. **2026-09-30** (PR #596) trained the first tiny byte-level causal transformer from
scratch — adding causal sequence attention, a trainable embedding, a byte tokenizer and `1/rows` NLL
normalization, all reused since. **2026-10-05** built the generation path
(`SlidingWindowAutoregressiveModel`) and found per-step backward cost, not the model, held the run at
the unigram rate. **2026-10-09** (PR #628) replaced the ~17-billion-term full-Jacobian weight gradient
with a structure-aware vector-Jacobian product (training step 3.6 s → 0.35 s), beating the unigram
baseline for the first time and surfacing the output-projection defect the 10-18 cycle fixed.
(Context: March 2026 landed the compilation-pipeline and ML-inference internals docs; April–September
2026 was heavy agent-infrastructure investment — FlowTree, ar-manager, enforcement/test-integrity.)
