---
status: completed
created: 2026-12-10
closed: 2026-12-10
tracker: [2aa2c985-1b51-4f06-83ad-45635274966b]
---

> **Resolution (implemented).** `Logarithm.of` now folds a constant operand, but only when
> `Math.log` of it is finite; `log(0)`, `log(negative)` and `log(+Infinity)` are kept as
> `Logarithm` nodes so the fold never introduces a masked non-finite literal (for a finite
> operand such as `0` or `-1` the device then computes the IEEE-754 result; a non-finite
> *operand* such as `+Infinity` is still masked by its own rendering, the pre-existing
> `NumberSystem` issue below).
> This answers open question **A3** in favour of a finiteness guard (the review's preference)
> rather than the unconditional fold this document recommended as its default, so the
> edge-case tests assert that non-finite results are *not* folded. **A6** was answered by
> leaving `Logarithm.createNode` unchanged (trig-consistent; no recreate-folding). The broader
> `NumberSystem` non-finite-literal masking that A3 identified is tracked as a separate
> follow-up task, and the guard makes `Logarithm` the only factory with such a check until
> that lands.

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
branch changes nothing but this plan document, and master already provides `Absolute.of(...)`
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

## Baseline state (master at planning time)

This section is a historical baseline: it records the state of `master` when the plan was
written, before the `Logarithm.of` fold landed. Every "today" statement below is therefore a
statement about master, **not** about this branch's final diff — the branch has since
implemented the change, so `git diff --stat origin/master...HEAD` now lists
`Logarithm.java`, `UnaryMathFunction.java`, the `MathFunctionExpressionTests` updates and this
document. See the resolution note at the top for the delivered contract.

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
  Fold constants, pass integral operands through unchanged, widen FP operands. Their
  `createNode` routes through the factory, so `recreate` folds too.
- **`Absolute.of`** — `return of(Math::abs, input, Absolute::new);`. Folds constants, widens,
  and `createNode` routes through `Absolute.of`. `Absolute` keeps a `public` constructor; a
  custom `getExpression` renders `lang.abs(...)`, so each `LanguageOperations` names the
  function: `fabs` for OpenCL (`OpenCLLanguageOperations`) and C/JNI
  (`CJNILanguageOperations`), `Math.abs` for JavaScript, and the `DefaultLanguageOperations`
  form `abs` for Metal and plain C (`MetalLanguageOperations` and `CLanguageOperations` do not
  override it; MSL's `abs` has both integer and floating-point overloads, so an integer operand
  would still compile — it would select the integer `abs` — and the widened operand is what keeps
  the call on the floating-point overload there, rather than resolving an ambiguity as it does for
  OpenCL's FP-only `fabs`).
- **`Sine.of` / `Cosine.of` / `ArcCosine.of` / `Tangent.of`** — fold through the same
  helper, but their `createNode` builds the node directly, so `recreate` does not fold.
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

MSL has no `double` type, and its intrinsics (`exp`, `log`, `floor`, `ceil`, `fabs`, …) are
overloaded only for `float`/`half`; OpenCL C's `fabs`/`log` likewise have only floating-point
overloads. An integer argument therefore cannot select an overload and the kernel fails to
compile (`call to 'log' is ambiguous`, `fabs(int)`). On today's code the guard against this
lives in the factories: every `UnaryMathFunction` factory **widens** a non-constant operand
with `toDouble()` and **folds** a constant operand to a `DoubleConstant`. (A
`DoubleConstant` renders through `Precision.stringForDouble`, which for a precision narrower
than eight bytes appends an `f` suffix — see `NumberSystem.stringForDouble` — so a folded
literal is a `float` literal. `MetalLanguageOperations` does not itself cast math-function
arguments.) `Logarithm.of` already widens, so it is not exposed to the integer-argument
failure; folding it is about tree size and consistency, not about fixing a compile error.
It is the one remaining factory that still builds a node for a constant it could have
folded.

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
  `Logarithm` node — which is **trig-consistent** (`Sine`/`Cosine`/`ArcCosine`/`Tangent` do
  not fold on `recreate` either) but **not** consistent with `Exp`, `Absolute`, `Floor` and
  `Ceiling`, whose `createNode` routes through their own factory, so they fold (and `Exp`/`Absolute` widen) on
  `recreate`. No existing test pins the `Logarithm`-recreate-of-a-constant path either way
  (`recreatePreservesFoldingContract` exercises only `Sine`/`Cosine`/`Tangent`/`Exp`, and
  `recreateKeepsFunctionIdentity` recreates `Logarithm` with a non-constant operand), so the
  choice is a design decision, not a test-forced one. Whether to close the gap by also routing
  `Logarithm.createNode` through `of(...)` is **open question A6**; this plan does not assume
  the answer.

- Update the `Logarithm` class Javadoc: it currently says "The factory method cancels
  `log(exp(x))`"; add that it also folds a constant operand to a `DoubleConstant`, mirroring
  `Exp`/`Absolute`. The `Logarithm.of` method Javadoc needs the same update: its summary
  ("Creates a natural logarithm expression, cancelling `log(exp(x))` to `x`") and its
  `@return` ("the simplified expression or a new `Logarithm`") omit the folded-constant
  result.
- `Logarithm`'s constructor is `protected` (unlike `Absolute`'s), so nothing outside the
  package can bypass the factory; `Logarithm::new` remains usable from inside the class.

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

The method's Javadoc currently reads "`Logarithm#of` does not fold a constant operand;
instead it keeps a `Logarithm` node…" and must be rewritten to state the fold, or the test
documents the opposite of what it asserts.

Call out the rename and the inverted `instanceof` assertion explicitly in the commit
message so `test-integrity-check` / review can see it is an intended spec change, not a
silent loosening. (The net-assertion-loss detector counts assertion *calls* per file; this
change *adds* calls, so it is clear of that detector regardless.)

`trigFactoriesFoldConstants` currently folds `sin/cos/acos/tan/tanh/exp` but intentionally
omits `log` (because log did not fold). Add the log case so every folding factory is checked
in one place:

```java
Assert.assertEquals(Math.log(0.5),
    ((Expression) Logarithm.of(e(0.5))).doubleValue().getAsDouble(), 1e-12);
```

Do **not** rename `trigFactoriesFoldConstants` to `unaryFactoriesFoldConstants` to match: a
rename is a second existing-test-method change that adds churn without coverage, and under the
per-job test lock a rename reads as deleting the base method (see A4). Instead add the line and
update only the method's Javadoc to say "unary" rather than "trigonometric". Note too that the
rewritten `logarithmFactoryFoldsConstantsAndCancelsExp` above already asserts this exact value,
so this line is a convenience grouping rather than new coverage; the implementer may skip it
entirely if they prefer to keep `trigFactoriesFoldConstants` unchanged, and in no case should
they both rename the method and add the assertion.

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
   `Logarithm` whose single child has type `Double` (assert
   `Double.class == getChildren().get(0).getType()`, the form `factoriesWidenIntegerOperand`
   already uses), mirroring
   `AbsoluteExpressionTest.integerOperandIsWidened` and
   `MathFunctionExpressionTests.factoriesWidenIntegerOperand`. A *constant* integer operand
   folds: `Logarithm.of(new IntegerConstant(1))` → `doubleValue()` present and `== 0.0`.
   Note that `Logarithm.of` already widens today (`new Logarithm(input.toDouble())`), so the
   non-constant half of this pins existing behaviour rather than new behaviour; the natural
   home is a `Logarithm` case appended to `factoriesWidenIntegerOperand`, which currently
   checks only `Sine`, `Tangent` and `Exp`.
3. **`log(exp(x))` cancellation, non-constant `x`** — still returns `x` (kept from the
   updated test above).
4. **Domain edge cases — fold only finite results (A3 resolved as a finiteness guard):**
   - `log(1)` → folds to `0.0` exactly (`Logarithm.of(e(1.0))`).
   - `log(0)` (`-Infinity`) → **not** folded; `Logarithm.of(e(0.0))` is a `Logarithm` node.
   - `log(negative)` (`NaN`) → **not** folded; `Logarithm.of(e(-1.0))` is a `Logarithm` node.
   - `log(+Infinity)` → **not** folded; `Logarithm.of(e(Double.POSITIVE_INFINITY))` is a
     `Logarithm` node.
   These assert that the fold never *introduces* a non-finite literal, which `DoubleConstant`
   would render masked (see A3). They do not claim the retained node reproduces IEEE-754 on
   the device for a non-finite *operand* (`+Infinity`, `NaN`): that operand is itself a
   `DoubleConstant` and is masked by the same `NumberSystem` rendering whether or not the
   factory folds — the pre-existing issue tracked by the `NumberSystem` follow-up. For a
   finite operand whose `log` is non-finite (`0`, negative), the retained `log()` call does
   compute the IEEE-754 result on the device.

No non-folding assertion is removed; the only assertion that changes polarity is the
`instanceof Logarithm` in the renamed existing test, and it is replaced by a stronger
folding assertion.

## Success criteria

The work is done when all of the following hold:

- `Logarithm.of(e(0.5))` returns a `DoubleConstant` (not a `Logarithm`) whose `doubleValue()`
  equals `Math.log(0.5)`; `Logarithm.of(new IntegerConstant(1))` folds to `0.0`.
- `Logarithm.of(operand())` for a non-constant operand still returns a `Logarithm` that
  renders `log(...)`, and `Logarithm.of(kernel())` has a floating-point child.
- `Logarithm.of(Exp.of(x))` for a non-constant `x` still returns `x`.
- The `Logarithm` class Javadoc, the `Logarithm.of` method Javadoc and the rewritten test's
  Javadoc describe the fold.
- No other test needs to change: apart from `MathFunctionExpressionTests`, no test under any
  `src/test` asserts on rendered `log(` source or on a `Logarithm` node built from a constant.
- `MathFunctionExpressionTests`, `AbsoluteExpressionTest` and
  `AbsoluteComputationTest` pass through the MCP test runner, and the build validator
  reports no `checkstyle`, `code_policy`, `test_timeouts` or `duplicate_code` violations.
- `Logarithm.of(e(0.0))`, `Logarithm.of(e(-1.0))` and `Logarithm.of(e(Double.POSITIVE_INFINITY))`
  remain `Logarithm` nodes (finite-only fold).
- No production file other than `Logarithm.java` and `UnaryMathFunction.java` (the
  `ofFinite` helper) changes; A6 was answered by leaving `Logarithm.createNode` unchanged.

## Commit breakdown

The harness lands everything as one commit; the phases below are the logical structure to
build and verify in order, not separate commits.

1. **Fold `Logarithm.of`.** Add the finite-only sibling helper
   `UnaryMathFunction.ofFinite(fold, input, node)` and edit `Logarithm.of` to call
   `ofFinite(Math::log, input, Logarithm::new)` after the `log(exp(x))` check; update the `Logarithm` class Javadoc and the `Logarithm.of`
   method Javadoc to state the fold.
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

**A3 — What a folded non-finite constant renders as.** Folding `log(0)` and `log(-1)` produces
`DoubleConstant`s holding `-Infinity` and `NaN`. `DoubleConstant.getExpression` renders via
`Precision.stringForDouble`, and `NumberSystem.rawStringForDouble` does **not** emit an invalid
`NaN`/`Infinity` token: it substitutes the furthest finite value of the same sign for an
infinity (`-Float.MAX_VALUE`, or `-Double.MAX_VALUE` at FP64) and the literal `0.0` for `NaN`.
The source always compiles, but the folded kernel then computes a different value from the
unfolded one: today `log(-1)` emitted as a `log()` call yields `NaN` on the device, while after
the fold the kernel reads `0.0`; `log(0)` changes from `-inf` to `-FLT_MAX`. Meanwhile the
host-side `doubleValue()` of the folded constant still reports `NaN`/`-Infinity`, so host
simplification and the kernel disagree.
*Superseded:* the implementation took the finite-only alternative described at the end of
this item (see the resolution note at the top). Original recommendation, kept for the record:
**fold anyway; do not special-case in this factory**, but approve this knowingly.
The substitution is a pre-existing, shared policy — `Exp.of` already folds large operands to
`+Infinity` (rendered as the maximum finite value) and `ArcCosine.of(e(2.0))` already folds to
`NaN` (rendered as `0.0`) — so `Logarithm` would join the existing behaviour rather than
introduce it. A `log` of a non-positive *constant* is a program error on the caller's side.
Whether `rawStringForDouble` should map `NaN` to `0.0` at all (rather than to an expression
that yields NaN on the device) is a question about `NumberSystem`, not about these factories,
and belongs in a separate follow-up against that class — out of scope for this branch. The
alternative, if the owner prefers not to extend the masking to `log`, is to fold only when
`Math.log` returns a finite value and keep the `Logarithm` node otherwise; that would make
`Logarithm` the only factory with such a guard. The edge-case tests assert on `doubleValue()`
(the folded numeric result), not on rendered source, for the non-finite cases.

**A4 — Test-integrity: will rewriting an existing test trip `test-integrity-check`?**
Recommended: the change *adds* assertion calls and only inverts a single `instanceof` to a
stronger folding check, so the net-assertion-loss detector (which counts calls) is satisfied.
Name the rename and the intended behaviour change in the commit message so a human reviewer
and the deception audit read it as a specification update, which it is. If this branch were
ever run under the per-job test lock (it is a planning task, so it is not), the lock would
forbid editing the existing method body — in that case the new behaviour would be pinned by
*new* test methods and the stale `logarithmFactoryKeepsNode...` assertion would have to be
reconciled by the task owner. Flag this in the completion notes. Renaming is net-neutral for
the deleted-`@Test` detector (one method removed, one added), but the lock protects methods by
name, so under it a rename counts as deleting the base method; this is a further reason not to
also rename `trigFactoriesFoldConstants`.

**A5 — Is the `instanceof Exp` cancellation still reachable after folding?**
Yes. For a non-constant `x`, `Exp.of(x)` returns an `Exp` node, so `Logarithm.of(Exp.of(x))`
still hits the cancellation branch and returns `x`. Only a *constant* `x` makes `Exp.of(x)`
fold first, and then the `log(exp(const))` fold yields the same value. The retained
cancellation test (non-constant `x`) proves the branch stays live.

**A6 — Should `Logarithm.createNode` also route through `of(...)`, so `recreate` folds (and
widens) a constant operand?**
As the Notes under "The change" set out, editing `Logarithm.of` alone leaves `Logarithm.createNode`
building `new Logarithm(...)` directly, so `recreate` of a *constant* operand does not fold — which
matches `Sine`/`Cosine`/`ArcCosine`/`Tangent` but not `Exp`/`Absolute`/`Floor`/`Ceiling`, whose
`createNode` route through their factories and therefore fold on `recreate` (`Exp`/`Absolute` also
widen there; `Floor`/`Ceiling` pass an integer operand through unchanged). No existing test pins the
`Logarithm`-recreate-of-a-constant path either way (`recreatePreservesFoldingContract` exercises
only `Sine`/`Cosine`/`Tangent`/`Exp`; `recreateKeepsFunctionIdentity` recreates `Logarithm` with a
non-constant operand), so the choice is a design decision, not a test-forced one.
One caution if `createNode` is routed through `of(...)`: `Logarithm.of` also performs the
`log(exp(x))` cancellation, so `recreate` with an `Exp` child would return that child's operand
rather than a `Logarithm`. That is a correct simplification, but it means `recreate` would no
longer always preserve function identity for `Logarithm`, which `recreateKeepsFunctionIdentity`
documents for non-folding functions (it uses a non-`Exp` replacement, so it would still pass).
Recommended: **leave this to the plan's owner.** The `Logarithm.of` fold stands on its own either
way. If full `Exp`/`Absolute`-consistency is wanted, extend the factory-change section and the
commit breakdown to route `Logarithm.createNode` through `of(...)` and add a test asserting that
recreating a constant-operand `Logarithm` folds; if trig-consistency is preferred, leave
`createNode` as-is — the prose above already describes that outcome and does not claim
`recreate`-folding, so no further change is required.
