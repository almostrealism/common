---
status: proposed
created: 2026-12-10
closed:
tracker: [2aa2c985-1b51-4f06-83ad-45635274966b]
---

# Constant-fold the Logarithm and Absolute expression factories

## Outcome

After this change, `Logarithm.of(c)` on a compile-time constant `c` returns a
`DoubleConstant` holding `Math.log(c)` instead of building a `Logarithm` node whose
`log(c)` call is only evaluated at kernel-run time — exactly as `Exp.of`, `Floor.of` and
`Ceiling.of` already fold their constant operands. The `log(exp(x))` cancellation that
`Logarithm.of` performs today is preserved and continues to take precedence. The result is
smaller generated expression trees (a folded literal instead of a library call) and
behaviour consistent with every other `UnaryMathFunction` factory.

The `Absolute` half of the task's title is **already complete on `origin/master`**: this
branch is currently identical to master, and master already provides `Absolute.of(...)`
built on `UnaryMathFunction.of(Math::abs, …)` with folding, operand widening, and a
`createNode` that routes through the factory. The task description was written on
2026-10-23, before the `UnaryMathFunction` consolidation landed; the `Absolute` factory and
its tests (`AbsoluteExpressionTest.constantOperandFolds`, `integerOperandIsWidened`,
`recreateWithIntegerConstantFolds`) now exist. So the only production change this branch
needs is to `Logarithm.of`. The `Absolute` section below records what was verified and why
no further `Absolute` change is warranted, so review can confirm that judgment rather than
rediscover it.

Scope is confined to `base/code` (`io.almostrealism.expression`) and the tests that
exercise those classes (which physically live in `engine/utils/src/test`, the module that
hosts `TestSuiteBase`). No production call site changes behaviour beyond the fold.

## Current state (verified on this branch)

`git diff --stat origin/master...HEAD` is empty: the branch equals master, so every "today"
statement below is a statement about master.

### The folding mechanism

`UnaryMathFunction.of(DoubleUnaryOperator fold, Expression<?> input, Function<…> node)` is
the shared folding helper:

- if `input.doubleValue()` is present, it returns `new DoubleConstant(fold.applyAsDouble(d))`
  — the fold, computed on the host with the supplied `Math` operation;
- otherwise it returns `node.apply(input.toDouble())` — the operand is widened to `Double`
  so the emitted call never receives an integer argument (Metal/OpenCL math overloads are
  FP-only, so `exp(int)` / `log(int)` / `fabs(int)` are ambiguous and fail kernel
  compilation).

`RoundingExpression.rounding(...)` wraps `of(...)` with the integer-identity reduction that
only `Floor`/`Ceiling` need, then delegates to `of(...)` for folding and widening.

### The factories today

- **`Exp.of`** — `return of(Math::exp, input, Exp::new);`. Folds constants; `createNode`
  routes through `Exp.of` so `recreate` folds too.
- **`Floor.of` / `Ceiling.of`** — `rounding(Math::floor|ceil, in, Floor|Ceiling::new)`.
  Fold constants, pass integral operands through unchanged, widen FP operands.
- **`Absolute.of`** — `return of(Math::abs, input, Absolute::new);`. Folds constants, widens,
  and `createNode` routes through `Absolute.of`. `Absolute` keeps a `public` constructor; a
  custom `getExpression` renders `lang.abs(...)` (the language names the function `fabs`).
- **`Logarithm.of`** — the gap:

  ```java
  public static <T> Expression<T> of(Expression input) {
      if (input instanceof Exp) {
          return (Expression<T>) input.getChildren().get(0);   // log(exp(x)) -> x
      }
      return (Expression<T>) new Logarithm(input.toDouble());    // never folds a literal
  }
  ```

  It widens (`input.toDouble()`) and cancels `log(exp(x))`, but it does **not** call the
  folding helper, so `Logarithm.of(e(0.5))` builds a `Logarithm` node instead of folding to
  `DoubleConstant(Math.log(0.5))`.

### Why the factories exist — the Metal overload-ambiguity history

MSL has no `double` type; intrinsics (`exp`, `log`, `floor`, `ceil`, `fabs`, …) are
overloaded only for `float`/`half`. Java-style FP literals emitted by
`DoubleConstant.getExpression()` (via `Precision.stringForDouble`, `Float.toString`, no `f`
suffix) are read as `double` by C++ literal rules, so Metal cannot choose an overload →
`call to 'log' is ambiguous`. The accepted fix was twofold: `MetalLanguageOperations`
casts math arguments to the precision type, and the `of(...)` factories **widen** every
operand with `toDouble()` and **fold** constant operands away entirely so no ambiguous
integer literal is ever handed to a math intrinsic. Folding `Logarithm` closes the one
remaining factory that still builds a node for a constant it could have folded.

### Call sites

- **`Logarithm.of`** callers: `ExpressionArithmetic.log()` (`Logarithm.of(self())`) and
  `CollectionLogarithmComputation` (`in -> Logarithm.of(in[0])`). Both already go through the
  factory, so they pick up folding with no edit.
- **`new Logarithm(...)`** appears only inside `Logarithm.java` itself (the `createNode` and
  `of` bodies). No external direct construction to migrate.
- **`Absolute.of`** callers: `ArithmeticFeatures` (`in -> Absolute.of(in[0])`) and
  `WindowComputation` (`Absolute.of(normalized)`). Both already go through the factory.
- **`new Absolute(...)`** appears only in tests (`AbsoluteExpressionTest`,
  `AbsoluteComputationTest`), never in production. Those tests deliberately build an
  *un-folded* node over a *constant* operand to check that surrounding reductions (e.g.
  `Difference.of(1.0, |-0.5|)`) preserve the `Absolute` node; routing them through
  `Absolute.of` would fold the operand to a constant and destroy the very property under
  test. They must keep the direct constructor. This is why the `Absolute` constructor stays
  `public` and no call site migrates (see open question A1).

## The change

### Factory change (the core production edit; see A6 for the `createNode` question)

`Logarithm.of` — fold literal operands while preserving the `log(exp(x))` cancellation and
the existing widening. `Logarithm` is in `io.almostrealism.expression`, so it calls the
inherited `UnaryMathFunction.of(...)` helper directly, matching `Exp.of`:

```java
public static <T> Expression<T> of(Expression input) {
    if (input instanceof Exp) {
        return (Expression<T>) input.getChildren().get(0);
    }

    return (Expression<T>) of(Math::log, input, Logarithm::new);
}
```

Notes:

- The `instanceof Exp` cancellation stays first, so `log(exp(x))` for a non-constant `x`
  still collapses to `x` (and never reaches the fold). For a *constant* `x`, `Exp.of(x)`
  has already folded to a `DoubleConstant`, so the input is not an `Exp`, and the new fold
  path computes `log(exp(x))` directly to the same value — consistent either way.
- `of(Math::log, input, Logarithm::new)` reuses the shared helper verbatim, so widening and
  the fold inside `Logarithm.of` are identical in shape to `Exp.of`. Changing `Logarithm.of`
  alone does **not**, however, make `recreate` fold a constant operand. `recreate` (inherited
  from `UnaryMathFunction`) delegates to `Logarithm.createNode`, which builds
  `new Logarithm((Expression<Double>) input)` directly and so neither folds nor widens. With
  only `Logarithm.of` edited, recreating around a constant operand still builds a raw
  `Logarithm` node — which is **trig-consistent** (`Sine`/`Cosine`/`Tangent` do not fold on
  `recreate` either) but **not** `Exp`/`Absolute`-consistent, because `Exp.createNode` routes
  through `Exp.of` and `Absolute.createNode` through `Absolute.of`, so both fold and widen on
  `recreate`. No existing test pins the `Logarithm`-recreate-of-a-constant path either way
  (`recreatePreservesFoldingContract` exercises only `Sine`/`Cosine`/`Tangent`/`Exp`, and
  `recreateKeepsFunctionIdentity` recreates `Logarithm` with a non-constant operand), so the
  choice is a design decision, not a test-forced one. Whether to close the gap by also routing
  `Logarithm.createNode` through `of(...)` is **open question A6**; this plan does not assume
  the answer.

- Update the `Logarithm` class Javadoc: it currently says "The factory method cancels
  `log(exp(x))`"; add that it also folds a constant operand to a `DoubleConstant`, mirroring
  `Exp`/`Absolute`.

### Absolute — no production change

`Absolute.of` already folds and widens, is routed through `createNode`, and is covered by
tests. No edit. The plan records this so the branch does not re-add what master already has.

## Tests

All test work is in `engine/utils/src/test/.../io/almostrealism/expression/test/MathFunctionExpressionTests.java`
(the home of the `Logarithm` factory tests). `AbsoluteExpressionTest` already covers the
`Absolute` fold and is left untouched.

### Existing test that must be updated (a specification change, not a weakening)

`MathFunctionExpressionTests.logarithmFactoryKeepsNodeAndCancelsExp` asserts the **old**
contract:

```java
Expression<?> log = Logarithm.of(e(0.5));
Assert.assertTrue(log instanceof Logarithm);   // asserts NON-folding
```

This assertion is the pre-change specification. The task deliberately changes that
specification (fold the constant), so this assertion is updated to assert folding. This is a
legitimate behaviour-change update, **not** a test weakening: the method keeps (and
strengthens) its assertions — it continues to assert the `log(exp(x))` cancellation and now
asserts a *stronger* property (the constant folds to the right value), rather than removing
or loosening any check. Rename to `logarithmFactoryFoldsConstantsAndCancelsExp` and rewrite:

```java
Expression<?> log = Logarithm.of(e(0.5));
Assert.assertFalse(log instanceof Logarithm);
Assert.assertTrue(log.doubleValue().isPresent());
Assert.assertEquals(Math.log(0.5), log.doubleValue().getAsDouble(), 1e-12);

Expression<Double> x = operand();
Expression<?> cancelled = Logarithm.of(Exp.of(x));
Assert.assertFalse(cancelled instanceof Logarithm);
Assert.assertEquals(x, cancelled);
```

Call out the rename and the inverted `instanceof` assertion explicitly in the commit
message so `test-integrity-check` / review can see it is an intended spec change, not a
silent loosening. (The net-assertion-loss detector counts assertion *calls* per file; this
change *adds* calls, so it is clear of that detector regardless.)

`trigFactoriesFoldConstants` currently folds `sin/cos/acos/tan/tanh/exp` but intentionally
omits `log` (because log did not fold). Add the log case there, or fold it into the renamed
test above — prefer adding it to `trigFactoriesFoldConstants` (rename that method to
`unaryFactoriesFoldConstants`) so every folding factory is checked in one place:

```java
Assert.assertEquals(Math.log(0.5),
    ((Expression) Logarithm.of(e(0.5))).doubleValue().getAsDouble(), 1e-12);
```

`rendersAsFunctionCall`, `evaluatesViaMath`, `reportsComputeCost`, `recreateKeepsFunctionIdentity`
all drive `Logarithm.of(operand())` with a *non-constant* operand (`kernel().toDouble()`),
so they still build a `Logarithm` node and keep passing unchanged — they already pin the
non-folding path.

### New tests (folding, non-folding, and domain edge cases)

Add to `MathFunctionExpressionTests`:

1. **Non-folding path preserved.** `Logarithm.of(operand())` (non-constant) is still a
   `Logarithm` and renders `log(...)` — already covered by `rendersAsFunctionCall`; add an
   explicit `instanceof Logarithm` assertion for a non-constant operand so the contract is
   named, not merely implied.
2. **Integer operand widened.** `Logarithm.of(kernel())` (a non-FP, non-constant index) is a
   `Logarithm` whose single child is FP (`getChildren().get(0).isFP()`), mirroring
   `AbsoluteExpressionTest.integerOperandIsWidened` and
   `MathFunctionExpressionTests.factoriesWidenIntegerOperand`. A *constant* integer operand
   folds: `Logarithm.of(new IntegerConstant(1))` → `doubleValue()` present and `== 0.0`.
3. **`log(exp(x))` cancellation, non-constant `x`** — still returns `x` (kept from the
   updated test above).
4. **Domain edge cases — fold unconditionally, matching every other factory:**
   - `log(1)` → `0.0` exactly (`Logarithm.of(e(1.0))` folds to `0.0`).
   - `log(0)` → `Double.NEGATIVE_INFINITY` (`Math.log(0.0)`); assert the folded constant is
     `-Infinity` via `Double.isInfinite` and `< 0`.
   - `log(negative)` → `NaN` (`Math.log(-1.0)`); assert the folded constant is `NaN` via
     `Double.isNaN(log.doubleValue().getAsDouble())`.
   - `log(+Infinity)` → `+Infinity`.
   These assert that `Logarithm.of` folds the IEEE-754 result with no special-casing — the
   same value the generated `log()` call would produce at run time, and the same policy
   `Exp.of` already applies (`exp(1000)` folds to `+Infinity`). The edge-case test documents
   in its Javadoc that folding here is deliberate and consistent with the other factories.

No non-folding assertion is removed; the only assertion that changes polarity is the
`instanceof Logarithm` in the renamed existing test, and it is replaced by a stronger
folding assertion.

## Commit breakdown

The harness lands everything as one commit; the phases below are the logical structure to
build and verify in order, not separate commits.

1. **Fold `Logarithm.of`.** Edit `Logarithm.of` to call `of(Math::log, input, Logarithm::new)`
   after the `log(exp(x))` check; update the `Logarithm` class Javadoc to state the fold.
2. **Update and extend the factory tests.** Rename/rewrite
   `logarithmFactoryKeepsNodeAndCancelsExp` → `logarithmFactoryFoldsConstantsAndCancelsExp`;
   add the `log` case to the folding-factory test; add the widening, non-folding-path, and
   domain edge-case tests. Run `MathFunctionExpressionTests` (and `AbsoluteExpressionTest`
   as a regression check) through the MCP test runner, then the build validator
   (`checkstyle`, `code_policy`, `test_timeouts`, `duplicate_code`).

Commit message leads with the `Logarithm` fold and explicitly notes the renamed test and the
inverted `instanceof` assertion as an intended specification change.

## Risks and open questions (each with a recommended answer)

**A1 — Should `new Absolute(...)` test call sites migrate to `Absolute.of`, and should the
`Absolute` constructor become non-public?**
Recommended: **no.** Those tests build an un-folded `Absolute` over a *constant* operand on
purpose, to verify that `Difference`/simplification preserve the node; folding would collapse
the operand and defeat the test. Production already uses `Absolute.of` exclusively. Keep the
`public` constructor and leave the tests as they are. (Making it `protected` would also break
compilation — the tests are in a different package.)

**A2 — Does folding `log` of a constant change any runtime result (host `Math.log` vs device
`log`)?**
Recommended: **accept it.** Folding replaces a device `log(const)` with the host `Math.log`
value baked into the literal. This is the identical trade already made by `Exp`, `Sine`,
`Cosine`, `Tangent` and the rounding factories; any host/device ULP difference is the same
class of difference those already accept, and the operands that fold are compile-time
constants where a tiny deterministic literal is preferable to a per-invocation library call.
No current test pins device-vs-host `log` of a constant.

**A3 — `DoubleConstant(NaN)` / `DoubleConstant(±Infinity)` rendering.** Folding `log(0)` and
`log(-1)` produces constants holding `-Infinity` and `NaN`; `DoubleConstant.getExpression`
renders via `Precision.stringForDouble`, which may emit a token (`NaN`, `Infinity`) that is
not a valid C/OpenCL/Metal literal.
Recommended: **fold anyway; do not special-case in this factory.** This is a pre-existing,
shared concern — `Exp.of` already folds to `±Infinity` for large/small operands, and any
`DoubleConstant` can already hold a non-finite value — so it is neither introduced nor
uniquely worsened here. A `log` of a non-positive *constant* is a program error on the
caller's side (its result is non-finite in any evaluation order); folding surfaces that value
at build time instead of hiding it in a runtime call. If non-finite literal *rendering* is
genuinely broken, that is a defect in `Precision.stringForDouble`/`DoubleConstant`, not in
the `log`/`abs` factories, and belongs in a separate follow-up task against those classes —
out of scope for this branch, which stays within the factories and their tests. The edge-case
tests therefore assert on `doubleValue()` (the folded numeric result), not on rendered source
for the non-finite cases.

**A4 — Test-integrity: will rewriting an existing test trip `test-integrity-check`?**
Recommended: the change *adds* assertion calls and only inverts a single `instanceof` to a
stronger folding check, so the net-assertion-loss detector (which counts calls) is satisfied.
Name the rename and the intended behaviour change in the commit message so a human reviewer
and the deception audit read it as a specification update, which it is. If this branch were
ever run under the per-job test lock (it is a planning task, so it is not), the lock would
forbid editing the existing method body — in that case the new behaviour would be pinned by
*new* test methods and the stale `logarithmFactoryKeepsNode...` assertion would have to be
reconciled by the task owner. Flag this in the completion notes.

**A5 — Is the `instanceof Exp` cancellation still reachable after folding?**
Yes. For a non-constant `x`, `Exp.of(x)` returns an `Exp` node, so `Logarithm.of(Exp.of(x))`
still hits the cancellation branch and returns `x`. Only a *constant* `x` makes `Exp.of(x)`
fold first, and then the `log(exp(const))` fold yields the same value. The retained
cancellation test (non-constant `x`) proves the branch stays live.

**A6 — Should `Logarithm.createNode` also route through `of(...)`, so `recreate` folds (and
widens) a constant operand?**
As the Notes under "The change" set out, editing `Logarithm.of` alone leaves `Logarithm.createNode`
building `new Logarithm(...)` directly, so `recreate` of a *constant* operand does not fold — which
matches `Sine`/`Cosine`/`Tangent` but not `Exp`/`Absolute`, whose `createNode` route through their
factories and therefore fold and widen on `recreate`. No existing test pins the
`Logarithm`-recreate-of-a-constant path either way (`recreatePreservesFoldingContract` exercises
only `Sine`/`Cosine`/`Tangent`/`Exp`; `recreateKeepsFunctionIdentity` recreates `Logarithm` with a
non-constant operand), so the choice is a design decision, not a test-forced one.
Recommended: **leave this to the plan's owner.** The `Logarithm.of` fold stands on its own either
way. If full `Exp`/`Absolute`-consistency is wanted, extend the factory-change section and the
commit breakdown to route `Logarithm.createNode` through `of(...)` and add a test asserting that
recreating a constant-operand `Logarithm` folds; if trig-consistency is preferred, leave
`createNode` as-is — the prose above already describes that outcome and does not claim
`recreate`-folding, so no further change is required.
