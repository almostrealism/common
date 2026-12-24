---
status: completed
created: 2026-12-05
closed: 2026-12-16
tracker: [6fb02eb7-7b87-4bc9-aa57-a3fce249dbc8, d3d83e6e-7871-4047-bd02-61faa8b3fdcc]
---

# Fix the OpenCL native VM crash in RotaryEmbeddingGradientTests.ropeFormulaGradientRealistic

Plans tracker task **6fb02eb7-7b87-4bc9-aa57-a3fce249dbc8** — *"test-cl (1) OpenCL
forked VM crash in engine/utils Group 1 (no crash-report artifact)"* — in the
release under development (the one whose name matches the root `pom.xml` version).

## Motivation

Master run 47434043969 (commit `a37acc07711e`, 2026-12-04), job 145408968304
"Run Utils Tests (Group 1)" on the OpenCL lane (`test-cl`, `AR_HARDWARE_DRIVER=native,cl`,
ROCm/AMD), died with:

```
[ERROR] The forked VM terminated without properly saying goodbye. VM crash or System.exit called?
[ERROR] Process Exit Code: 134
```

Master runs are never retried, so a crash on a required lane leaves master red.
The crash is **not** a one-off: every subsequent master run of `analysis.yaml`
that reached `test-cl (1)` between 2026-12-04 and 2026-12-05 died the same way.
That is seven consecutive runs, from head `1b0281f16f73` through `6f5699b2f448`
(run 47571274182). Each crash came on `ropeFormulaGradientRealistic`, with exit
code 134, 1–2 s after the test started. The only run without the crash failed
in `build` and never reached the test lanes. Test order varied between these
runs: in run 47571274182 the `Medium` component tests and
`ropeFormulaGradientLarge` ran and passed first. The crash therefore does not
depend on which test precedes it.

The task was filed with the cause unconfirmed and "no individual test named."
The planning investigation resolved both points, so the task is now actionable:

- **Exit code 134 is SIGABRT** — an abort, not `137`/SIGKILL (OOM). It is also
  **not** the previously-fixed OpenCL stack-overflow crash. That earlier failure
  killed the process outright (`139`, no `hs_err`), and its fix —
  `CLProgram.compile()` building on a 64 MB stack thread (`COMPILATION_STACK_SIZE`)
  — is already in master and predates this commit.
  134 does **not** rule out a native segmentation fault, though. When HotSpot
  catches a fatal signal in native code (a SIGSEGV inside the OpenCL driver, for
  instance), it writes an `hs_err_pid*.log` and then calls `abort()`, so the fork
  exits with 134. The candidates are therefore: a JVM-handled native fault (most
  likely an out-of-bounds access in the driver or kernel), a C/C++ `abort()` or
  assertion inside the ROCm runtime or compiler, or a glibc heap-corruption abort.
  Only the `hs_err` file or the abort message, which this lane does not collect
  (see the CI dependency below), can tell them apart.
- **The crashing test is named** by the `CrashAttributionRunListener` breadcrumb
  (registered in `engine/utils/pom.xml`; it prints to the fork's stdout, which
  lands in the GitHub console log, not in a surefire XML). In the raw job log the
  last `testStarted=` with no matching `testFinished=` is
  `ropeFormulaGradientRealistic(org.almostrealism.ml.test.RotaryEmbeddingGradientTests)`
  — an `engine/utils` test class. It crashed ~1.5 s after starting; its sibling
  `ropeFormulaGradientLarge` (same 262 K-element Jacobian, different shape)
  finished immediately before.

The operation is a RoPE-formula Jacobian: `RotaryEmbeddingGradientTests.ropeFormulaGradientRealistic`
runs `result.delta(x)` over `input * cos(freqs) + rotateHalf(input) * sin(freqs)`
at `batch=1, heads=2, seqLen=16, rotaryDim=16` (512-element output, 512×512
Jacobian), built from `subset`, `concat`, `repeat`, `cos`, `sin`, `multiply`,
`add`, and evaluated on the ROCm OpenCL backend. A SIGABRT here is a native fault
in a specific compiled gradient kernel for a specific shape — the kind of defect
this project treats as a real bug to fix, not as noise.

## Scope

This plan covers resolving the native crash in that one operation. The test
itself lives in `engine/utils`; the gradient machinery it exercises lives in
`compute/algebra` (the subset/concat/delta computations) and `base/code` (the
expression trees they build), with the OpenCL backend in `base/hardware`.

In scope:

- Reproduce `RotaryEmbeddingGradientTests.ropeFormulaGradientRealistic` on an
  available accelerator host and characterise backend-specificity (does it abort
  on OpenCL only, or also on native/Metal/CUDA?).
- Diagnose the abort by inspecting the **generated kernel** for the RoPE-formula
  delta (the `subset`/`concat` gradient path is the leading suspect) via
  `ar-profile-analyzer`, before adding any framework probe.
- Fix the production cause — in the delta/`subset`/`concat` computation machinery
  (`compute/algebra`, with the expression trees in `base/code`) or the OpenCL
  backend (`base/hardware/.../cl`) — so the existing test passes on the OpenCL lane.

Explicitly **out of scope** (named as a dependency / follow-up, not widened into
this branch):

- Adding crash-report collection to the OpenCL (and other GPU) test lanes. That is
  CI work under the CI-file lock and must land on a `ci/...` branch; it is filed
  as task **d0e24cf4-d981-44c6-9b9b-c93e53434398**. It does not fix the crash, but
  it is what makes any *future* OpenCL fork crash attributable with the abort
  message instead of only the console breadcrumb.
- The existing test must not be weakened to go green (no shrunk dimensions, no
  raised `@TestDepth`, no skip-gating). `ropeFormulaGradientRealistic` is the
  specification; it is fixed by production code, not by editing the test.

## Approach

Grounded in the code as it stands:

1. **Establish reproduction and backend-specificity.** Run
   `RotaryEmbeddingGradientTests.ropeFormulaGradientRealistic` (a bounded
   single-method selection) under each backend the host offers. The ideal host is
   the ROCm/AMD OpenCL fleet, but no FlowTree label exposes it; the best available
   accelerator host is macOS, which offers both Metal and Apple's OpenCL
   (`AR_HARDWARE_DRIVER=cl`) plus the native CPU path. Run the method under
   `native`, `mtl`, and `cl` and record which abort/pass. If the SIGABRT
   reproduces on Apple OpenCL or any available backend, diagnose it there; if it
   reproduces on none, see the fallback below. The sibling `ropeFormulaGradientLarge`
   (passes) and the isolated-component tests (`rotateHalfGradient*`,
   `inputTimesCosGradient*`, `concatGradient*`, `subsetGradient*`,
   `rotateHalfTimesSinGradient*`) in the same class are the natural differential:
   run them to localise which sub-operation and which shape triggers the abort.
   Note that the component tests exist only in `Tiny` and `Medium` sizes (the
   largest at `@TestDepth(1)`); none runs at the `(1,2,16,16)` shape that crashed.
   Localising by shape therefore needs **new** test methods that call the existing
   component helpers at that shape. Adding them is allowed; changing the existing
   methods is not. The helpers are private methods of the same class, each taking
   `(name, batchSize, heads, seqLen, ...)`. The last argument is `rotaryDim` for
   `rotateHalfGradient`, `inputTimesCosGradient` and `rotateHalfTimesSinGradient`,
   but `dim` for `subsetGradient` and `halfDim` for `concatGradient`. The crashing
   shape is therefore `(1, 2, 16, 8)` for `concatGradient`, not `(1, 2, 16, 16)`.

   Reproduce with the same evaluation path the test uses. `ropeFormulaGradient`
   calls `TestFeatures.kernelTest(name, supply, validate, false, false, true)`, so
   only the **optimized** mode runs. It adds the assignment of the delta into a
   pre-allocated 262 144-element output to an `OperationList`, together with a
   `copy` of that output into a second collection, and runs `op.optimize()`.
   The direct `p.get().evaluate()` and plain `OperationList` modes are disabled.
   A reproduction that evaluates the delta some other way may compile different
   kernels, and so may miss the crash.

2. **Read the generated kernel, don't theorise.** Per the kernel-behaviour rule,
   load the operation profile (the test writes `results/ropeRealistic.xml`) in
   `ar-profile-analyzer` and inspect `get_source` and the argument offsets/sizes
   for the delta kernel. One caveat: the test calls `profile.save(...)` only after
   `kernelTest` returns. A run that aborts the VM therefore writes **no** profile.
   On a host where the crash reproduces, the source has to come from a run that
   does not abort. Options are a passing backend, which renders different source
   for the same tree, or a reproduction that saves the profile before it executes
   the kernel. Otherwise the analyzer has nothing to load. A SIGABRT on OpenCL
   most often means an out-of-bounds device access or a glibc heap abort from a
   mis-sized buffer in a generated `subset`/`concat` gradient kernel — which is read directly off the generated
   source and its argument bindings, not inferred from execution ordering. (A
   driver-internal fault is also possible, as Motivation explains, and would leave
   the generated source looking correct. If it does, the CI hs_err collection is
   the next source of evidence.) The
   subset/concat delta is built by `CollectionSubsetComputation` and
   `CollectionConcatenateComputation` (both extend
   `TransitiveDeltaExpressionComputation`; the subset computation materialises its
   Jacobian through `createProjectionMatrix()`); confirm whether this shape drives a
   bad index or buffer size there.

3. **Fix at the expression/computation level.** If the generated kernel is wrong
   (bad bound, redundant brackets masking an unmerged n-ary op, a mis-sized
   argument), the defect is in how the `Expression` tree for the delta is built or
   simplified, or in how the OpenCL `LanguageOperations` renders it — fixed there,
   never by post-processing source or relaxing a compiler/driver limit. If the
   crash is specific to the OpenCL backend's handling of a construct the other
   backends accept (the recurring CL-vs-Metal builtin/typing divergence class),
   the fix belongs in the OpenCL backend (`base/hardware/.../cl`), respecting the
   `TraversalOrdering`/interface contracts rather than adding a parallel variant.

4. **Prove it.** `ropeFormulaGradientRealistic` and its siblings pass; run the
   relevant bounded selection from `RotaryEmbeddingGradientTests` under the
   available backends with explicit timeouts, and run the build validator. CI's
   OpenCL lane on master is the final arbiter for the ROCm-specific path.

**Fallback if it cannot be reproduced on any available host.** OpenCL on ROCm is
not reachable from a FlowTree node, and Apple's OpenCL differs from AMD's, so the
abort may not reproduce locally. The task's second clause, *confirmed transient
and no longer recurs on master*, is **not** available. The crash recurs on every
master run that reaches the lane (see Motivation), so it is deterministic on the
ROCm fleet. If the crash cannot be reproduced locally, diagnosis has to move to
the fleet:

- (a) Land the CI crash-report-collection follow-up (task d0e24cf4) first. The
  next master run then captures the `hs_err_pid*.log` and abort message from
  `test-cl`.
- (b) Diagnose from that evidence. The generated kernel source can still be
  read from a non-aborting backend, because the `Expression` tree is the same.
- (c) Verify any fix on the OpenCL lane itself, on a PR or a master run.

Do **not** mark the task done on "could not reproduce", and do not close it as
transient. Only a fix that turns `test-cl (1)` green closes it.

## Success criteria

A reviewer can confirm the task is done when:

- **Fixed:** `RotaryEmbeddingGradientTests.ropeFormulaGradientRealistic` (unchanged
  — same dimensions, `@TestDepth(3)`, timeout) passes on the OpenCL lane on master,
  the diagnosis names the native cause (from the generated kernel), and the fix is
  production code in the gradient/`subset`/`concat` machinery or the OpenCL backend.
  The full `RotaryEmbeddingGradientTests` class still passes on the other backends
  (no regression), and the build validator is clean.

The task's original second outcome, *confirmed transient*, was dropped. The
crash has recurred on every master run that reached the lane since it was filed
(see Motivation), so that outcome cannot be met.

## Dependencies and open questions

- **Reproduction host (open question for the approver).** There is no FlowTree
  label for the ROCm/AMD OpenCL fleet; the accompanying workstream settings pin
  `platform: macos` because macOS is the only accelerator host available and it
  offers Metal + Apple OpenCL + native for differential testing. The approver
  should know that a ROCm-specific abort may not reproduce on Apple OpenCL. In
  that case the fallback applies: CI crash-report collection first, then
  diagnosis and verification on the ROCm lane itself.
- **CI dependency (out of scope here).** Task **d0e24cf4-d981-44c6-9b9b-c93e53434398**
  adds crash-report collection to the GPU lanes on a `ci/...` branch. It is not a
  blocker for a fix that reproduces locally, but it is the only route to the abort
  message and the `hs_err_pid*.log` (`tools/ci/extract-crash-reports.sh` already
  collects both on the CPU lanes) if the crash is reproducible only on the CI fleet.
  If local reproduction fails, the approver may want that follow-up to land
  **before** this task is worked: without the `hs_err` the native cause has to be
  guessed.
- **Determinism.** On the ROCm fleet, the crash is deterministic. It recurs on
  every master run that reaches `test-cl (1)`, whatever the test order (see
  Motivation). The same-size `ropeFormulaGradientLarge` passed whenever it ran
  before the crash (the original run and run 47571274182), which points at the
  `(1,2,16,16)` shape rather than the Jacobian size.
  Whether it is deterministic on other OpenCL implementations is still unknown
  until step 1 is run.
- **Master stays red until this lands.** `test-cl (1)` fails on every master
  run, so master is red for as long as this task is open. That raises the
  priority of both this task and the CI crash-report follow-up. A `ci/...`
  change that collects the abort evidence could land quickly and turn an
  investigation without evidence into one that has it.

## Implementation progress (2026-12-08)

- **New evidence from the fleet.** The `test-cl (1)` console logs carry the glibc
  abort message the plan was missing: `free(): invalid pointer` (run 47978866939) and
  `free(): invalid next size (fast)` (run 47607036343), each followed by `Aborted`,
  0.9–1.3 s into `ropeFormulaGradientRealistic`. Neither prints a HotSpot fatal-error
  header. That is host heap corruption — something wrote past the end of a small
  host allocation — and not a JVM-handled signal in the driver.
- **Step 1, reproduction.** On macOS the whole `RotaryEmbeddingGradientTests` class
  passes under `native`, `cl`, `mtl` and `native,cl` with the lane's flags
  (`FP32`, `AR_HARDWARE_MEMORY_SCALE=7`). macOS's allocator does not abort on a small
  overrun, so a host-side overrun can be silent there. New component tests at the
  crashing shape (`rotateHalfGradientRealistic`, `inputTimesCosGradientRealistic`,
  `rotateHalfTimesSinGradientRealistic`, `subsetGradientRealistic`,
  `concatGradientRealistic`) let the next lane run show which sub-operation aborts.
- **Step 2, the generated kernels.** The five OpenCL kernels for the Realistic delta
  were read from the saved profile (`ar-profile-analyzer`'s `load_profile` failed,
  so the XML was read directly) and every buffer index was evaluated over the whole
  work range. All indices are in bounds. The assignment kernel runs 1024 work items,
  each with 256 unrolled stores (Large: 2048 × 128). The delta's output shape counts
  1024 items, and `Assignment` adapts its `memLength` to that count, so the unroll is
  expected. New tests `ropeFormulaGradient{Tiny,Large,Realistic}Values` check every
  Jacobian element against the closed form. They pass on Apple OpenCL, native and
  Metal, so the expression tree and its rendering are correct.
- **Step 3, a host overrun fixed.** `NativeMemoryProvider.setMem(RAM, …, Memory, …)`
  passed a copy from a CL or CUDA buffer to the registered bulk writer, which reads
  straight into the native destination's raw address with no bound. A copy longer
  than the destination silently overwrote the neighbouring heap
  (`CrossProviderMemoryCopyTest.clToNativePastEndIsRejected` fails without the
  check). The range is now checked first (`RAM.checkRange`). The RoPE tests on macOS
  never trip the check, so it is not yet shown to be this crash's cause.
- **Open.** The fix has to be confirmed on the ROCm lane. If the lane still aborts,
  or now fails with the range exception, its log names the offending transfer. If
  neither happens, the CI crash-report follow-up (task d0e24cf4) is next.

## Implementation progress (2026-12-11)

- **The range check did not stop the crash.** Master run 48665303680 aborted the same
  way (`free(): invalid pointer`, exit 134) on `ropeFormulaGradientRealisticValues`,
  straight after `CLOperatorMap source length is 103760 characters`. Task d3d83e6e
  carries this.
- **Why that kernel is so large.** `CollectionFeatures.a(result, value)` traverses the
  delta until one work item holds at most `ScopeSettings.preferredStatements` (256)
  elements. For `(1,2,16,16)` that is exactly 256 (`1024x256`); for the Large shape
  `(1,4,8,16)` it is 128 (`2048x128`), which is why Large produced half the source.
  Each of the 256 statements re-evaluated the same `cos(freqs[row])` and
  `sin(freqs[row])`, and the common-subexpression pass hoisted neither, for two reasons:
  - `Quotient.tryBoundedRemainderSimplify` classified a constant offset by its factors,
    so `(256 * i + k) / 512` folded to `i / 2` only for odd `k`. Every even `k` kept
    the unsimplified row index, and the 12 replacement slots of the scope were spent
    on 12 of those index variants.
  - `Sine`/`Cosine` (every `UnaryMathFunction`) were built without `process()`, so the
    active `ExpressionCache` never counted them. Only their per-statement parents, all
    different, were counted, so the functions were never offered for replacement.
- **Fix (expression level).** Constant terms are now added together and dropped as a
  bounded remainder when that is sound. `UnaryMathFunction` nodes are processed like
  `Sum`/`Product`/`Exponent`. On Apple OpenCL (`native,cl`, FP32) the assignment kernel
  shrank from 96,450 to 66,331 characters, with one `cos` and one `sin` per work item
  instead of 256 of each. Its total time over 261 invocations fell from 1.55 s to 0.36 s.
  The ROCm source (FP64) should shrink in proportion, from 103,760 to about 71,000.
  The Jacobian values are unchanged; `ropeFormulaGradient*Values` check every element.
- **Still unproven on ROCm.** The abort does not reproduce on Apple OpenCL, before or
  after the change. Whether the smaller kernel stops the crash can only be confirmed
  on the `test-cl` lane of this branch's pull request. If it still aborts, the next
  step is CI crash-report collection (task d0e24cf4).

## Estimated complexity

**Medium.** The crash is already attributed to one operation and one shape, and
the test is the proof — but the work is gated on reproducing a native OpenCL abort
without direct access to the ROCm fleet, and the fix may reach into the
delta/`subset`/`concat` expression machinery. It could grow to **large** if the
root cause is a general defect in the subset/concat Jacobian construction rather
than an OpenCL-rendering issue.
