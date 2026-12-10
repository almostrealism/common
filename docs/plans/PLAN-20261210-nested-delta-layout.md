---
status: completed
created: 2026-12-10
closed: 2026-12-10
tracker: [7c04525e-bfb6-4745-b4c5-ddae99057466]
---

# Masked expressions lose their mask when differentiated (nested delta of an element-wise op)

Plans tracker task **7c04525e-bfb6-4745-b4c5-ddae99057466**, *"Nested delta of an
element-wise op evaluates with misplaced off-diagonal entries"*, in the release under
development (the one whose name matches the root `pom.xml` version).

## Outcome

The defect is in the **delta-of-delta construction**. Evaluating `tanh(x).delta(x)` on its own is
correct for n > 1. The root cause is one line in `base/code`, and it is wider than the task
describes:

- `io.almostrealism.expression.Mask.delta` returns `getMaskedValue().delta(target)` and **drops
  the mask**. A `Mask` is what `Conditional.of(condition, value, 0)` produces whenever one branch
  is the constant zero. The expression-level derivative of any such conditional therefore
  carries the derivative of the masked branch into every element, including the elements the
  condition switches off.
- Every first-order Jacobian of an element-wise unary op is built as
  `diagonal(cofactor)` (`chainRuleDelta` → `expandAndMultiply` → `diagonal`), and the product
  rule builds it the same way. `DiagonalCollectionExpression` writes each entry as
  `conditional(row == col, v, 0)`, which is a `Mask`, so differentiating that Jacobian again
  loses the `row == col` guard. The off-diagonal entries of the second-order result then
  repeat the diagonal: entry `[a][b][c]` becomes `f''(x_a)·δ(a,c)` for every `b`.
- The same defect also corrupts **first-order** Jacobians and **reduced (training) gradients**
  of a conditional with a literal-zero branch and a target-dependent other branch. For
  `x > 1 ? 2x : 0` at `x = (0.2, 0.7, 1.5, 2.5)`, the full Jacobian has `d[0]/d[0] = 2`
  (correct value 0), and both reduced deltas (`OUT` and `IN`) evaluate to `[2, 2, 2, 2]`
  (correct value `[0, 0, 2, 2]`).

The fix makes `Mask.delta` re-apply its mask to each element of the masked value's delta, while
keeping the sparse single-column shortcut (`uniqueNonZeroOffset`) that the delta of a masked
reference relies on. `ExpressionDeltaCoverageTests` gains n > 1 nested-delta tests for several
element-wise ops, a direct `diagonal` Jacobian test, and full and reduced zero-branch conditional
tests, all checked against central differences. The work is three commits (see
[Commit breakdown](#commit-breakdown)). No Maven module, `pom.xml` or CI file changes.

## Diagnosis

### The task's reading of the failure was inverted

The task reports that the central difference was 0.742 and the analytic second-order delta was 0.
`TestFeatures.assertEquals(String msg, double expected, double actual, double delta)` formats its
failure as `msg(actual != expected)`. `assertDeltaMatchesCentralDifference` passes the numeric
value as `expected` and the analytic value as `actual`. So `d[1]/d[0](0.742 != 0.0)` means the
**analytic** value is 0.742 and the **central difference is 0**. The central difference is
right: entry 1 of the flattened 3×3 forward Jacobian is `J[0][1]`, which is identically zero, so
its derivative is zero. The analytic second-order Jacobian is wrong. Its value at that position,
0.7425, is `f''(x_0) = -2·tanh(x_0)·(1 - tanh²(x_0))` at `x_0 = -0.8`, which belongs only at
`[0][0][0]`.

### Evidence

Temporary diagnostic methods were added to `ExpressionDeltaCoverageTests`, run only with that
class (JNI/CPU backend, `get().evaluate()` and, where noted, `evaluate()`), and then removed. All
inputs were `x = (-0.8, 0.3, 1.1)` unless stated otherwise.

| Diagnostic | Result | Reading |
|---|---|---|
| `tanh(x).delta(x)` standalone, `get().evaluate()` and `evaluate()` | `diag(0.5591, 0.9151, 0.3592)`, zeros off the diagonal | First-order layout is **correct** |
| Same for `sin`, `exp`, `x*x` | Correct diagonals (`cos x`, `exp x`, `2x`), zeros elsewhere | Not specific to `tanh` |
| `tanh(x0 + 1e-3, …).delta(…)` | Only `[0][0]` changes (0.5591 → 0.5598) | The forward Jacobian used by the central difference is right, so the numeric second derivative is right |
| `tanh(x).delta(x).delta(x)`, shape `(3,3,3)` | 0.7425 at flat 0, 3, 6; -0.5332 at 10, 13, 16; -0.5751 at 20, 23, 26 | `[a][b][c] = f''(x_a)·δ(a,c)` for **every** `b`; correct is `δ(a,b)·δ(a,c)·f''(x_a)` (flat 0, 13, 26 only) |
| Same for `sin`, `exp`, `x*x` | Same pattern (`-sin`, `exp`, `2`) | Not specific to `tanh` or the `Difference` cofactor |
| Class of `tanh(x).delta(x)` | `ReshapeProducer` over `DiagonalMatrixComputation` | First-order Jacobian is a diagonal computation |
| `diagonal(x).delta(x)`, class `TraversableDeltaComputation` | `[a][b][c] = δ(b,c)` for every `a` | The expression-level delta of the diagonal drops `row == col` |
| `diagonal(x.multiply(2)).delta(x)`, class `ReshapeProducer` (chain rule) | `[a][b][c] = 2·δ(a,c)` for every `b` | Same loss through the `InputStub` chain-rule path |
| `diagonal(sin(x)).delta(x)` vs central differences | Fails at `d[1]/d[0]`: analytic 0.6967, numeric 0 | A **first-order** Jacobian of `diagonal(...)` is wrong |
| `multiply(identity(3), sin(x).traverse(1).repeat(3)).delta(x)` | `cos(x_a)` at flat 0, 13, 26 only | The same matrix built as a product (no `Mask`) differentiates correctly |
| `greaterThanConditional(x, 1, 2x, c(0.0)).delta(x)` vs central differences, `x = (0.2, 0.7, 1.5, 2.5)` | Fails at `d[0]/d[0]`: analytic 2, numeric 0 | A first-order Jacobian of a zero-branch conditional leaks the masked branch |
| Same, `delta(x, OUT, null)` and `delta(x, IN, null)` via `evaluate()` | `[2, 2, 2, 2]` for both (correct `[0, 0, 2, 2]`) | **Reduced (training) gradients are wrong** |
| Same with the zero branch written `x.multiply(0.0)` | `[2, 2, 2, 2]` | The product folds to zeros, so it is still a `Mask` |
| `conditionalDelta` (branches `2x` and `3x`), `rectify(2x - 1)` | Pass | Two non-zero branches, and `rectify`'s own rule, are unaffected |
| Existing `differenceDelta` (n = 1) | Passes | With one element `row == col` always holds, so a lost mask is invisible |

The `ar-profile-analyzer` was the intended first tool (CLAUDE.md Rule 3b). A profile of the
diagonal-delta diagnostic was saved, but the analyzer's Java CLI failed to load it and printed
only JVM deprecation warnings. The evaluated values above pin the defect without the generated
source. Commit 1 should retry `get_source` on the `δdiagonal` kernel to confirm that the
`row == col` guard is missing from the generated code, and confirm afterwards that it is present.

## Survey

### Delta of element-wise ops

`CollectionProducer.delta(target, axis, weight)` is the single entry point. It handles the
identity cases: `cannotMatch` gives zeros, and `refersTo` gives `identity(...)` (an
`IdentityMatrixComputation`) for the full Jacobian. Everything else goes to
`CollectionProducerComputationBase.deltaDependent`. For the full Jacobian (`ReduceAxis.NONE`) it
tries, in order:

1. `deltaElementMatrix`, built from the `deltaElement(i)` partials. This applies only when each
   dependent input has the output's size or a single element.
2. `deltaInput`, when the target is an input that is not a match root.
3. `deltaChainMatrix`: `matmul(deltaPartial(in), in.delta(target))`. Here `deltaPartial` replaces
   the input with an `InputStub` and differentiates the regenerated computation with respect to
   it.
4. `deltaMatrix`. For `TraversableExpressionComputation` this is a `TraversableDeltaComputation`
   that differentiates the computation's `CollectionExpression` element by element through
   `DeltaCollectionExpression`: `getValueAt(i).delta(target).getValueAt(j)`.

For a reduced delta it tries `deltaElementReduced`, `deltaInput` and the chain rule, and
otherwise falls back to `jacobianContraction`, which forms the full Jacobian above and contracts
it.

Element-wise unary ops (`UnaryCollectionComputation`: sine, cosine, `tanh`, …) override
`deltaDependent` for `NONE` with
`TraversableExpressionComputation.chainRuleDelta(target, input, cofactor)`. That computes
`expandAndMultiply(cofactor.flatten(), input.delta(target))`. When `input.delta(target)` is an
identity, `MatrixFeatures.expandAndMultiply` returns `diagonal(cofactor)`, a
`DiagonalMatrixComputation` over a `DiagonalCollectionExpression`.
`CollectionProductComputation.deltaDependent` (the product rule) also calls `expandAndMultiply`,
so `x*x` gives a sum of two diagonals. Exponential, logarithm and exponent have rules of their
own; exponent also calls `expandAndMultiply`.

### Jacobian layout for an n-element input

For an output of shape `S` and a target of shape `T`, the Jacobian has shape `S.append(T)`, flat
index `i·|T| + j`. A diagonal Jacobian is `DiagonalMatrixComputation(shape(n, n).traverse(1))`.
`DiagonalCollectionExpression.getValueAt(index)` splits the index into `(row, col)` and returns
`conditional(row.eq(col), values.getValueAt(row or col), e(0))`.
`Conditional.of(cond, value, 0)` turns this into `Mask.of(cond, value)`. Evaluated directly the
mask is honoured, so the standalone first-order Jacobian is correct.

### What changes when the operand is itself a delta

A first-order Jacobian is no longer element-wise in its input: its size is `n²` and the cofactor
has `n` elements, so `deltaElementMatrix` returns null. The second delta therefore goes through
`deltaChainMatrix` (cofactor depends on `x`) or `deltaMatrix` (the target is the diagonal's input
itself). Both end in the **expression-level** delta of `DiagonalCollectionExpression`:
`Mask.delta`, which returns the masked value's delta with the mask discarded. The first-order
path never takes the expression-level delta of a `Mask` for these ops, because `chainRuleDelta`
works at the producer level. That is why the defect shows up only once nesting puts a diagonal in
the operand. Conditionals with a zero branch reach the same expression-level delta at first
order, through `deltaMatrix` and `jacobianContraction`.

## Root cause

```java
// base/code/src/main/java/io/almostrealism/expression/Mask.java
@Override
public CollectionExpression delta(CollectionExpression target) {
    return getMaskedValue().delta(target);
}
```

A `Mask` is `condition ? value : 0`. Its derivative is `condition ? d(value)/dx : 0`. Like
`Conditional.delta`, it treats the condition as independent of the target (the boundary where the
condition flips has measure zero). The override returns `d(value)/dx` unconditionally. It has no
javadoc, and it dates from an early change that introduced index-matching collection expressions
for `InstanceReference.delta`. It most likely meant to preserve that sparse structure for masked
references. Dropping the mask was never a stated intent, and no test covered it, because every
existing delta test either has n = 1 or uses conditionals without a literal-zero branch.

`Conditional.delta` (the superclass) is correct. The defect is only in the `Mask` override.

## Fix

Replace the body of `Mask.delta` so it re-applies the mask to every element of the masked value's
delta:

- element `j` of the result is `withMaskedValue(d.getValueAt(j))`, that is
  `Mask.of(getMask(), d.getValueAt(j))`, where `d = getMaskedValue().delta(target)`;
- `uniqueNonZeroOffset` delegates to `d`. Masking only zeroes entries, so a column that was the
  unique non-zero candidate of `d` stays the unique candidate. This is the same reasoning
  `ConditionalIndexExpression` and the row-monomial notes on `CollectionProductComputation` use.

This keeps the single-column shortcut that `InstanceReference.delta` (an
`ExpressionMatchingCollectionExpression`) provides to masked references. Two of those are
`CollectionVariable.getValueAt` reading through a `TraversalOrdering` with holes, and the
`ArrayVariable` reference masking when `ScopeSettings.enableInstanceReferenceMasking` is on (it is
off by default).

**Placement.** Masking a `CollectionExpression` element by element is a general operation on
`CollectionExpression`, not something private to `Mask`. Search first for an existing
mask-preserving collection expression. If there is none, add it as a method on
`CollectionExpression` (for example `masked(Expression<Boolean> mask)`, returning a
`CollectionExpressionAdapter` that overrides `getValueAt` and `uniqueNonZeroOffset`).
`Mask.delta` becomes `getMaskedValue().delta(target).masked(getMask())`. Do not create a helper
or utility class.

**Rejected alternative.** Deleting the override so that `Conditional.delta` applies would also be
correct. But `ExpressionFeatures.conditional(...)` builds the result with
`CollectionExpression.create`, which has no `uniqueNonZeroOffset`. That would turn every
masked-reference Jacobian into a dense one in generated code, a structural regression that
`ReducedDeltaRulesTest`-style `largestComputation` assertions and kernel size would expose.

**Not changed:** `DiagonalCollectionExpression`, `DiagonalMatrixComputation`,
`expandAndMultiply`, `chainRuleDelta` and the Jacobian layout. They are correct; a closed-form
delta rule for `DiagonalMatrixComputation` would hide the `Mask` defect instead of fixing it,
leaving zero-branch conditionals broken. Do not change the generated-source rendering
(CLAUDE.md: fix the expression, not the renderer).

## Tests

All in `engine/utils/src/test/java/org/almostrealism/collect/computations/test/ExpressionDeltaCoverageTests.java`,
checked against central differences of the framework's own forward computation through the
existing `assertDeltaMatchesCentralDifference`. The existing `differenceDelta` (n = 1) stays as
it is; the new tests are added beside it. Every test gets an explicit `timeout`.

1. **Nested deltas, n = 3, several element-wise ops.** `x -> op(x).delta(x)` at
   `(-0.8, 0.3, 1.1)` for `tanh`, `sin`, `exp` (each a `UnaryCollectionComputation` or its own
   rule) and `x.multiply(x)` (the product rule). If they exist as producers, also `cos` and
   `sigmoid`. These fail before the fix at the first off-diagonal row (`d[1]/d[0]` for `tanh`)
   and pass after it.
2. **First-order Jacobian of `diagonal`.** `x -> diagonal(sin(x))` at n = 3, which also covers
   the `InputStub` chain path, plus `x -> diagonal(x)` for the `deltaMatrix` path.
3. **Zero-branch conditional, full Jacobian.** `x -> greaterThanConditional(x, t, 2x, c(0.0))` at
   `(0.2, 0.7, 1.5, 2.5)`, with points away from the threshold, plus the `greaterThan(x, c(0.0),
   x, c(0.0))` form that the `CollectionFeatures` javadoc shows as a ReLU.
4. **Zero-branch conditional, reduced deltas.** Add an `assertReducedDeltaMatchesCentralDifference`
   helper that checks `delta(x, OUT, w)` against `wᵀJ` and `delta(x, IN, t)` against `J t`, with
   `J` from central differences and non-uniform `w` and `t`. Apply it to the conditional in 3.
   This is the path a training gradient takes.

Run before and after the fix: `ExpressionDeltaCoverageTests`, `ReducedDeltaRulesTest`,
`ReducedDeltaTest`, `TraversableDeltaComputationTests`, `MaskedSumReorderingTests`,
`InequalityComparisonComputationTests`, `ExpressionStructureTests`. Run them as bounded selections
of at most five classes per invocation. `DenseVectorJacobianProductTest` and
`ConvolutionJacobianGradientTest` hit the sandbox's direct-buffer limit locally (this happened on
the baseline in an earlier session), so CI decides those.

## Blast radius

The defect is reached wherever an **expression-level** delta (`TraversableDeltaComputation` /
`DeltaCollectionExpression`) differentiates an expression containing a `Mask` whose masked value
depends on the target. That happens on these paths: `deltaMatrix` for computations with no rule
of their own, `deltaPartial` inside the chain rule, and `jacobianContraction` for reduced deltas
that fall back to the full Jacobian.

| Path | Affected now | After the fix |
|---|---|---|
| Second-order derivatives through any element-wise op, n > 1 (gradient of a gradient, Hessians, curvature or gradient-penalty terms) | Wrong off-diagonal entries | Correct |
| First-order and reduced deltas of `diagonal(v)` with `v` depending on the target (`TransformMatrixFeatures` builds `diagonal(concat(scale, 1))`) | Wrong | Correct |
| First-order and reduced deltas of `greaterThan`/`lessThan`(`Conditional`) with a literal-zero branch and a target-dependent other branch, e.g. `TemporalFeatures` `greaterThan(slope, c(0.0), slope, c(0.0))` and relu-like conditionals in user formulas | Gradient leaks through the switched-off elements | Correct |
| `ModelOptimizer` training through such conditionals | Wrong gradients | Correct; loss curves of affected models may change |
| Conditionals whose branches are both constants (attention masks `c(-10000.0)`/`c(0.0)`, indicator masks `c(1.0)`/`c(0.0)`) | Not affected: both branch derivatives are zero | Unchanged |
| Masked references from `CollectionVariable` orderings with holes | Entries outside the ordering could receive a derivative | Correct; sparse shortcut kept |
| `WeightedSumDeltaExpression` and `LoopedWeightedSumComputation` masks | Only if a weighted-sum delta is differentiated again (second order through matmul) | Correct |
| Standard first-order training through `dense`/`matmul`, `rectify`, unary activations (`deltaElement`/`deltaElementReduced`), and two-branch conditionals | Not affected | Unchanged |

Behaviour changes only where results were wrong. The risk is an existing test that baked in a
wrong value; the test list above, and CI, will surface it.

## Coordination with open PR #1115

PR #1115 ("Add event-driven scatter-add propagation for sparse connectivity") touches
`base/code/.../expression/Mask.java`, `ExpressionProperties.java` and
`compute/algebra/.../algebra/MatrixFeatures.java`, among other files:

- `Mask.java`: it inserts `getAssignmentTarget()` between `assign(...)` and `delta(...)`. This fix
  rewrites `delta(...)` right after that point, so expect a **textual** conflict on adjacent lines
  and no semantic interaction. `getAssignmentTarget` concerns writes and `delta` concerns
  derivatives. Keep the `Mask.delta` change to its own method body and do not reorder the class.
  Whichever PR merges second resolves the conflict by keeping both methods.
- `ExpressionProperties.java`: it adds `getAssignmentTarget()`. This plan does not touch the file.
- `MatrixFeatures.java`: it adds `scatterAdd`/`scatterProduct` after `expandAndMultiply`. This
  plan does not touch `MatrixFeatures` (`expandAndMultiply` and `diagonal` stay as they are).
  The new `masked(...)` method goes on `CollectionExpression` in `base/code`, a file the PR does
  not touch.

## Commit breakdown

1. **Failing tests.** Add the tests in [Tests](#tests) to `ExpressionDeltaCoverageTests`, together
   with the `assertReducedDeltaMatchesCentralDifference` helper. Confirm that each new test fails
   for the documented reason. Retry `ar-profile-analyzer` `get_source` on the `δdiagonal` kernel
   and record that the guard is missing. These are new tests, so `test-integrity-check` is not
   affected.
2. **Fix.** Add the mask-preserving `CollectionExpression` operation (after searching for an
   existing one), rewrite `Mask.delta` to use it, and write javadoc for both explaining that a
   masked value's derivative is masked by the same condition. Run the test list above and the
   build validator (`checkstyle`, `code_policy`, `test_timeouts`, `duplicate_code`).
3. **Documentation.** Correct `TraversableDeltaComputation.deltaDependent`'s javadoc if needed
   (it says second-order deltas are unsupported; that refers to differentiating a
   `TraversableDeltaComputation` itself, so make sure it does not read as "nested deltas are
   unsupported"). Add a short note to `docs/internals/automatic-differentiation.md`: an
   expression's `delta` must preserve every guard that makes an element zero, and `Mask` is the
   example.

If the branch policy prefers a single commit, the harness squashes these phases; the order still
applies to the work.

## Risks and open questions

1. **Does keeping `uniqueNonZeroOffset` through the mask leave a sparse kernel wrong?**
   Recommendation: no. A mask only zeroes entries, so the "at most one non-zero" contract holds;
   the gather collapse reads the true (now masked) value at the candidate column. Verify with
   `ReducedDeltaRulesTest` and `MaskedSumReorderingTests`, and by reading the generated source of
   one masked-reference Jacobian.
2. **Will kernels grow?** Each delta element gains a `Mask` (one comparison). Recommendation:
   accept it. Where the mask condition is the same index equality the shortcut already selects,
   `Mask.simplify` and `Conditional` simplification fold it. If `largestComputation` assertions
   regress, investigate the simplification, not the fix.
3. **Should `Conditional.delta` also preserve `uniqueNonZeroOffset`?** It is correct today but
   dense. Recommendation: out of scope; file a follow-up task if a profile shows it matters.
4. **`ConditionalFilterExpression.delta` has a TODO to propagate its condition.** It delegates to
   the base implementation and is not part of this defect. Recommendation: out of scope; leave
   the TODO.
5. **Will gradients of models that use zero-branch conditionals change?** Yes, they become
   correct. Recommendation: state this in the PR description so that anyone comparing training
   curves across the merge expects the change.
6. **Might an existing test encode the wrong value?** Recommendation: if one does, correct its
   expectation only with a central-difference or analytic derivation in the same commit. Never
   loosen a tolerance or shrink a dimension.
7. **Merge order with PR #1115.** Recommendation: no dependency either way. Resolve the adjacent
   `Mask.java` lines by keeping both methods.

## Success criteria

- `tanh(x).delta(x).delta(x)` for n = 3 matches central differences: zero everywhere except
  `[a][a][a] = f''(x_a)`. The same holds for the other ops in Tests item 1.
- The full Jacobian and both reduced deltas of `x > 1 ? 2x : 0` match central differences.
- The existing `ExpressionDeltaCoverageTests`, `ReducedDeltaRulesTest` and `ReducedDeltaTest`
  still pass, and the build validator is clean.
- CI's gradient-heavy lanes (`DenseVectorJacobianProductTest`, `ConvolutionJacobianGradientTest`)
  pass.
