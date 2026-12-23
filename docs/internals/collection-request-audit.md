# Collection Requests That Build Different Programs

A request that two API methods can both express must lower to **one computation**, so that it
gets one kernel program, one gradient rule and one cost (see "One Request, One Program" in
`compute/CLAUDE.md`). This document records an audit of the collection API against that rule:
which pairs already build one program, which do not, and which pairs only look alike.

Every pair was checked with `assertSameProgram` from `ProgramTestFeatures` (see
[test-examples.md](test-examples.md)), not by comparing values. The evidence is
`CollectionRequestAuditTests` in `engine/utils`: a pair that builds one program is asserted with
`assertSameProgram`; a pair that does not is asserted with `assertDifferentProgram`, which logs
the first difference found. When a finding is fixed, its test changes to `assertSameProgram`
and this document is updated.

The audit covered `CollectionFeatures`, `AggregationFeatures`, `ArithmeticFeatures`, the
instance methods of `CollectionProducer`, `GradientFeatures`, `ActivationFeatures`,
`LayerFeatures`, `LayerRoutingFeatures`, `DistributionFeatures` and `AttentionFeatures`.

## Pairs that build one program

| Request | Paths | Why they agree |
|---|---|---|
| maximum | `max(x)`, `x.max()` | the instance method calls `max(this)` |
| sum | `sum(x)`, `x.sum()` | the instance method calls `sum(this)` |
| mean | `mean(x)`, `sum(x).divide(n)` | `mean` is defined as that quotient |
| deviation from the mean | `subtractMean(x)`, `x.subtract(mean(x))` | `subtractMean` is defined as that difference |
| variance | `variance(x)`, `mean(sq(subtractMean(x)))` | `variance` is defined as that composition |
| square root | `sqrt(x)`, `pow(x, c(0.5))` | `sqrt` dispatches to `pow` |
| negation | `x.minus()`, `x.multiply(-1)` | `multiply(double)` dispatches `-1` to `minus()` |
| square | `sq(x)`, `x.sq()` | the instance method calls `sq(this)` |
| position of the maximum | `indexOfMax(x)`, `indicesOfMax(x, 1)` for a flat vector | `indicesOfMax` is the `IndexOfMaxComputation` for every `k` |

## Findings: pairs that build different programs

### Softmax is two programs

`DistributionFeatures.softmax(x)` builds the quotient `exp(x - max) / sum(exp(x - max))`, with
the maximum taking part in differentiation. The softmax layers of `ActivationFeatures`, the
`softmaxLastAxis` of `TransformerResamplingFeatures` and the PDSL `softmax` built-in build
`exp(logSoftmax(x))`, with the maximum held constant by `stopGradient`. The two differ in
program, in gradient graph and in cost. In addition, the `subtractMax` argument of
`ActivationFeatures.softmax(shape, subtractMax, ...)` is ignored while `enableLogStability` is
set, so the method does not do what its signature says.

Evidence: `CollectionRequestAuditTests.softmaxIsTwoPrograms`.

### The square is two programs

`sq(x)` (and `x.sq()`) is a product, `x * x`; `pow(x, c(2.0))` (and `x.pow(2)`) is a power. Both
are exact requests for the same function.

Evidence: `CollectionRequestAuditTests.squareIsTwoPrograms`.

### The reciprocal is two programs

`x.reciprocal()` is the power `pow(x, -1)`; `divide(c(1.0), x)` is a quotient.

Evidence: `CollectionRequestAuditTests.reciprocalIsTwoPrograms`.

### The top-k routing stage computes the maximum score twice

`TopKRoutingBlock` gathers the chosen scores with `rows(..., scores, indicesOfMax(scores, k))`,
whose first slot is the largest score, and also builds `max(scores)` as a separate
`CollectionMaxComputation` to stabilise its gates. The maximum is one request served by two
programs in one graph. This is the routing path on which a repeat-based ranking that reads a
fused matmul is known to give wrong values when rows exceed members; that defect is being
fixed separately and is not part of this finding.

Evidence: `CollectionRequestAuditTests.maximumIsTwoPrograms` (the general pair `max(x)` against a
gather at `indexOfMax(x)`).

### The single largest position of a shaped collection is two programs

`indicesOfMax(x, 1)` reads its input as one vector, so for a collection that is not already a
flat vector it searches a reshaped view. `indexOfMax(x)` for the same collection traversed as one
group searches it directly. The request is the same, the computation class is the same, but the
inputs and therefore the signatures and programs differ.

Evidence: `CollectionRequestAuditTests.singlePositionOfAShapedCollectionIsTwoPrograms`.

### Host-side copies of the position searches

`CollectionFeatures.argmax(double[])` and `CollectionFeatures.topK(double[], int)` are Java loops
over host arrays that answer the requests of `indexOfMax` and `indicesOfMax`. They are not
programs, so `assertSameProgram` cannot compare them; they differ in behaviour at the edges (a
run of negative infinities yields fewer than `k` positions from `topK`, and NaN is never chosen),
and they move the computation off the device.

## Pairs that only look alike

These express different requests, or a formula rather than a second API method for one request,
and are recorded so that the audit is not repeated for them.

- `min(x)` against `-max(-x)`, and `indexOfMin(x)` against `indexOfMax(-x)`: the minimum and its
  position have their own computations; the negated forms are formulas over two requests.
- `sum(x)` against `mean(x).multiply(n)`: a formula that divides and multiplies again, not a
  second method for the sum.
- `exp(x)` against `pow(c(Math.E), x)`: `Math.E` is a rounded constant, so the power is not an
  exact request for the exponential.
- `x.max(axis)` and `x.sum(axis)`: the same computations as `max` and `sum` over a re-traversed
  input, which is a different request.
