---
status: proposed
created: 2026-12-05
closed:
tracker: [6fb02eb7-7b87-4bc9-aa57-a3fce249dbc8]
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

## Estimated complexity

**Medium.** The crash is already attributed to one operation and one shape, and
the test is the proof — but the work is gated on reproducing a native OpenCL abort
without direct access to the ROCm fleet, and the fix may reach into the
delta/`subset`/`concat` expression machinery. It could grow to **large** if the
root cause is a general defect in the subset/concat Jacobian construction rather
than an OpenCL-rendering issue.
