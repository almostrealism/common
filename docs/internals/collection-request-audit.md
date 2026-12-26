# Collection Requests That Build Different Programs

A request that two API methods can both express must lower to **one computation**, so that it
gets one kernel program, one gradient rule and one cost (see "One Request, One Program" in
`compute/CLAUDE.md`). This document records an audit of the collection API against that rule:
which pairs already build one program, which do not, and which pairs only look alike.

Every pair was checked with `ProgramTestFeatures` (see [test-examples.md](test-examples.md)), not
by comparing values. The evidence is `CollectionRequestAuditTests` in `engine/utils`: a pair that
builds one program is asserted with `assertSameProgram`; a pair whose generated kernel sources
differ is asserted with `assertDifferentProgram`, which logs the first difference found; and a
pair that builds two computations with the same kernel source is asserted to differ in class and
signature. When a finding is fixed, its test changes to `assertSameProgram` and this document is
updated.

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
| square | `sq(x)`, `x.sq()`, `pow(x, c(2.0))`, `x.pow(2)` | the instance method calls `sq(this)`, and `pow` dispatches a constant exponent of `2` to `sq` |
| softmax | `softmax(x)` of `CollectionFeatures`, the `softmax` and `softmax2d` layers of `ActivationFeatures`, the PDSL `softmax` built-in | each calls `CollectionFeatures.softmax`; asserted by `SoftmaxProgramTests` |
| position of the maximum | `indexOfMax(x)`, `indicesOfMax(x, 1)` for `x` of any shape traversed as one group | `indicesOfMax` is the `IndexOfMaxComputation` for every `k` |

## Findings: pairs that build different computations

### The reciprocal is two computations

`x.reciprocal()` is the power `pow(x, -1)`; `divide(c(1.0), x)` is a quotient. Both are exact
requests for the same function. Evaluated on their own, the two are simplified to the same kernel
source, but their classes and signatures differ, so that source is compiled and cached once for
each, and each differentiates by the rule of its own class.

Evidence: `CollectionRequestAuditTests.reciprocalIsTwoComputations`.

### The top-k routing stage finds the maximum score twice

`TopKRoutingBlock` gathers the chosen scores with `rows(..., scores, indicesOfMax(scores, k))`,
whose first slot is the largest score. Its gates are a `softmax` of scores, which subtracts their
maximum, a separate `CollectionMaxComputation`. The maximum is one request served by two programs
in one graph.

Evidence: `CollectionRequestAuditTests.maximumIsTwoPrograms` (the general pair `max(x)` against a
gather at `indexOfMax(x)`).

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
- `softmax(x)` against `logSoftmax(x).exp()`: a formula over the log-softmax, which is a request of
  its own; it takes a second exponential of every element. `CollectionRequestAuditTests.softmaxIsTwoPrograms`
  records that the two programs differ.
- `softmax(x)` against `softmaxIgnoreZero(x, ...)`: the second treats an element of exactly zero as
  absent, so the two are different functions.
- `sum(x)` against `mean(x).multiply(n)`: a formula that divides and multiplies again, not a
  second method for the sum.
- `exp(x)` against `pow(c(Math.E), x)`: `Math.E` is a rounded constant, so the power is not an
  exact request for the exponential.
- `x.max(axis)` and `x.sum(axis)`: the same computations as `max` and `sum` over a re-traversed
  input, which is a different request.
