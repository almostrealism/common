# Concept Map

This document is the platform's concept map: it situates the core concept of every module in
the six-layer stack (`base` through `extern`/`studio`) and records where mathematically-related
concepts are — and are not — connected in the type system. A reader (or an agent about to
introduce a new type) uses it to find the concept that already expresses an idea, in the layer
it lives in, before writing a parallel one. The standalone `flowtree` and `tools` module groups
sit above this stack (see `llms.txt`) and are outside its scope; this map covers the layered
platform they build on.

It has two parts:

- **Part I — Layered concept overview** situates every module's core concepts in the layered
  architecture, starting from the foundational type system (`Producer`/`Evaluable`,
  `PackedCollection`, `CollectionProducer`) that all the rest is built on. Each layer also has
  its own, fuller concept map next to its modules (`base/concept-map.md`, `compute/concept-map.md`,
  …), linked below. Part I is for orientation: *where does a concept live, and what does it build
  on?*
- **Part II — Type-alignment families and known gaps** is the detailed, source-verified record
  the concept-alignment round maintains: for a set of mathematically-related families it lists
  the declared supertypes, the modules, and the places where the type system does **not** yet
  express a relationship it could. Part II is for alignment: *before I add a type, which existing
  interface already expresses this concept?*

The families in Part II are the seed set. Later concept-alignment work extends them as it
surveys further families and as gaps are closed.

---

# Part I — Layered concept overview

The framework is a stack of six module layers, each building on the one below:

```
base → compute → domain → engine → extern / studio
```

The governing idea runs through all of them: **Java describes a computation graph; native code
executes it.** Every concept below is either part of that description machinery, a typed value
that flows through it, or an application assembled from it.

## The foundational spine

These are the concepts the entire framework speaks, introduced in `base` and made concrete in
`compute/algebra`. They are the ones a reader most needs and the ones this map previously
omitted.

| Concept | Where | What it is | Deeper reference |
|---|---|---|---|
| `Producer<T>` | `base/relation` | A *described* computation — the recipe, not the result. `extends Supplier<Evaluable<? extends T>>, Computable, Node, Destroyable`. | [Producer/Evaluable Pattern](producer-evaluable-pattern.md) |
| `Evaluable<T>` | `base/relation` | The compiled, executable form; `producer.get()` compiles, `evaluate(args)` runs. | [Producer/Evaluable Pattern](producer-evaluable-pattern.md) |
| `Process<P, T>` | `base/relation` | A node in the optimizable tree a producer graph becomes; `optimize()` before `get()` decides isolation and parallelism. | [Process Optimization Pipeline](process-optimization-pipeline.md) |
| `Expression<T>`, `Scope<T>`, `Computation<T>` | `base/code` | The typed expression tree, the code-generation container, and a computation that emits a `Scope`. | [Expression Evaluation](expression-evaluation.md) |
| `TraversalPolicy` (`Shape`, `Traversable`) | `base/code` | The *shape*: N-dimensional structure imposed on flat memory, plus the fixed/variable count that sizes a kernel. | [Shape and Traversal](shape-and-traversal.md) |
| `MemoryData` | `base/hardware` | A handle to possibly device-resident memory. `extends TraversableExpression<Double>, Delegated<MemoryData>, Destroyable, Node`. | [Native Runtime Lifecycle](native-runtime-lifecycle.md) |
| `PackedCollection` | `compute/algebra` | The concrete N-dimensional tensor; `extends MemoryDataAdapter` (so it **is** a `MemoryData`, and a `Node`). | [PackedCollection Examples](packed-collection-examples.md) |
| `CollectionProducer` | `compute/algebra` | The fluent, lazy API over collections (`add`, `multiply`, `reshape`, `sum`, `delta`, …); it is a `Producer`, so also a `Node`. | [CollectionProducer Operations](collection-producer-operations.md) |
| `CollectionFeatures` (and the `*Features` mixins) | `compute/algebra` | The factory mixin that hands out producer-construction methods without inheritance. | [Features Pattern](features-pattern.md) |

**The cross-link that ties the stack together:** both `MemoryData` and `Producer` `extend Node`
(the graph marker from `base/relation`). Therefore every `PackedCollection`-backed value —
`Vector`, `RGB`, `Ray`, `TransformMatrix` — and every producer is a **graph node**. This is why
the graph vocabulary (Part II, family 3) reaches the numeric types: because `Vector` is a `Node`,
a `Mesh` can bind `Graph<Vector>`. (`Curve` is a graph node as well, but by its own declaration —
`Curve<T> extends Gradient<T>, Node` — not inherited from the collections it evaluates over; its
supertypes `Differentiable` and `Gradient` do not extend `Node`.)

## The layers and their per-layer maps

Each layer's own concept map covers its modules in full. This table is the index.

| Layer | Builds on | Core concepts it contributes | Per-layer map |
|---|---|---|---|
| **base** | — | `Producer`/`Evaluable`, `Process`, `Expression`/`Scope`, `TraversalPolicy`, `MemoryData`, the `Node`/`Graph` vocabulary, hardware backends. | [base/concept-map.md](../../base/concept-map.md) |
| **compute** | base | `PackedCollection`, `CollectionProducer`, `Vector`/`Pair`; `Ray`/`TransformMatrix`/`Camera` and the spatial-function & intersection hierarchies; distributions; `Temporal`/FFT/`SimulationRunner`. | [compute/concept-map.md](../../compute/concept-map.md) |
| **domain** | base, compute | `Cell`/`Receptor`/`Transmitter`, `Block`/`Model` and the PDSL core; `RGB`/`Light`/`Shader`; `Scene`/`Mesh`/surfaces; genes/genomes; photons/rigid bodies; elements/atoms; neurons/connectomes. | [domain/concept-map.md](../../domain/concept-map.md) |
| **engine** | domain, compute, base | The loop owners — `ModelOptimizer`, `DiffusionSampler`, `AutoregressiveModel`; `RayTracedScene`/`LightingEngine`; `StateDictionary`/`AttentionFeatures`/`Tokenizer`; audio `CellFeatures`/`CellList`; `TestSuiteBase`. | [engine/concept-map.md](../../engine/concept-map.md) |
| **extern** | engine, domain | Thin adapters to external runtimes — `SentencePieceTokenizer` (DJL), `Onnx*` models, the Groovy `Ops` DSL — converting at the AR-type boundary. | [extern/concept-map.md](../../extern/concept-map.md) |
| **studio** | engine, compute, domain | Composition and arrangement — `PatternSystemManager`, `AudioScene`/`MixdownManager`, `TemporalSpatialContext`, `ConnectomeNetwork`. | [studio/concept-map.md](../../studio/concept-map.md) |

For the module-by-module reference behind each row, see the layer READMEs
([base](../../base/README.md), [compute](../../compute/README.md), [domain](../../domain/README.md),
[engine](../../engine/README.md), [extern](../../extern/README.md), [studio](../../studio/README.md)).

---

# Part II — Type-alignment families and known gaps

The remainder of this document is the source-verified alignment record. A relationship here is
only what the source declares (`extends`/`implements`). A gap is only listed when closing it would
not require a new module dependency *and* every member of the proposed supertype would be correct
for the subtype; where a link would need a new dependency or cannot honour the contract, that is
said explicitly. A gap may instead be a relationship the source already declares whose contract is
not yet honoured at runtime (for example an implemented interface method that throws); such a gap
names the unmet contract rather than a missing supertype. When something is unclear it is written
as unclear rather than guessed.

## 1. Spatial functions

Functions of a position in space. `Gradient` declares only a normal (`getNormalAt`), and
`Curve` adds a value (`getValueAt`) of an arbitrary type `T`; the specific relationship "the
normal is the normalized gradient of the value" is the contract of scalar implicit surfaces
(`ImplicitSurface` and below), not of every type in this family. The hierarchy starts at a marker (`Differentiable`) and narrows through `Gradient`
and `Curve`, then **branches**: `ImplicitSurface`, `ShadableCurve` and `Volume` are separate
extensions of `Curve`, and `SignedDistanceFunction` and `HeightField` specialize
`ImplicitSurface` below it.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Differentiable<T>` | interface (no supertype) | `compute/algebra` (`org.almostrealism.algebra`) | none — marker |
| `Gradient<T>` | `extends Differentiable<T>` | `compute/algebra` (`org.almostrealism.algebra`) | `getNormalAt(Producer) : Producer<PackedCollection>` (fixed type, independent of `T`) |
| `Curve<T>` | `extends Gradient<T>, Node` | `compute/geometry` (`org.almostrealism.geometry`) | `getValueAt(Producer)` |
| `ImplicitSurface` | `extends Curve<PackedCollection>, VectorFeatures` | `compute/geometry` (`org.almostrealism.geometry`) | `lipschitzBound()`, covariant `getValueAt`/`getNormalAt` returning `CollectionProducer`, default `partialDerivative` |
| `SignedDistanceFunction` | `extends ImplicitSurface` (`@FunctionalInterface`) | `compute/geometry` (`org.almostrealism.geometry`) | `getValueAt(Producer)`; `lipschitzBound()` fixed at `1` |
| `HeightField` | `class implements ImplicitSurface` | `compute/geometry` (`org.almostrealism.geometry`) | bilinear height sampling, analytic normal and Lipschitz bound |
| `ShadableCurve` | `extends Curve<PackedCollection>, Shadable` | `domain/color` (`org.almostrealism.color`) | none of its own — colour value plus shading |
| `Volume<T>` | `extends Curve<T>` | `domain/physics` (`org.almostrealism.physics`) | `inside`, `intersect(Vector, Vector)`, `getSurfaceCoords`, `getSpatialCoords` |

Notes on the declarations:

- `Differentiable` carries no operations; its javadoc names the concept (a function with
  continuous derivatives) and points at `Gradient`. The operations that actually realize the
  concept — `getNormalAt`, `getValueAt` — are declared one and two levels down, on `Gradient`
  and `Curve`.
- `ImplicitSurface` narrows `getValueAt` (declared on `Curve` as `Producer<T>`) and `getNormalAt`
  (declared on `Gradient` as `Producer<PackedCollection>`) covariantly to `CollectionProducer` and adds `lipschitzBound()`, a bound on the rate of change of the value
  (not itself a distance): dividing the value by the bound gives a safe ray marching step. Its
  javadoc states the realignment that motivated this map: an implicit
  surface *is* a `Curve` of scalar values whose normal is the normalized gradient.
- `Curve extends Node` (see family 3), so `Curve` and every type that extends it are also graph
  nodes. `Differentiable` and `Gradient` do not extend `Node`.

### Gaps

- **`Differentiable` is a marker with no members** — a concept documented by an interface that
  carries no operations. A type written against `Differentiable<T>` can do nothing with it; any differentiation
  operation lives on `Gradient`/`Curve` instead. Open because no member that belongs on
  `Differentiable` itself (a value, or a derivative, independent of "normal") has been defined,
  and adding one would reshape every implementor; it needs design, not a mechanical change.
- **`Volume.intersect(Vector, Vector)` is host-valued and parallels the intersection family.**
  It returns a host `double`, and a source comment on the method asks for it to be replaced with
  an intersectable; the producer-valued counterpart is `Intersectable.intersectAt` (family 2).
  `Volume` is in `domain/physics`, which reaches `compute/geometry` transitively through
  `domain/color` (`physics → color → geometry`), so the link would **not** need a new
  dependency. It is open because the signature is host-valued (`double`, and
  `getSurfaceCoords`/`getSpatialCoords` likewise return `double[]`, with a source comment on
  `getSurfaceCoords` asking for a `Producer<Pair>` return): the concept must be moved onto producers before
  `Volume` can satisfy `Intersectable`.

---

## 2. Intersection

Testing a ray against a surface, and the set of points-with-directions that results. The
core intersection operation (`Intersectable.intersectAt`, returning a `ContinuousField`) is
producer-valued; the host-valued members are `DistanceEstimator` in full (`estimateDistance`
returns a `double`) and, on `ShadableSurface`, the `getShadeFront`/`getShadeBack` flags
(`boolean`) and `calculateBoundingSolid` (which returns a `BoundingSolid`).

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Intersectable<T>` | `extends Supplier<Operator<T>>` | `compute/geometry` (`org.almostrealism.geometry`) | `intersectAt(Producer) : ContinuousField`, `expect() : Operator<T>` |
| `DiscreteField` | `extends NodeList<Producer<PackedCollection>>` | `compute/geometry` (`org.almostrealism.geometry`) | none of its own — a list of `Ray` producers |
| `ContinuousField` | `extends DiscreteField, Gradient<PackedCollection>` | `compute/geometry` (`org.almostrealism.geometry`) | none of its own |
| `ShadableSurface` | `extends ShadableCurve, Intersectable<PackedCollection>` | `domain/color` (`org.almostrealism.color`) | `getShadeFront`, `getShadeBack`, `calculateBoundingSolid` |
| `DistanceEstimator` | interface (no supertype) | `domain/space` (`org.almostrealism.space`) | `estimateDistance(Ray) : double` |

Notes and the cross-links this family already carries:

- `ContinuousField` is the join between this family and family 1: it is both a `DiscreteField`
  (a set of sampled points) and a `Gradient` (whose only member, `getNormalAt`, makes the normal
  evaluable anywhere — `Gradient` does not declare a value operation; `getValueAt` lives one
  level down on `Curve`). `Intersectable` returns one.
- `ShadableSurface` is the join between family 1's shading branch (`ShadableCurve`) and this
  family (`Intersectable`): a shadable, intersectable 3D surface.
- `DiscreteField extends NodeList`, so this family is also rooted in the graph family (3).

### Gaps

- **`DistanceEstimator` is "Similar to `Intersectable`" (its own javadoc) but stands alone and
  is host-valued.** It returns a host `double estimateDistance(Ray r)` from a host `Ray`, while
  `Intersectable.intersectAt` is producer-valued. Conceptually its "distance that could lead to
  an intersection" is also what an `ImplicitSurface` yields (family 1), though neither of its
  methods provides it alone: `getValueAt` is not in general a distance and `lipschitzBound()` is
  a rate-of-change bound, and the conservative marching distance is the value divided by the
  bound. `DistanceEstimator` is in `domain/space`, which
  reaches `compute/geometry` transitively, so neither link would need a new dependency; the gap
  is the host-valued signature (`double` + host `Ray`), which must be moved onto producers
  before it can align with either `Intersectable` or `ImplicitSurface`.
- **The position-function family (1) and the ray-intersection family (2) are parallel surface
  descriptions that do not meet.** An `ImplicitSurface` can be ray-marched, but it does not
  implement `Intersectable`. The blocker is contract, not module: `Intersectable.intersectAt`
  specifies a `ContinuousField` of the `t` roots of `p = o + t d`, whereas marching an implicit
  surface yields a hit position, and `expect()` has no natural meaning for a signed-distance
  value. Bridging the two is a design question about the intersection contract — not an
  `instanceof`/adapter, which the project's "honor the interface" design rule forbids.

---

## 3. Graphs

The node/graph/tree vocabulary in `base/relation`, and the spatial types that build on it.
`Group` (enumerable) and `Graph` (neighbour relationships) are kept deliberately distinct;
their javadoc explains why one does not extend the other.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Node` | interface (no supertype) | `base/relation` (`io.almostrealism.relation`) | none — marker |
| `Group<T>` | interface (no supertype) | `base/relation` (`io.almostrealism.relation`) | `children() : Stream<T>`, default `all()` |
| `NodeGroup<T extends Node>` | `extends Group<T>` | `base/relation` (`io.almostrealism.relation`) | none of its own |
| `NodeList<T extends Node>` | `extends NodeGroup<T>, List<T>` | `base/relation` (`io.almostrealism.relation`) | default `children()` over `List.stream()` |
| `Graph<T extends Node>` | interface (no supertype) | `base/relation` (`io.almostrealism.relation`) | `neighbors(T)`, `countNodes()` |
| `Tree<T extends Tree>` | `extends Graph<T>, NodeGroup<T>, Parent<T>, Node` | `base/relation` (`io.almostrealism.relation`) | tree traversal and depth defaults |
| `WeightedGraph<T extends Node>` | `extends Graph<T>, Group<T>` | `base/relation` (`io.almostrealism.relation`) | `edgeWeight(T, T)`, defaults `weightedNeighbors`/`weightedDegree`; enumerable through `Group` |
| `IndexedGraph<T extends Node>` | `extends WeightedGraph<T>` | `base/relation` (`io.almostrealism.relation`) | `nodeAt(int)`, `indexOf(T)`, defaults `neighborIndices`/`edgeWeight(int, int)` |
| `Parent<T>` | interface (no supertype) | `base/relation` (`io.almostrealism.relation`) | `getChildren() : Collection<T>`, default `generate(List<T>)` |
| `Path` | `extends Plural<Node>` | `base/relation` (`io.almostrealism.relation`) | an ordered run of nodes |
| `TreeRef<T extends Tree>` | `class implements Tree<T>` | `base/relation` (`io.almostrealism.relation`) | a reference-backed `Tree` |
| `Mesh` | `extends SpacePartition<Triangle> implements Graph<Vector>, ConsoleFeatures` | `domain/space` (`org.almostrealism.space`) | a graph whose nodes are vertices |
| `PdslNode` | `abstract class implements Tree<PdslNode>` | `domain/graph` (`org.almostrealism.dsl`) | the PDSL abstract syntax tree: `getChildren() : List<PdslNode>` (sub-statements and sub-expressions in source order), `neighbors(node)` = `node.getChildren()`; every node type is a nested subclass |
| `PdslTrace.BlockRecord` | `static final class implements Tree<BlockRecord>` | `domain/graph` (`org.almostrealism.dsl`) | the record of one PDSL build: `getChildren() : List<BlockRecord>` (the records built within a statement, in build order), `neighbors(record)` = `record.getChildren()`; a trace's `getBuilt()` is a forest of these trees |

How the other families root here:

- `Producer` and `Curve` both `extend Node`; `MemoryData` (the supertype of
  `PackedCollection`, hence of `Vector`) extends `Node`. So producers, spatial-function curves
  and every `PackedCollection`-backed value are graph nodes, which is why `Mesh` can bind
  `Graph<Vector>`.
- `DiscreteField extends NodeList` (family 2).

The realignment this family records: the PDSL parse tree *is a* `Tree`. `PdslNode` previously
extended nothing and declared its own `getChildNodes() : List<PdslNode>`, the same contract
`Parent.getChildren()` already names, so a reader of the parser was not pointed at the tree
vocabulary and every PDSL tool walked the AST by hand. `getChildNodes` is now `getChildren`
(covariantly narrowed to `List`), and a parsed `Program` can be handed to anything written
against `Tree`/`Graph`: `children()` streams the whole program in source pre-order, `countNodes()`
counts it, `treeDepth()` measures its nesting. Every member of `Tree` is correct for a parse node:
`getChildren` is the existing child list; `children`/`all`/`countNodes`/`countDistinctNodes`/
`countLeaves`/`sumByPosition`/`treeDepth`/`countDepth`/`ref` are defaults over it; `neighbors` is
overridden to return the node's children (the meaning `Graph`'s javadoc gives a tree's
neighbors), instead of inheriting `Tree`'s throwing default; `generate(List)` keeps `Parent`'s
default, which `Parent` documents as optional (`UnsupportedOperationException` when generation is
not supported) — parse nodes are built by the parser, never rebuilt from a child list. For the
root to be a tree, `Program` now lists its imports and definitions as its children; it reported
none before, which no caller observed because the trace walks `getDefinitions()` directly. Dependency
direction: `ar-graph` reaches `ar-relation` through `ar-geometry → ar-algebra → ar-hardware →
ar-collect → ar-code → ar-relation`, and `ar-relation` depends only on `ar-meta`, so no new edge is
involved.

The record of what a PDSL build produced is a `Tree` for the same reason. `PdslTrace.BlockRecord`
extended nothing although it already declared `getChildren() : List<BlockRecord>` under the
`Parent` name — the records of the blocks built within a statement, such as the inline branches of
a `product` or the body of a called layer. It now implements `Tree<BlockRecord>`, so a build can be
walked, counted and measured (`children()`, `countNodes()`, `treeDepth()`) by anything written
against `Tree`/`Graph` rather than by a hand-written recursion. Every member of `Tree` holds for a
build record for the reasons given above for `PdslNode`: `getChildren` is the existing child list,
the traversal and counting members are defaults over it, `neighbors` is overridden to return the
record's children, and `generate(List)` keeps `Parent`'s optional default (records are made by the
trace, never rebuilt from a child list). A trace's built stage is a list of root records, so the
trace as a whole is a forest of these trees, not one tree. The module and dependency direction are
those of `PdslNode`.

### Gaps

- **`Mesh` implements `Graph<Vector>` (vertices as nodes), but leaves `neighbors` unsupported.**
  `Mesh.countNodes()` returns the vertex count, but `Mesh.neighbors(Vector)` currently throws
  `UnsupportedOperationException`, so the vertex graph is a declared relationship whose adjacency
  operation fails at runtime; any code that calls `neighbors` on a `Mesh` throws. Supplying it
  needs vertex adjacency derived from the triangle index data, which is within `domain/space` and
  needs no new dependency.
- **Triangle-level adjacency is not expressed through the graph hierarchy.** A `Triangle` is
  already a `Node` transitively (`Triangle` → `AbstractSurface` → `ShadableSurface` →
  `ShadableCurve` → `Curve` → `Node`), and the triangles of a mesh are already held in a
  `NodeGroup`: `SpacePartition<Triangle>` extends `SurfaceGroup<Triangle>`, which implements
  `NodeGroup<T>`. The gap is only that triangle adjacency is not stated through
  `Graph`/`neighbors` (and the container is not a `NodeList`). Whether a triangle-level
  graph is wanted is **unclear** — it is recorded here as an observation, not a prescription; a
  round should confirm the need before aligning, because a `Graph` over triangles must honour
  `neighbors`/`countNodes` for every mesh.
- **The neuron connectome is a weighted graph that does not implement this hierarchy.** See
  family 5: `NeuronConnectome` is a neuron-level connectome — N nodes and E weighted edges stored
  in compressed sparse rows — while `CellTypeConnectome` aggregates the same wiring to a dense
  `[T, T]` type-by-type weight matrix. Both are columnar and device-resident, so aligning them
  onto `WeightedGraph`/`IndexedGraph` needs a node abstraction rather than a member rename.
- **`Tree` overrides `neighbors` with a throwing default although `Graph` documents a tree's
  neighbors as its children.** `Scope` overrides it to throw as well, so every `Tree` implementor
  except `PdslNode` is a declared `Graph` whose adjacency operation fails at runtime. Defaulting
  `Tree.neighbors(node)` to `node.getChildren()` would honour the documented meaning for every tree
  (and let `PdslNode` drop its override), but it changes the behaviour of an established interface,
  so it needs approval. Filed as a tracker task (Common project). `PdslTrace.BlockRecord` repeats
  the same `neighbors` override for the same reason; both overrides would go once the default
  changes.

---

## 4. Fields on grids

Values sampled on a structured grid, and the finite-difference calculus over them. This
family sits across two modules, and the word "field" is **overloaded** between it and family
2 (see the caution below).

| Type | Declared as | Module (package) | Role |
|---|---|---|---|
| `FieldCalculusFeatures` | `extends CollectionFeatures` (mixin) | `compute/algebra` (`org.almostrealism.calculus`) | finite-difference operators (`shift`, `gradient`, `divergence`, Laplacians, Poisson relaxation) on a grid collection, as producers |
| `GridBoundary` | `abstract class implements CollectionFeatures` | `compute/algebra` (`org.almostrealism.calculus`) | ghost-cell boundary conditions (`periodic`/`clamped`/`fixed`) used by the operators |
| `HeightField` | `class implements ImplicitSurface` | `compute/geometry` (`org.almostrealism.geometry`) | a 2D grid of heights presented as a 3D implicit surface |

### Gaps

- **`HeightField` is a 2D grid field, but does not use the grid field calculus.** It wraps an
  `[nx, nz]` height collection and, in its private `Sample`, computes slopes
  (`dh/dx`, `dh/dz`) by hand — a derivative-of-height operation related to, but not the same as,
  what `FieldCalculusFeatures.gradient` expresses. `HeightField` is in `compute/geometry`, which
  depends on `compute/algebra`, so a link would **not** need a new dependency. The gap is not a
  direct is-a, because the two differ in sampling contract: `HeightField` differentiates its
  bilinear interpolation of the four surrounding cell corners at arbitrary sub-cell positions,
  whereas `FieldCalculusFeatures.gradient` applies central-difference stencils to a whole-grid,
  node-aligned field. There is also **no interface** naming "a field
  sampled on a grid" that both a grid-calculus field and a `HeightField` implement — the two
  types share the meaning without a common interface naming it. Whether a shared abstraction is worth introducing is
  **unclear** given the different access patterns; it is recorded for a round to judge, not
  prescribed. A third type now carries part of the same idea: `SpectralGrid`
  (`compute/time`, `org.almostrealism.time`, `implements CollectionFeatures`) describes a regular
  periodic grid — its dense shape plus a sample spacing per axis — and derives wavenumber
  quantities from it for `SpectralFeatures`. It is a grid *geometry* with no field values, and no
  interface names "a grid with spacing" either, so it is recorded here as further evidence for a
  shared abstraction rather than aligned.

### Caution: "field" means two different things

`DiscreteField`/`ContinuousField` (family 2, `compute/geometry`) are a *list of `Ray`
producers* — sampled points each with a direction. The "field" of `FieldCalculusFeatures`
(this family, `compute/algebra`) is a *collection sampled on a structured grid*. They share
the word but not the concept: one is an enumerated set of point/direction samples, the other a
dense grid of values. This is coincidental naming, **not** a gap — a link between them would
join unrelated meanings.

---

## 5. Neural dynamics: populations and connectomes

The recurrent neural-dynamics types: a *population* holds device-resident state and advances it
one time step (the simulation-loop owner `SimulationRunner` drives the loop, as `ModelOptimizer`
drives training), and a *connectome* is the weighted wiring between units. The family spans
`compute/time` (the step contract `Temporal`), `domain/graph`, `domain/biology` and
`studio/bioscience`.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Temporal` | `extends TemporalFeatures` | `compute/time` (`org.almostrealism.time`) | `tick() : Supplier<Runnable>` — one state-advancing step, no argument |
| `RatePopulation` | `implements DifferentiableTemporal, LayerFeatures, Destroyable` | `domain/graph` (`org.almostrealism.graph`) | `tick()`, `nextState()`, `getState()`, `getDrive()` (owned), `couplingInput()`, `activate(..)` |
| `LeakyIntegrateAndFirePopulation` | `implements LayerFeatures, Destroyable` | `domain/graph` (`org.almostrealism.graph`) | `step(Producer) : OperationList` (takes the step's synaptic input), `delayedSpikes()`, `reset()` |
| `ExponentialSynapseNeurons` | `implements Block` | `domain/biology` (`org.almostrealism.biology.neuron`) | a pipeline-stage `Block` (input/output shape, forward/backward `Cell`) |
| `PoissonInput` | `implements Block` | `domain/biology` (`org.almostrealism.biology.neuron`) | a `Block` that injects Poisson kicks |
| `ConnectomeNetwork` | `implements Temporal, Setup, Destroyable, CollectionFeatures` | `studio/bioscience` (`org.almostrealism.bioscience.connectome`) | `tick()`, `setup()`, `meanRates(..)` — couples a connectome to a population |
| `NeuronConnectome` | `implements CollectionFeatures, Destroyable` | `studio/bioscience` (`org.almostrealism.bioscience.connectome`) | neuron-level: `getNeuronCount`, `getEdgeCount`, `getWeights` (`[N,N]`, CSR), `getOrdering`, `indexOf(long bodyId)` |
| `CellTypeConnectome` | `implements CollectionFeatures, Destroyable` | `studio/bioscience` (`org.almostrealism.bioscience.connectome`) | cell-type-level aggregate: `getTypeCount`, `getWeights` (`[T,T]`, dense), `getTypeSizes`, `getOutSynapses`, `indexOf(String type)` |

Notes on the declarations:

- The step contract that is already aligned is `Temporal`: a population stepped by
  `SimulationRunner` with a no-argument, state-advancing `tick()` *is a* `Temporal`.
  `RatePopulation` and `ConnectomeNetwork` declare it; each binds its external drive at
  construction — `RatePopulation` allocates and owns a `getDrive()` collection, while
  `ConnectomeNetwork` retains a caller-supplied drive (or, with none, a silent one it allocates)
  — so their step needs no argument.
- `ExponentialSynapseNeurons` and `PoissonInput` are single-signal pipeline stages, so they are
  `Block`s (family of `domain/graph`'s `Cell`/`Block`), not populations.

### Gaps

- **`NeuronConnectome` and `CellTypeConnectome` are weighted directed graphs but do not
  implement the graph hierarchy (family 3).** `NeuronConnectome` holds N neuron nodes and E
  weighted edges in compressed sparse rows (`CompressedRowTraversalOrdering`) — an `[N,N]` signed
  weight matrix backed by only the E stored entries — with `indexOf(long bodyId)`; its CSR row
  offsets and columns are host-readable, so adjacency is available. `CellTypeConnectome` is the
  same wiring aggregated to a dense `[T,T]` type-by-type weight matrix with `indexOf(String type)`.
  The blocker is **contract, not module**: `Graph<T extends Node>`/`WeightedGraph`/
  `IndexedGraph` (`base/relation`, reachable transitively from `studio/bioscience`, so no new
  dependency) are host-object based — `Collection<T> neighbors(T)`, `T nodeAt(int)`,
  `edgeWeight(T,T)` — and the connectomes are columnar and device-resident with no per-neuron
  node object and no `neighbors`/`edgeWeight` members to align. A second, independent mismatch is
  the edge-weight convention: `WeightedGraph` documents its weights as non-negative, with
  `edgeWeight` returning `0` to mean *no edge*, whereas both connectome matrices are **signed**
  (`getWeights()` carries the presynaptic sign — negative for an inhibitory neuron), so even once
  node objects exist, implementing `WeightedGraph` is not behaviour-preserving unless its
  edge-weight contract is broadened or the sign is represented separately. Honouring the contract
  means introducing a neuron-`Node` abstraction and materialising node objects (a design decision
  and a feature, "can be converted to a graph" rather than "is one"), so it is filed rather than
  forced here. This is the same host-object-vs-columnar tension as `Mesh.neighbors` in family 3.
- **`LeakyIntegrateAndFirePopulation` and `RatePopulation` are parallel populations with no
  common contract.** Both own device-resident state and build one step the `SimulationRunner` loop
  drives, but they expose it differently and only one is a `Temporal`. `RatePopulation` owns its
  drive and *is a* `Temporal`, so `SimulationRunner` drives it directly through the no-argument
  `Temporal.tick()`. `LeakyIntegrateAndFirePopulation` builds its step as an `OperationList`
  returned from `step(Producer)` — it takes the step's synaptic input as a
  `Producer<PackedCollection>` argument (its dual data flow emits `delayedSpikes()` and the caller
  forms the weighted input between emit and consume), does not implement `Temporal`, and so reaches
  `SimulationRunner` only through a caller-provided `Temporal` adapter that wraps `step(..)` (as
  `NeuralPopulationSimulationExamplesTest` does). So `LIF` cannot honour the no-argument `tick()`
  as it stands, and naming the shared "driven stepped system" concept would require a **new
  interface** — which this round does not introduce. Filed for a round to judge.

---

## 6. Audio processing

Transforming a source buffer of audio into a destination buffer. This family has two parallel
contracts for the same idea in `engine/audio` (`org.almostrealism.audio.filter`): a
producer-valued one that is the intended target, and a `@Deprecated` host-valued one that a
migration is moving away from. It is the same host-valued-vs-producer-valued tension as the
`Volume` (family 1) and `DistanceEstimator` (family 2) gaps, here within a single module.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `AudioProcessor` | `extends Lifecycle` | `engine/audio` (`org.almostrealism.audio.filter`) | `process(Producer destination, Producer source) : Supplier<Runnable>` (producer-valued, deferred); static `fromWave` |
| `StatelessFilter` | interface (no supertype) | `engine/audio` (`org.almostrealism.audio.filter`) | `filter(..)`; default `toAudioProcessor(..)` adapting a stateless filter to an `AudioProcessor` |
| `EnvelopeProcessor` | `@Deprecated` interface (no supertype) | `engine/audio` (`org.almostrealism.audio.filter`) | `process(PackedCollection input, PackedCollection output) : void` (host-valued, eager); ADSR setters `setDuration`/`setAttack`/`setDecay`/`setSustain`/`setRelease` |
| `FilterEnvelopeProcessor` | `implements EnvelopeProcessor, CellFeatures, EnvelopeFeatures` | `engine/audio` (`org.almostrealism.audio.filter`) | the ADSR setters plus the host-valued `process` |
| `MultiOrderFilterEnvelopeProcessor` | `implements EnvelopeProcessor, Destroyable, CellFeatures, EnvelopeFeatures` | `engine/audio` (`org.almostrealism.audio.filter`) | the ADSR setters plus the host-valued `process` |

Notes on the declarations:

- `AudioProcessor`'s javadoc only links to `EnvelopeProcessor` with `@see`; the supersession is
  declared on `EnvelopeProcessor` itself, whose javadoc is `@deprecated Use AudioProcessor ...`
  and whose source carries a note to use `AudioProcessor` instead. Both `FilterEnvelopeProcessor`
  and `MultiOrderFilterEnvelopeProcessor` carry a source note that they should implement
  `AudioProcessor`.

### Gaps

- **The ADSR envelope processors are `AudioProcessor`s but implement only the deprecated,
  host-valued `EnvelopeProcessor`.** A `FilterEnvelopeProcessor`/`MultiOrderFilterEnvelopeProcessor`
  *is an* `AudioProcessor` (it transforms a source buffer into a destination buffer), and
  everything lives in `engine/audio` so no new dependency is needed. The blocker is **contract,
  not module**: `EnvelopeProcessor.process(PackedCollection, PackedCollection)` is host-valued and
  eager — it is handed concrete buffers and performs the work immediately — whereas
  `AudioProcessor.process(Producer, Producer)` is producer-valued and deferred (returning a
  `Supplier<Runnable>` over arbitrary source/destination producers). The two implementors reach
  that eager result differently: `FilterEnvelopeProcessor` copies the input into a private `input`
  buffer, runs a pre-compiled pipeline, and copies its private `output` buffer back out, while
  `MultiOrderFilterEnvelopeProcessor` has no such fields and passes the caller's collections
  straight into its compiled evaluables, calling `evaluate()`. Either way the pipeline is compiled
  in the constructor against a fixed sample rate and maximum frame count, so honouring
  `AudioProcessor` is a re-architecture onto producers, not a member rename — and doing it by
  evaluating in Java would violate the Producer rules. The two `process` signatures
  (`PackedCollection, PackedCollection` vs `Producer, Producer`) erase to different Java types, so
  a class can declare both at once: *adding* the producer-valued `AudioProcessor.process` is
  therefore an additive, behaviour-preserving step — the existing host-valued overload that the
  tests call stays in place — and only *retiring* the deprecated `EnvelopeProcessor` later forces
  migrating those call sites. Filed for a person to approve rather than forced here; this is the
  same shape as the `Volume`/`DistanceEstimator` gaps in families 1 and 2.
- **The ADSR parameter setters are declared ad hoc outside this family.** `ADSREnvelope`
  (`org.almostrealism.audio.filter`) and `ADSRSynthesisModel` (`org.almostrealism.audio.synth`)
  both declare `setAttack`/`setDecay`/`setSustain`/`setRelease` with the meaning
  `EnvelopeProcessor` gives them. The only interface that names those setters is the deprecated
  `EnvelopeProcessor`, whose host-valued `process` is wrong for an envelope factor or a
  synthesis model, so neither type can implement it. Naming the setters on their own needs a new
  interface. Filed as a tracker task (Common project).
- **`ADSREnvelope` is a `ModulationSource` but does not implement it.** `ModulationSource`
  (`org.almostrealism.audio.synth`, `extends Temporal`; `getValue()`, `getOutput()`, defaulted
  `isBipolar()`) is implemented by `LFO` and `MidiCCSource`. Its javadoc `@see`s `ADSREnvelope` and
  describes "unipolar sources (like envelopes)", and `ModulationRouter`'s javadoc usage example
  passes an `ADSREnvelope` to `addSource`/`connect` — code that does not compile, because
  `ADSREnvelope` implements only `TemporalFactor<PackedCollection>, Lifecycle, CodeFeatures`. Every
  member fits: `getValue()` is its existing `getCurrentLevel()`, `getOutput()` is the level producer
  `ADSREnvelopeData.getCurrentLevel()` that its `getResultant` already returns, `isBipolar()` keeps
  the `false` default (the level is in `[0, 1]`), and `tick()` is already declared through
  `TemporalFactor`; everything is in `engine/audio`, so no dependency is involved. It is open only
  because the alignment renames `getCurrentLevel()` to `getValue()`, and an existing test method
  (`AudioSynthesizerFilterModulationTest`) calls `getCurrentLevel()` directly; keeping both names
  would be a dual member. Filed as a tracker task (Common project).

---

## 7. Tokenization

Converting between human-readable text and sequences of integer token ids, for language-model
inference. One interface names the concept and every text tokenizer implements it; the shared
byte-level BPE pipeline is a base class that implements the interface once for all of its
subclasses.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Tokenizer` | interface (no supertype) | `engine/ml` (`org.almostrealism.ml`) | `encodeAsLong(String) : long[]`, `decodeAsLong(long[]) : String`; defaults `encodeAsInt`/`decodeAsInt` (delegate to the `long` forms) and `encode(String) : PackedCollection` / `decode(PackedCollection) : String` (throw by default — an opt-in for GPU-resident token tensors) |
| `ByteLevelBPETokenizer` | `abstract class implements Tokenizer` | `engine/ml` (`org.almostrealism.ml.tokenization`) | the byte-level BPE pipeline: `encode(String, boolean) : int[]` (with a special-token flag), `decode(int[]) : String`, and the `encodeAsLong`/`decodeAsLong` contract methods that adapt them |
| `SentencePieceBPETokenizer` | `extends ByteLevelBPETokenizer` | `engine/ml` (`org.almostrealism.ml.tokenization`) | overrides only how text becomes symbols and back; inherits the `Tokenizer` relationship |
| `Qwen3Tokenizer` | `extends ByteLevelBPETokenizer implements ConsoleFeatures` | `engine/ml` (`org.almostrealism.ml.qwen3`) | adds a three-argument `encode(String, boolean, boolean)` and Qwen3 vocabulary loading; inherits the `Tokenizer` relationship |
| `TiktokenBPETokenizer` | `abstract class extends ByteLevelBPETokenizer` | `engine/ml` (`org.almostrealism.ml.tokenization`) | reads a tiktoken rank file (base64 token + rank, no separate merge list) and overrides `toSymbols(String)` (a piece that is already a vocabulary token starts as that one symbol) and `getMergePriority(String, String)` (the rank of the concatenated pair); inherits the `Tokenizer` relationship |
| `Clap2Tokenizer` | `extends TiktokenBPETokenizer` | `engine/ml` (`org.almostrealism.ml.clap`) | the GPT-2 `r50k_base` caption tokenizer of a CLAP2 text tower, supplying the tower's control tokens; inherits the `Tokenizer` relationship |
| `ByteTokenizer` | `class implements Tokenizer` | `engine/ml` (`org.almostrealism.ml.tokenization`) | a raw UTF-8 byte tokenizer, not BPE-based, so it implements `Tokenizer` directly |
| `SentencePieceTokenizer` | `class implements Tokenizer` | `extern/ml-djl` (`org.almostrealism.ml`) | a thin adapter over the DJL SentencePiece runtime |

Notes on the declarations:

- The realignment this family records: `ByteLevelBPETokenizer` *is a* `Tokenizer` — converting text
  to and from token ids is exactly the `Tokenizer` contract. Previously the base class implemented
  the full BPE pipeline but declared no supertype, while each concrete tokenizer restated the
  relationship: `SentencePieceBPETokenizer` carried `implements Tokenizer` and its own
  `encodeAsLong`/`decodeAsLong`, and `Qwen3Tokenizer` — though the `Tokenizer` javadoc already named
  it an example — implemented only `ConsoleFeatures` and so could **not** be passed where a
  `Tokenizer` was expected. The contract methods are now implemented once on the base (adapting its
  `int[]` pipeline to the `long[]` contract), so every subclass is a `Tokenizer`. A reader who learns
  this can hand a `Qwen3Tokenizer` to any `Tokenizer` consumer — `StableAudio3.setTokenizer`,
  `AudioGenerator`, `ConditionalAudioSystem`, `LegacyAudioGenerator` (all `studio/compose`, which
  depends on `engine/ml`).
- Every member of `Tokenizer` is correct for `ByteLevelBPETokenizer`: `encodeAsLong`/`decodeAsLong`
  are the special-token-free view of its `encode(String, boolean)`/`decode(int[])` pipeline;
  `encodeAsInt`/`decodeAsInt` are interface defaults over those; and `encode(String)` /
  `decode(PackedCollection)` are the interface's own throwing defaults — an opt-in capability no BPE
  tokenizer overrides, so leaving them unimplemented honours the contract rather than violating it.
  The richer `encode(String, boolean)` entry point stays, because it carries a special-token flag the
  `Tokenizer` contract does not express; it is not a redundant synonym of `encodeAsLong`.
- The tiktoken branch (`TiktokenBPETokenizer` → `Clap2Tokenizer`) is recorded to show the alignment
  holding for new work: because the base class *is a* `Tokenizer`, every tiktoken subclass is one by
  inheritance, with no restatement of the relationship. A `Clap2Tokenizer` is therefore usable
  wherever a `Tokenizer` is expected without any further declaration.

### Gaps

- **`MidiTokenizer` (`studio/compose`, `org.almostrealism.studio.midi`) shares the name but not the
  concept.** It converts MIDI events to and from *compound* tokens (`int[][]`, several attributes
  per event), not text to and from a flat id sequence, so it is not a `Tokenizer` — the method shapes
  and the element type differ. This is coincidental naming, recorded so a later round does not
  mistake it for an orphan of this family.
- **Llama2 tokenizes through the static `BPE` utility (`engine/ml`, `org.almostrealism.ml.BPE`),
  not through a `Tokenizer` type.** `BPE.encode(String, String[], float[], int, int[])` is a
  stateless helper `Llama2` calls directly with the vocabulary it already holds; there is no
  instance tokenizer to carry the relationship, so it stands outside this family. The "every text
  tokenizer implements it" framing above is about tokenizer *types* — a static utility is not one.
  Recorded so a later round does not read it as a `Tokenizer` implementation left unaligned.

---

## 8. Audio autoencoders

Compressing raw audio into a compact latent representation and reconstructing it. One interface
names the concept — `AutoEncoder` — and it is producer-valued and deferred: its `encode`/`decode`
accept and return `Producer<PackedCollection>`, and three `double` accessors describe the
sampling contract. The implementors split into two shapes: thin *adapters* that wrap an already
compiled model and satisfy the interface, and *builders* that assemble a `Block` pipeline and do
not. The split is the same adapter-vs-builder, producer-vs-structure tension seen in the audio
processing family (6).

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `AutoEncoder` | `extends Destroyable` | `engine/ml` (`org.almostrealism.ml.audio`) | `getSampleRate()`, `getLatentSampleRate()`, `getMaximumDuration()` (all `double`); `encode(Producer) : Producer<PackedCollection>`, `decode(Producer) : Producer<PackedCollection>` |
| `CompiledModelAutoEncoder` | `implements AutoEncoder, CodeFeatures` | `studio/compose` (`org.almostrealism.studio.ml`) | the five contract members, over a compiled model |
| `OnnxAutoEncoder` | `implements AutoEncoder, OnnxFeatures` | `extern/ml-onnx` (`org.almostrealism.ml.audio`) | the five contract members, over an ONNX runtime |
| `OobleckAutoEncoder` | `implements LayerFeatures` | `engine/ml` (`org.almostrealism.ml.audio`) | `getAutoencoder() : Block` (builds a pipeline stage) |
| `SAMEAutoEncoder` | `implements TransformerResamplingFeatures, LayerFeatures` | `engine/ml` (`org.almostrealism.ml.audio`) | `encoder(int, int) : Block`, `decoder(int, int) : Block` |

Notes on the declarations:

- `AutoEncoder`'s javadoc names `OobleckAutoEncoder` as its example (`@see`), yet
  `OobleckAutoEncoder` does not implement it — the example is of the *concept*, not of the
  declared relationship.
- The two adapters are genuine `AutoEncoder`s: they hold a compiled model (a Metal/OpenCL kernel
  or an ONNX graph) and expose producer-valued `encode`/`decode` plus the sampling accessors over
  it. The two builders instead return `Block`s from factory methods — `OobleckAutoEncoder`'s
  no-argument `getAutoencoder()`, `SAMEAutoEncoder`'s `encoder(int, int)` / `decoder(int, int)`;
  they describe *how to assemble* an autoencoder rather than *being* one that can encode a producer.
- `PatchedPretransform` (`engine/ml`, same package) also exposes `encode(int, int) : Block` /
  `decode(int, int) : Block`, but it is a parameter-free patch fold with no sample-rate or latent
  notion, so it is not an `AutoEncoder` — coincidental method names, recorded so a later round
  does not read it as an orphan of this family.

### Gaps

- **`OobleckAutoEncoder` and `SAMEAutoEncoder` are audio autoencoders but neither implements
  the `AutoEncoder` interface.** They carry only `Features` mixins — `OobleckAutoEncoder`
  implements `LayerFeatures`, and `SAMEAutoEncoder` implements `TransformerResamplingFeatures`
  and `LayerFeatures` (as the table above shows) — not the concept interface.
  Conceptually each *is an* `AutoEncoder`, and all of `AutoEncoder`,
  `OobleckAutoEncoder` and `SAMEAutoEncoder` live in `engine/ml`, so the link would need **no new
  dependency**. The blocker is **contract, not module**: the interface is producer-valued
  (`encode`/`decode` over `Producer<PackedCollection>`, plus `getSampleRate`/`getLatentSampleRate`/
  `getMaximumDuration`), whereas both types are `Block` *builders* — their `getAutoencoder()` /
  `encoder(int, int)` / `decoder(int, int)` assemble pipeline stages and expose no producer-valued
  encode/decode nor the sampling accessors. Making them `AutoEncoder`s means adding those
  producer-valued members (deriving the latent/sample rates from their configuration and building
  the encode/decode graphs), which is feature work and a design decision — "can be assembled into
  an autoencoder" rather than "is one" — not a member rename. The real `AutoEncoder`s today are
  the adapters `CompiledModelAutoEncoder`/`OnnxAutoEncoder`, which wrap an already compiled model.
  Filed for a person to design rather than forced here; the same shape as the `Volume` (family 1),
  `DistanceEstimator` (family 2) and `EnvelopeProcessor` (family 6) host-or-structure-vs-producer
  gaps.

---

## 9. Transformer configurations

The architectural parameters of a transformer model — widths, depths, head counts, vocabulary and
sequence length. One class names the concept, `TransformerConfig`, and the autoregressive language
models extend it; several newer single-stack transformers carry an equivalent but unrelated
configuration instead.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `TransformerConfig` | `class implements RotationFeatures` | `engine/ml` (`org.almostrealism.ml`) | public `final` fields `dim`, `hiddenDim`, `layerCount`, `headCount`, `kvHeadCount`, `vocabSize`, `seqLen`, `sharedWeights`, `headSize` (`dim / headCount` unless given), and `ropeTheta`, `epsilon`, `experts`, `expertsPerToken` (`0` when the model does not give them); checkpoint-header constructors; `toPdslSettings()`; `getWeightShapes()`, `requireWeights(WeightGroup)` and `createWeights(ropeBase, std, random)` |
| `Qwen3Config` | `extends TransformerConfig` | `engine/ml` (`org.almostrealism.ml.qwen3`) | adds the Qwen3 presets, default rotary base and PDSL model name; inherits the base fields |
| `Llama2Config` | `extends TransformerConfig` | `engine/ml` (`org.almostrealism.ml.llama2`) | adds Llama2-specific fields; inherits the base fields |
| `CausalLanguageModelConfig` | `extends TransformerConfig` | `engine/ml` (`org.almostrealism.ml`) | the shared causal-LM configuration; declares its weight shapes, normalization scales and rotary key |
| `T5GemmaConfig` | `final class` | `engine/ml` (`org.almostrealism.ml.t5gemma`) | private fields read through getters — `getHiddenSize`, `getLayers`, `getHeads`, `getHeadDim`, `getIntermediateSize`, `getVocabularySize`, `getMaxLength`, plus `getNormEpsilon`/`getAttentionSoftcap`/`getRopeTheta` |
| `DiffusionTransformerConfig` | `final class` | `engine/ml` (`org.almostrealism.ml.audio`) | private fields read through getters; many are DiT-specific (patch size, conditioning token/global dims, memory tokens) with no counterpart in `TransformerConfig` |
| `Clap2Config` | `final class` | `engine/ml` (`org.almostrealism.ml.clap`) | the widths/depths/head counts of **two** towers (audio and text) plus a fixed audio front end and a shared embedding width |

### Gaps

- **`T5GemmaConfig` is a single-stack transformer configuration, yet it does not extend
  `TransformerConfig`.** Its members map one-to-one onto the base (`hiddenSize` → `dim`, `layers` →
  `layerCount`, `heads` → `headCount` and `kvHeadCount`, `headDim` → `headSize`, `intermediateSize`
  → `hiddenDim`, `vocabularySize` → `vocabSize`, `maxLength` → `seqLen`), and both types live in
  `engine/ml`, so the link would need **no new dependency**. The blocker is **convention plus
  contract, not module**: `TransformerConfig` exposes its parameters as public `final` fields read as
  `config.dim`, whereas `T5GemmaConfig` (like `DiffusionTransformerConfig`) exposes private fields
  through getters read as `config.getHiddenSize()`. Reconciling the two means either leaving both a
  field and a getter for every parameter (a dual-member the alignment rule forbids) or changing every
  reader — in production and in locked tests — from the getter to the field, which reshapes how an
  **established** contract is consumed. Two inherited members also do not fit a text *encoder*:
  `sharedWeights` describes a classifier the encoder does not have, and `toPdslSettings()` emits
  language-model keys. Aligning the config families is therefore a deliberate API decision (unify on
  fields or on getters; decide what an encoder config inherits) filed for a person, not a
  behavior-preserving rename — the same host-or-convention-vs-contract shape as families 1, 2, 6 and
  8.
- **`DiffusionTransformerConfig` and `Clap2Config` are *not* `TransformerConfig`s.** `Clap2Config`
  configures two towers at once, so there is no single `dim`/`headCount` the base fields could carry;
  a `DiffusionTransformerConfig` is a diffusion-transformer architecture whose conditioning and patch
  parameters have no counterpart in the base. Recorded so a later round does not read either as an
  orphan of this family.

---

## 10. Neural encoders

Turning an input — a token sequence or a waveform — into a dense representation. Several types play
this encoder role, but with **non-uniform contracts**, and **no interface names the concept**, so
none can be used through a shared "encoder" type:

- The three transformer encoders each `implements AttentionFeatures` (the audio one also
  `TemporalFeatures`) and expose a host-level entry point plus a `block` builder. Their outputs
  differ in kind: `T5GemmaEncoder.forward` returns per-position hidden states, while the two CLAP2
  towers return a single pooled embedding.
- `OobleckEncoder` is a convolutional encoder, not a transformer: it *is* a `Block` (through
  `OobleckCodec extends SequentialBlock`), produces a latent sequence rather than an embedding, and
  has neither `AttentionFeatures` nor an `encode`/`forward` method.

| Type | Declared as | Module (package) | The encode member |
|---|---|---|---|
| `T5GemmaEncoder` | `implements AttentionFeatures, Destroyable` | `engine/ml` (`org.almostrealism.ml.t5gemma`) | `forward(long[]) : PackedCollection` (token ids → per-position hidden states `[batch, maxLength, hiddenSize]`); `block()` |
| `Clap2TextEncoder` | `implements AttentionFeatures, Destroyable` | `engine/ml` (`org.almostrealism.ml.clap`) | `encode(PackedCollection)` and `encode(int[])`, each `: PackedCollection` (token ids → pooled caption embedding `[1, embedDim]`); `block()` |
| `Clap2AudioEncoder` | `implements AttentionFeatures, TemporalFeatures, Destroyable` | `engine/ml` (`org.almostrealism.ml.clap`) | `encode(PackedCollection) : PackedCollection` (waveform → pooled audio embedding `[1, embedDim]`) and `encodeClip(PackedCollection)` (windowed, unit-length); `block(int timePatches)` |
| `OobleckEncoder` | `extends OobleckCodec` (itself `extends SequentialBlock`) | `engine/ml` (`org.almostrealism.ml.audio`) | none — the instance *is* the `Block`; the convolutional encoder half of the Stable Audio Open pretransform, producing a latent sequence |

### Gaps

- **There is no `Encoder` interface naming "turns an input into an embedding".** The types above
  share the role without a common supertype, so a consumer that wants "any text encoder" or "any
  encoder" must name a concrete class. This is a *missing generalization*: closing it means
  introducing a new interface, which the concept-alignment round does not do. The member shapes are
  not uniform — the entry point is `forward(long[])` for one, `encode(PackedCollection)` for the CLAP2
  towers and absent for `OobleckEncoder`; the builder is `block()`, `block(int)` or the instance
  itself; the output is per-position hidden states, a pooled embedding or a convolutional latent — so
  which of these types an interface should cover, and its exact contract, is itself a design
  decision. Filed for a person to design rather than forced here. Distinct from family 8
  (`AutoEncoder`), which pairs `encode` with `decode` over producers — these types encode only.

---

## 11. Chemical structure

The atomic-structure types in `domain/chemistry` (`org.almostrealism.chem`). This family is
notable for the opposite reason to most of the others: its *interfaces* are already aligned onto
the `base/relation` graph vocabulary (family 3), and the open items are its concrete leaf types.
A chemical `Substance` is a graph `Node`, an `Atomic` substance is a `Factory` that constructs an
`Atom`, and a `Molecule` is a `Graph` whose nodes are `Element`s.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Substance` | `extends Node` | `domain/chemistry` (`org.almostrealism.chem`) | none — marker; a chemical substance is a graph node |
| `Atomic` | `extends Factory<Atom>, Substance` | `domain/chemistry` (`org.almostrealism.chem`) | inherits `Factory.construct() : Atom` and the `Substance`/`Node` marker |
| `Molecule` | `extends Substance, Graph<Element>` | `domain/chemistry` (`org.almostrealism.chem`) | `neighbors(Element)`, `countNodes()` (both defaulted — see gaps) |
| `Element` | `enum implements Atomic` | `domain/chemistry` (`org.almostrealism.chem`) | `getAtomicNumber()`, `getShells() : List<Shell>`, `construct() : Atom` |
| `Alloy` | `extends ProbabilisticFactory<Atom> implements Atomic` | `domain/chemistry` (`org.almostrealism.chem`) | a probabilistic mixture that constructs an `Atom` |
| `Atom` | `class` (no supertype) | `domain/chemistry` (`org.almostrealism.chem`) | `getProtons()`, `getValenceShell() : Shell`; holds a `List<Shell>` |
| `Shell` | `class` (no supertype) | `domain/chemistry` (`org.almostrealism.chem`) | `getEnergyLevel()`, `subShells() : Iterable<SubShell>`, `merge(Shell)`, `getElectrons(int) : Electrons`; holds a `SubShell[]` |
| `SubShell` | `class` (no supertype) | `domain/chemistry` (`org.almostrealism.chem`) | `getOrbital() : Orbital`, `getElectron(Spin, int) : Electron` |

Notes on the declarations:

- The alignment this family already carries is at the interface level: `Substance extends Node`
  roots chemistry in the graph family (3), `Atomic extends Factory<Atom>` names "a thing that
  constructs an atom" through `base/relation`'s `Factory<V>` rather than an ad-hoc `make()`, and
  `Molecule extends Graph<Element>` states a molecule as a graph of bonded elements.
- `domain/chemistry` reaches `base/relation` (the home of `Node`, `Graph`, `Factory`, `Parent`,
  `Group`) transitively — its pom depends on `ar-physics` and `ar-heredity`, which reach the base
  layer — and it already compiles against those types, so none of the links below would need a new
  dependency.

### Gaps

- **`Molecule` implements `Graph<Element>` but leaves `neighbors`/`countNodes` unhonoured.**
  `Molecule.neighbors(Element)` throws `UnsupportedOperationException` and `countNodes()` returns
  `0` by default, and the only implementor, `Hydrocarbon`, is an empty stub that overrides neither.
  So the element graph is a declared relationship whose adjacency and size operations do not work at
  runtime — the same unhonoured-contract shape as `Mesh.neighbors` in family 3. Honouring it needs a
  concrete molecule carrying real bond data, which is feature work in `domain/chemistry` (no new
  dependency), not a member rename.

  Open question for whoever designs that work: the node type itself may be wrong. `Element` is an
  enum, so every carbon atom in a molecule is the same `Element.Carbon` constant. A `Graph<Element>`
  therefore cannot tell two atoms of the same element apart, although the `countNodes()` javadoc
  describes the count as "atoms (element instances)". In ethane (C₂H₆), `neighbors(Carbon)` cannot
  say *which* carbon is meant, and the six hydrogens collapse into one node. Adding bond data alone
  would not fix this. Honouring the contract probably also needs a per-atom node type (for example a
  bonded `Atom`, or a node that wraps an `Element` with an index), which would change the declared
  type argument `Graph<Element>`. That is a design decision, not a fill-in of the existing defaults.
- **`Atom`, `Shell` and `SubShell` are host-object containers that parallel the `Parent`/`Group`
  vocabulary without implementing it.** An `Atom` holds a `List<Shell>`, a `Shell` holds a
  `SubShell[]` (exposed as an `Iterable<SubShell>` by `subShells()`), and a `SubShell` yields
  `Electron`s — a nested containment that `Parent<T>` (`getChildren() : Collection<T>`) and `Group<T>`
  (`children() : Stream<T>`) already name. Neither link is blocked by the module graph; each is an
  API decision, and the two cases differ:
  - `Atom` exposes no enumeration of its shells at all (only `getValenceShell()`), so making it a
    `Parent<Shell>`/`Group<Shell>` would *add* a capability rather than rename one — "can be
    converted to", not "is a". Whether an atom should publish its shell list is the decision.
  - `Shell.subShells()` is a real enumeration, and `Shell` could become a `Group<SubShell>` without
    breaking anyone: `Group` has a single abstract method, `children() : Stream<T>` (`all()` is
    defaulted), so `Shell` can add `children()` over its `SubShell[]` and keep `subShells() :
    Iterable<SubShell>` unchanged for its existing enhanced-for callers, including the tests under
    `engine/utils` that iterate `for (SubShell sub : shell.subShells())`. What that leaves open is
    API shape, not feasibility: keeping both accessors gives `Shell` two enumerations of the same
    array, while retiring `subShells()` in favour of `children()` changes a signature those tests
    use (`Stream` is not `Iterable`, so the enhanced-for loops would need rewriting).

  These are host-object, CPU-side value types rather than device-resident computation nodes, so the
  alignment is a design decision about whether the chemistry containers should expose the general
  containment vocabulary — recorded here and filed, not forced.

---

## 12. Asynchronous evaluation

How a result is produced on demand. The synchronous contract is `Evaluable<T>` — call `evaluate(args)`
and block for the value. The asynchronous counterpart is `StreamingEvaluable<T>` — `request(args)`
returns immediately and the value is pushed to a downstream `Consumer<T>` when it is ready, so a
dispatch can be ordered after a prior one (`request(args, dependsOn)`) without blocking the requester.
Both root in `base/relation`'s `Computable`. `Evaluable` already names the bridge between them:
`Evaluable.async()` wraps any evaluable as a `StreamingEvaluable` (via `EvaluableStreamingAdapter`),
so *every* evaluable is convertible to the streaming form — the type question below is whether a given
evaluable is *intrinsically* a `StreamingEvaluable`, dispatching its own asynchronous work, rather than
merely convertible to one.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Evaluable<T>` | `extends Computable` | `base/relation` (`io.almostrealism.relation`) | `evaluate(Object...) : T`, `into(Object) : Evaluable<T>`, `createDestination(int)`, default `async() : StreamingEvaluable<T>` |
| `StreamingEvaluable<T>` | `extends Computable` | `base/relation` (`io.almostrealism.streams`) | `request(Object[], Semaphore)`, `setDownstream(Consumer<T>)`; defaulted `request()`, `request(Object[])`, `request(Object[], Semaphore, Consumer<T>)`, `isDispatchBacked() : boolean` |
| `HardwareEvaluable<T>` | `implements Evaluable<T>, StreamingEvaluable<T>, Submittable, Destroyable, Runnable, ArgumentList<T>` | `base/hardware` (`org.almostrealism.hardware.computations`) | wraps a kernel evaluable; routes results to a destination and streams them |
| `DestinationEvaluable<T extends MemoryBank>` | `implements Evaluable<T>, StreamingEvaluable<T>, Runnable, Submittable, Destroyable, ConsoleFeatures` | `base/hardware` (`org.almostrealism.hardware`) | evaluates into a destination `MemoryBank` and streams the result |
| `AcceleratedComputationEvaluable<T extends MemoryData>` | `extends AcceleratedComputationOperation<T> implements StreamingEvaluable<T>, Evaluable<T>` | `base/hardware` (`org.almostrealism.hardware`) | the compiled-computation evaluable |
| `MemoryDataDestination<T extends MemoryData>` | `implements Evaluable<T>` | `base/hardware` (`org.almostrealism.hardware.mem`) | `evaluate(Object...)`, `into(Object)`, `createDestination(int)` — a synchronous factory whose `createDestination` hands back provider-supplied destination memory (the `IntFunction<Multiple<T>>` the constructor is given may allocate, reuse or redirect), while `into(...)` returns a `FixedEvaluable` that redirects every evaluation to an existing destination |

Notes on the declarations:

- The three hardware evaluables (`HardwareEvaluable`, `DestinationEvaluable`,
  `AcceleratedComputationEvaluable`) are all both an `Evaluable` and a `StreamingEvaluable`: they
  participate in the push-based asynchronous contract, delivering results to a downstream
  `Consumer<T>`. Not every request dispatches device work — `HardwareEvaluable` can take a
  short-circuit or non-streaming host-kernel path, and `DestinationEvaluable` can fall back to a
  host (`Provider`/element-wise) strategy, in which cases the result is ordered after `dependsOn`
  on the host rather than chained into a dispatch. Each reports, per request, whether its work was
  actually ordered after a `dependsOn` completion through `isDispatchBacked()`. `base/hardware` reaches `base/relation`
  transitively (`ar-hardware` → `ar-collect` → `ar-code` → `ar-relation`) and already compiles against
  `StreamingEvaluable`/`Evaluable`, so no new dependency is involved in this family.
- `ProcessDetailsFactory` (base/hardware) is the consumer that motivates the asynchronous contract: it
  threads a `dependsOn` completion through a kernel's `StreamingEvaluable` arguments and uses
  `isDispatchBacked()` to decide which arguments can honour that ordering.

### Gaps

- **`MemoryDataDestination` is the one member of this family that is an `Evaluable` only, and its
  source carries a standing note that it should implement `StreamingEvaluable`.** It is a
  synchronous handle producer — `evaluate()` returns a provider-supplied destination (or, through
  `into(...)`, an existing one) with no dispatch. Its three siblings are `StreamingEvaluable`s, and
  `StreamingEvaluable`'s own javadoc describes exactly this case ("a handle-producing host
  evaluable… may disregard `dependsOn`, and reports so through `isDispatchBacked()`"), so a reader
  expects it to be one too. It is **not** aligned in this round because doing so is feature work,
  not a behavior-preserving rename: `MemoryDataDestination` has no member to *move* onto
  `StreamingEvaluable`'s `request(Object[], Semaphore)` / `setDownstream` — it would have to *add*
  push-delivery behaviour. And it is already *convertible* to the streaming form through
  `Evaluable.async()`, so the relationship as it stands is "can be converted to", not an intrinsic
  "is-a". Making it a direct implementor (a non-dispatch-backed host `request` that delivers
  `evaluate(args)` to the downstream without blocking the requester, `isDispatchBacked()` = false,
  preserving the non-blocking semantics the `request` contract requires) is an architecture
  refinement. Adding the interface alone would not change how the destination is handled:
  `ProcessDetailsFactory` already has a concrete `MemoryDataDestination` branch in its argument
  preparation (it forces `evaluateAhead` false to leverage `createDestination`), so for the factory
  to treat the destination through the streaming contract rather than that special case, the
  branch's selection logic would also have to be updated. It belongs to a human-approved change,
  not the alignment round. Filed as a tracker task (Common project). No new dependency is needed —
  only the capability-add distinction keeps it out of scope.

---

## 13. Delegating producer wrappers

A `Producer` that stands in front of another producer, forwarding evaluation to it while
enriching the operation metadata (so a profile reads, for example, `delegate(MatMul_f64_3_2)`
rather than the bare child). `DelegatedProducer` names this concept once — a wrapped producer
`op`, a `direct` flag deciding whether `get()` returns the child evaluable unchanged or a thin
wrapper, and the metadata machinery (`extendDescription`, `prepareMetadata`, `getMetadata`) that
threads the child's description into the wrapper's. `DelegatedCollectionProducer` specializes it
for the collection case, adding the shape members a `CollectionProducer` must answer.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `DelegatedProducer<T>` | `implements Process<Process<?, ?>, Evaluable<? extends T>>, Producer<T>, Countable, Signature, OperationInfo` | `base/hardware` (`org.almostrealism.hardware.computations`) | wrapped `op`, `direct` flag, `metadata`; `extendDescription`, `prepareMetadata`, `getMetadata`, `getChildren`, `get`, `getCountLong`, `isFixedCount`, `signature`, `describe`, `destroy`; `getOutputSize` and `generate` throw `UnsupportedOperationException`; `isolate` returns `this` |
| `DelegatedCollectionProducer` | `extends DelegatedProducer<PackedCollection> implements CollectionProducerBase<PackedCollection, CollectionProducer>` | `compute/algebra` (`org.almostrealism.collect`) | adds `fixedCount`; `getShape` (delegates to the wrapped producer), `traverse`/`reshape` (throw — a delegate is not reshaped), `getOutputSize`, `signature` (appends the shape) |

Notes on the declarations:

- `DelegatedProducer` is not itself a collection producer; `DelegatedCollectionProducer` is the
  member of this family that answers the collection shape contract. It implements
  `CollectionProducerBase` — the base interface `CollectionProducer` extends, not the full
  `CollectionProducer` — forwarding `getShape` to the wrapped producer unchanged and refusing
  `traverse`/`reshape`. A `DelegatedCollectionProducer` is therefore not substitutable where a
  `CollectionProducer` is required.
- `compute/algebra` (`ar-algebra`) depends on `base/hardware` (`ar-hardware`), so a type in
  `compute/algebra` extending `DelegatedProducer` follows an edge that already exists;
  `DelegatedCollectionProducer` lives in `compute/algebra` itself, so extending *it* crosses no
  module boundary at all.

### Gaps

- **`InputStub` is a delegating producer wrapper that does not extend the family, and its source
  carries a standing note that it "should probably extend `DelegatedProducer`".** `InputStub`
  (`compute/algebra`, `org.almostrealism.calculus`) wraps a `producer` and reimplements the same
  metadata machinery under its own field name — `extendDescription` (prefixing `stub(...)` rather
  than `delegate(...)`), `prepareMetadata`, `getMetadata`, `getChildren`, `get` — so a reader of
  one is not pointed at the other even though both express "a producer that fronts another and
  relabels it". It is **not** aligned in this round because the relationship is not a
  behavior-preserving member rename. `InputStub` is an autodiff leaf: it implements the full
  `CollectionProducer` interface and `ParallelProcess`, where the family stops short of both —
  `DelegatedProducer` implements neither, and `DelegatedCollectionProducer` implements only
  `CollectionProducerBase` (the base that `CollectionProducer` extends), not `CollectionProducer`
  or `ParallelProcess`. It also deliberately diverges from the family on
  the very members a specialization would inherit — its `getShape()` resets the wrapped shape to
  traversal axis 0 so a local-partial identity indexes by absolute position (the fix for a
  composite-operand Jacobian defect), where `DelegatedCollectionProducer.getShape()` returns the
  wrapped shape unchanged; its `reshape`/`traverse` rewrap the stub where the family throws; and
  its gradient identity lives in `isMatchRoot`/`matches` (which compares `metadata` ids) and
  `generate`, which rebuilds the stub around the same metadata where
  `DelegatedProducer.generate` throws. Even the metadata-enrichment members are only shared in
  shape, not in behavior: `DelegatedProducer.prepareMetadata` replaces `metadata` with a new
  `OperationMetadata` (and so a new id), while `InputStub.prepareMetadata` updates the display
  name, description and children of a metadata object whose id it keeps — the id that `matches`
  relies on, and that `generate` carries over by passing the same metadata to the protected
  constructor (whose `OperationMetadata` copy keeps the id). Inheriting the family's
  `prepareMetadata` unchanged would give each stub a fresh id and break matching across
  `generate`. Aligning would therefore leave `InputStub` overriding almost everything while
  reconciling the family's `direct`/`fixedCount` semantics against its own — feature work on
  heavily-used differentiation infrastructure, not a rename. No dependency blocks it (`compute/algebra` already depends on
  `ar-hardware`, and `DelegatedCollectionProducer` is in the same module). Filed as a tracker task
  (Common project).

---

## 14. Placement in space

Putting a scene element (a surface, a camera, a light) at a point in 3D space. Two interfaces
in `compute/geometry` (`org.almostrealism.geometry`) name the concept at different
precisions: `Locatable` takes a `Vector`, and `Positioned` is a single-precision `float` view.
Wherever a type implements both, the `Vector` location is authoritative and the float view
reads and writes it.

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Locatable` | interface (no supertype) | `compute/geometry` (`org.almostrealism.geometry`) | `setLocation(Vector)` |
| `Positioned` | interface (no supertype) | `compute/geometry` (`org.almostrealism.geometry`) | `setPosition(float, float, float)`, `getPosition() : float[]` |
| `BasicGeometry` | `class implements Locatable, Positioned, Oriented, Scaled, ...` | `compute/geometry` (`org.almostrealism.geometry`) | `setLocation(Vector)` (also invalidates the cached transform), `getLocation()`; `setPosition`/`getPosition` delegate to them |
| `OrthographicCamera` | `class implements Camera, Locatable, Positioned, ...` | `compute/geometry` (`org.almostrealism.projection`) | `setLocation(Vector)`, `getLocation()`; `setPosition`/`getPosition` delegate to them |
| `PointLight` | `class implements Light, Locatable, Positioned, ...` | `domain/color` (`org.almostrealism.color`) | `setLocation(Vector)`, `getLocation()`; `setPosition`/`getPosition` delegate to them |
| `PlanarLight` | `extends LightBulb implements SurfaceLight, Locatable, ...` | `domain/physics` (`org.almostrealism.light`) | `setLocation(Vector)` |

The subclasses inherit the relationship: every `BasicGeometry` (`ColoredGeometry`,
`GeometryStack`, `TriangulatableGeometry`, `AbstractSurface` and the surfaces built on it,
such as `Sphere`, `Triangle`, `Plane`, `CSG`, `SurfaceGroup` and `PointLightGrid` in
`domain/space`) and every `OrthographicCamera` (`PinholeCamera`, `ThinLensCamera`, and
`PinholeCameraAbsorber` in `domain/space`) is `Locatable`.

Notes on the declarations:

- The realignment this family records: `BasicGeometry`, `OrthographicCamera` and `PointLight`
  *are* `Locatable`. Each already declared `public void setLocation(Vector)`, and its
  `Positioned` methods already delegated to it, but only `PlanarLight` said so. A reader of
  `PointLight` was not pointed at `PlanarLight`, and nothing could hold a camera, a light and a
  surface as the same kind of thing. Now one piece of placement code, such as an editor, an
  animation that moves elements along a path, or a scene loader, can be written against
  `Locatable` for all of them. `Locatable` has one member, `setLocation(Vector)`, and it is
  correct for every implementor: each one stores the vector as its location
  (`BasicGeometry` also marks its transform stale, which is exactly what moving a geometry
  requires).
- Dependency direction: `Locatable` is in `compute/geometry` (`ar-geometry`).
  `domain/color`'s pom lists `ar-geometry` directly, and `domain/physics` reaches it through
  `ar-color`, so every implementor depends on the interface's module and no new edge is needed.

### Gaps

- **`Locatable` can set a location but cannot read one.** Every implementor except
  `PlanarLight` declares `public Vector getLocation()`, so the read side of the concept lives
  ad hoc on each type. Adding `getLocation()` to `Locatable` adds an abstract member to an
  established interface that downstream code may implement, so it needs approval rather than
  a mechanical change. With it in place, `Positioned` could take defaults that delegate to a
  `Locatable` instead of each implementor writing that delegation by hand. Filed as a tracker
  task (Common project).
- **`RigidBody.State` (`domain/physics`) has `setLocation(Vector)`/`getLocation()` but is left
  out.** It is a kinematic state snapshot that holds location beside momentum, velocity and
  force. It is not a scene element that something places, so whether it should be `Locatable`
  is **unclear**. It is recorded here, not aligned.

---

## Candidates examined and set aside

These candidates came up in a survey but are not gaps in an existing family. They are recorded
so that a later round does not examine them again without a reason.

- **`WaveDetailsStore` (`engine/audio`) and `DiskStore<T>` (`engine/ml`)** express the same
  keyed-record-store-with-vector-search contract under different names (`allIdentifiers` vs
  `allIds`, `searchNeighbors`/`NeighborResult` vs `search`/`SearchResult<T>`). The link is
  blocked by module structure: `engine/audio` and `engine/ml` are siblings, each pom lists only
  `ar-utils` among its `ar-*` dependencies, and neither depends on the other. Aligning them also
  means renaming established members. Filed as a tracker task (Common project).
- **`KeyEstimator` and `TempoEstimator` (`engine/audio`, `org.almostrealism.audio.analysis`)**
  share `getSampleRate`, `getVersion` and `estimate(..)`, and differ only in result type
  (`MusicalKey` vs `Tempo`). No existing interface names a versioned estimator.
  `WaveDataFeatureProvider` returns a feature vector, and `WaveTagProvider` writes tags in place.
  Closing this gap is a missing generalization that needs a new interface. Filed as a tracker
  task (Common project).
- **`TempoAware.setBpm(double)`** looks like the contract of `NoteAudioProvider.setBpm(Double)`
  and `TreeNoteSource.setBpm(Double)`, but those take a boxed value in which `null` disables
  tempo scaling. That is a different contract, so the similarity is coincidental.
- **`RayTracer` (`engine/render`)** has a `trace(Producer<Ray>)` like `Engine.trace`, but it
  wraps an `Engine` and returns a `Future`. It can be converted to an `Engine`; it is not one.
- **`Tempo` (`engine/audio` record, BPM plus confidence)** can be converted to a
  `Frequency` (`compute/time`, `forBPM`/`asBPM`) but is not one: a record cannot extend a
  class, and the confidence has no counterpart in `Frequency`.
- **`ConditionalIndexExpression` (`base/code`)** carries a source note asking whether it should
  extend `UniformCollectionExpression`. It should not: `UniformCollectionExpression` applies one
  operation to the operands' *values* at the same index, while `ConditionalIndexExpression`
  rewrites the *index* (modulo the collection size) before reading its single operand, so its
  `getValueAt` and `uniqueNonZeroOffset` cannot be the inherited ones. The similarity is in name
  only.
- **`KdTree` (`domain/graph`)** is a spatial index — points bucketed in leaves, nearest-neighbour
  search — not a hierarchy of nodes a caller walks. Its stem/leaf split is an implementation
  detail, so it is not a `Tree`.
- **`Qwen3OmniAudioConfig` (`engine/ml`)** configures a convolutional downsampler followed by a
  windowed attention encoder, with no vocabulary and no sequence length; like `Clap2Config`
  (family 9) it is not a single-stack `TransformerConfig`.
- **`AudioFileDecoder` (`engine/audio`, `org.almostrealism.audio.format`)** and its WAV, AIFF, FLAC
  and MP3 implementations are a self-contained new family; no existing contract names "decode a
  file into `WaveData`", so there is nothing to align them onto.
- **`PrincipalComponents` (`compute/stats`, `org.almostrealism.stats`)** is a fitted linear
  projection whose `project(Producer) : CollectionProducer` is the contract `Factor<T>`
  (`base/relation`) names as `getResultant(Producer) : Producer<T>`, a unary producer transform.
  No module edge blocks it. It is open because aligning means moving `project` onto
  `getResultant`, and the existing test `PrincipalComponentsTest` calls `project`. It also needs a
  decision on whether `Factor`'s promise to preserve "the semantic meaning" of a computation
  covers a projection to fewer dimensions. Filed as a tracker task (Common project).
- **`SimilarityLayout` (`engine/audio`), `HardwareOperatorMap` (`base/hardware`), `DelegateSpec`
  (`compute/algebra`), `LibraryOrigins` (`engine/audio`) and `CheckpointJson` (`engine/ml`)**
  are new types whose only supertypes are mixins or nothing. Each is a new concept with no
  existing contract to align onto: respectively a fixed low-dimensional layout of embeddings, the
  per-program operator cache that backends extend, a (memory, offset) value pair, a callback
  for recording where samples came from, and a package-private file reader.

---

## How to use this map

To find where a concept lives and what it builds on, start from Part I and follow the link to the
relevant layer's own concept map. To decide whether a *new* type should extend an existing one,
use Part II as follows.

Before introducing a type with a `value`/`normal`/`getValueAt`/`getNormalAt` pair, a
ray-`intersect`, a `neighbors`/node structure, or a state-advancing step the simulation loop
owner drives (a `tick`/`step`), or an operation that transforms a source buffer of audio into a
destination buffer, or a converter between text and token ids, find the family above and extend the existing interface rather
than a `*Features` mixin alone — a population whose step takes no argument *is a* `Temporal`
(family 5), a source-to-destination audio transform *is an* `AudioProcessor` (family 6, in its
producer-valued form), a text-to-token-id converter *is a* `Tokenizer` (family 7), a scene
element placed by a `Vector` location *is* `Locatable` (family 14), and a node that owns an
ordered list of child nodes — a syntax tree, a record of nested builds — *is a* `Tree`, exposing
them as `getChildren()` (family 3). A grid of sampled values is the one
case where that advice is reversed: family 4 records that **no interface names "a field
sampled on a grid"**, and the finite-difference calculus is delivered deliberately through the
`FieldCalculusFeatures` mixin — so reuse that mixin rather than reimplementing its operators or
inventing a parallel interface. If an alignment cannot be made because a member would be wrong
for the new type, or because it would need a new module dependency, record that reason as a new
gap here instead of leaving the concept orphaned.
