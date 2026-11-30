# compute/ — Mathematical Domains

## CRITICAL: NEVER Create New Maven Modules

**Agents MUST NEVER create new Maven modules.** The Maven module structure is externally controlled. If a task requires a new module, **STOP and abandon the task**. Do not create new `pom.xml` files, add `<module>` entries to parent POMs, or create directory structures constituting a new module. Document the requirement in completion notes instead — the project owner handles module creation.

---

Typed mathematical abstractions built on the foundation layer's PackedCollection
and CollectionProducer. Provides vectors, matrices, geometric primitives,
statistical distributions, and temporal/frequency-domain processing.

## What Belongs Here

- Vector, Matrix, Scalar, and algebraic operation types
- Geometric primitives: Ray, TransformMatrix, coordinate transforms
- Statistical distributions, probability operations, sampling
- Temporal processing, frequency analysis, FFT operations
- Mathematical operations that produce CollectionProducers for hardware acceleration
- Type-safe wrappers that give semantic meaning to PackedCollection data

## What Does NOT Belong Here

- Neural network layers or graph structures — those belong in `domain/graph`
- Rendering pipelines or ray tracing engines — those belong in `engine/render`
- Audio effects, synthesis, or signal processing chains — those belong in `engine/audio`
- Training loops or model optimization — those belong in `engine/optimize`
- Application-specific logic that references models, scenes, or compositions

## Key Conventions

- All operations should work through CollectionProducer for hardware acceleration
- No raw array manipulation — use the Producer pattern from `base/collect`
- These types are building blocks: they should be composable and domain-agnostic
- Geometric types define shapes and transforms, not how to render them
- Statistical types define distributions and operations, not how to train with them
- Time/frequency types define signal transforms, not audio-specific processing

## Automatic Differentiation: the Formula Is the Program

This framework differentiates the formulas people write. That is the property that
separates it from systems built around a library of hand-tuned kernels, and every
change to a derivative must preserve it.

- **Two producers that compute the same function differentiate the same way, at the same
  cost.** A user who writes
  `deviation = subtractMean(x); deviation.divide(mean(sq(deviation)).add(c(eps)).sqrt())`
  must get the same gradient graph, and the same performance, as anything the library
  offers for standardization. A library method that is fast only because it carries a
  derivative the written formula does not get tells users the primitives cannot be
  trusted, and they will stop trusting them.
- **Never attach a hand-written gradient to a `CollectionProducer`.** No computation may
  evaluate one graph while differentiating by another: no supplied vector-Jacobian
  product, no "custom gradient" pass-through, no `UnaryOperator` held as a derivative
  rule, no `delta`/`deltaDependent` override on a *composite* that returns a closed form
  instead of differentiating its parts. That is an explicit gradient kernel disguised as
  autograd, and it was removed from this codebase once already.
- **Composite operations are compositions.** `mean`, `variance`, `subtractMean`, a norm,
  an activation built from primitives: each is a plain composition of primitive
  computations and differentiates through them. Only a genuinely new mathematical
  primitive (a sum, a maximum, a repeat, a projection) owns a derivative rule, and it is
  the derivative of that primitive alone.
- **When a written formula differentiates slowly, find the primitive whose rule is
  wrong and fix that rule.** The defect is almost always one computation whose reduced
  delta (`ReduceAxis.OUT`/`IN`) falls through to the generic chain rule or to
  `jacobianContraction`, forming an `n × n` Jacobian where a weight should have been
  passed on. Fixing that primitive speeds up every formula that contains it; a closed form
  for one composite speeds up only callers who happen to find it. Diagnose with
  `AR_ISOLATION_LOGGING=enabled` (an isolated computation whose shape is the square of
  an operand's is the tell) and the `ar-profile-analyzer`, not by guessing.
- **Every element-wise computation declares `deltaElement`.** Implementing only the
  full Jacobian (`ReduceAxis.NONE`) leaves backpropagation to the generic chain rule, which
  builds the diagonal Jacobian and contracts it. Negation, the exponential, the
  logarithm, the trigonometric functions and powers all did this until their element-wise
  partials were declared.
- **Test the structure, not only the values.** A reduced delta whose graph holds a
  computation larger than the forward function formed a Jacobian; assert against it with
  `GradientTestFeatures.largestComputation`, as `ReducedDeltaRulesTest` does.
- **If a hand-written gradient is ever genuinely unavoidable**, it is not a producer. It
  is a dedicated `CellularLayer` or `Block` whose forward and backward are written
  separately and visibly, so that anyone reading the model can see autograd is not in use
  there. Such a layer needs the project owner's approval before it is written, and the
  formula it replaces must still differentiate correctly on its own.

## Modules

- [algebra](algebra/README.md) — Vector, matrix, scalar, and algebraic operations
- [geometry](geometry/README.md) — Rays, vectors, transformations, ray-tracing infrastructure
- [stats](stats/README.md) — Statistical operations and probability distributions
- [time](time/README.md) — Temporal operations, timing, frequency, FFT, sequences
