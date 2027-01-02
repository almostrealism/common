# Shape and Traversal System

The shape and traversal system provides the abstraction that maps multi-dimensional
structure onto flat, contiguous memory. Every tensor, matrix, and collection in the
framework is ultimately a one-dimensional array of doubles; `TraversalPolicy` is the
object that gives that flat memory its N-dimensional interpretation.

---

## TraversalPolicy — The Central Type

`TraversalPolicy` is defined in `io.almostrealism.collect`. It extends
`CollectionExtent` — the abstract type that holds the output dimensions and the
traversal axis, and answers everything that depends only on those lengths (sizes
and counts, so `Countable` is inherited from here) — and implements
`Traversable<TraversalPolicy>`, `ShapeRelations` (how one shape broadcasts into,
reshapes into, or aligns with another) and `Describable`. `TraversalPolicy` itself
adds how a position in the output space maps onto an index of the traversed
elements: the axis permutation, the per-axis traversal rate, and any
`TraversalOrdering`.

### Creating a shape

The most common constructor takes dimension lengths as `int` or `long` varargs:

```java
// A 10x20 matrix (200 elements total)
TraversalPolicy matrix = new TraversalPolicy(10, 20);

// A 3D tensor: 4 batches of 8x16 matrices (512 elements)
TraversalPolicy tensor = new TraversalPolicy(4, 8, 16);
```

There is no `shape()` factory method; use the constructor directly.

### Querying dimensions

| Method               | Returns                                              |
|----------------------|------------------------------------------------------|
| `getDimensions()`    | Number of axes (rank)                                |
| `length(axis)`       | Size along a single axis                             |
| `getTotalSize()`     | Product of all dimensions (total element count)      |
| `extent()`           | `int[]` of all dimension lengths                     |
| `getTraversalAxis()` | Current traversal axis (see below)                   |

### Coordinate-to-index mapping

`TraversalPolicy` converts between N-dimensional positions and linear indices:

```java
TraversalPolicy shape = new TraversalPolicy(3, 4);

// Position (1, 2) -> linear index
int idx = shape.index(1, 2);   // returns 6  (1*4 + 2)

// Linear index -> position
int[] pos = shape.position(6); // returns [1, 2]
```

Both `index()` and `position()` also accept `Expression` arguments, producing
symbolic expressions that can be embedded in generated GPU/CPU kernel code.

---

## Traversal — Slicing a Shape into Count and Size

The **traversal axis** splits the dimensions into two groups:

- **Count**: the product of dimensions *before* the axis (how many chunks)
- **Size**: the product of dimensions *at and after* the axis (elements per chunk)

```java
TraversalPolicy shape = new TraversalPolicy(4, 8, 16);
// Default traversalAxis = 0 -> count=1, size=512

TraversalPolicy t1 = shape.traverse(1);
// traversalAxis = 1 -> count=4, size=128

TraversalPolicy t2 = shape.traverse(2);
// traversalAxis = 2 -> count=32, size=16

TraversalPolicy t3 = shape.traverseEach();
// traversalAxis = 3 -> count=512, size=1
```

The relevant methods on `TraversalPolicy`:

| Method           | Description                                              |
|------------------|----------------------------------------------------------|
| `traverse(axis)` | Returns a new policy with the given traversal axis       |
| `traverse()`     | Advances to the next axis (current + 1)                  |
| `consolidate()`  | Moves to the previous axis (current - 1)                 |
| `traverseEach()` | Sets axis = `getDimensions()` (every element separately) |
| `getCountLong()` | `getTotalSize() / getSize()` — number of chunks          |
| `getSizeLong()`  | Product of dimensions from traversalAxis onward          |

The traversal axis determines how GPU kernels partition work. A kernel with
`count=4` and `size=128` dispatches 4 work items, each processing 128 elements.

---

## Fixed vs Variable Count

A `TraversalPolicy` is either **fixed-count** or **variable-count**, controlled
by the `fixed` parameter in the constructor (default is `true`).

```java
// Fixed-count (default) — dimensions are compile-time constants
TraversalPolicy fixed = new TraversalPolicy(10, 20);
fixed.isFixedCount(); // true

// Variable-count — dimensions may change at runtime
TraversalPolicy variable = new TraversalPolicy(false, false, 10, 20);
variable.isFixedCount(); // false
```

**Why this matters for GPU compilation:** fixed-count shapes allow the compiler
to emit constant buffer sizes and loop bounds. Variable-count shapes force the
compiler to generate dynamic size calculations, because the actual count is
determined by the size of arguments passed to `Evaluable.evaluate()` at runtime.

Use fixed-count for model weights and architecture constants. Use variable-count
for batch inputs where the batch dimension is not known until evaluation.

---

## Batches of Items

Many operations are written for one item — a `(2)` pair, a `(3)` vector, a `(6)` ray — and
are applied to a fixed-count batch of them by giving them an `(n, 2)`, `(n, 3)` or `(n, 6)`
collection instead. The batch reaches the kernel only if every shape along the way carries
the leading `n` and traverses it (count `n`); a `(1)` result of count 1 cannot be written to
an `n`-element destination ("The destination count (n) must match the count for the
process (1)").

**Lower-rank subsets are taken from every item.** When the shape given to
`subset(shape, collection, pos...)` has fewer dimensions than the collection, the
collection's leading dimensions enumerate items and its trailing dimensions (one per
dimension of the subset) form each item. The result has the leading dimensions prepended to
the subset shape and traverses them:

```java
// (n, 2) pixel positions -> the (n, 1) first component of every position
CollectionProducer x = subset(shape(1), positions, 0);
// (n, 6) rays -> the (n, 3) origin of every ray (RayFeatures.origin)
CollectionProducer o = subset(shape(3), rays, 0);
```

A subset with as many dimensions as its collection is unchanged: it is taken from the
collection as a whole.

**Constructors of items follow their inputs.** `SlicingFeatures.batchShape(item, inputs...)`
returns `item` with the leading dimensions of the input that has more dimensions than
`item` prepended, and `concat(shape, inputs...)` repeats any input with fewer dimensions
than `shape` over the missing leading dimensions (`SlicingFeatures.repeatItems`). So
`pair(x, y)`, `vector(x, y, z)`, `rgb(r, g, b)` and `ray(origin, direction)` build an
`(n, 2)`, `(n, 3)` or `(n, 6)` batch from `(n, 1)` (or `(n, 3)`) inputs, and a single shared
input — a constant origin, say — is repeated for every item. `VectorFeatures.scale(vectors,
scalars)` multiplies each vector of an `(n, 3)` batch by its own `(n, 1)` scalar.

Together these let a graph written for one item, such as `PinholeCamera.rayAt`, evaluate an
entire batch in one kernel (see [Per-Pixel Kernel Rendering](per-pixel-rendering.md)).

---

## The Traversable Interface

`Traversable<T>` is the minimal interface for axis-based traversal:

```java
public interface Traversable<T> {
    T traverse(int axis);
}
```

The axis parameter controls granularity: axis 0 is the coarsest (entire collection
as one unit), and higher axes are finer (smaller chunks, more iterations). The
interface is parameterized so that `traverse()` returns the implementing type.

---

## The Shape Interface

`Shape<T>` extends `Traversable<T>`, `IndexSet`, and `Describable`. It is the
primary interface for objects that have a multi-dimensional shape:

```java
public interface Shape<T> extends Traversable<T>, IndexSet, Describable {
    TraversalPolicy getShape();
    T reshape(TraversalPolicy shape);
    // ... default methods below
}
```

Key default methods provided by `Shape`:

| Method            | Description                                                    |
|-------------------|----------------------------------------------------------------|
| `reshape(dims)`   | Change dimensions (total elements must match; -1 infers one)   |
| `flatten()`       | Reshape to a single dimension `[totalSize]`                    |
| `each()`          | Alias for `traverseEach()` — traverse individual elements      |
| `traverseAll()`   | `traverse(0)` — treat collection as single unit                |
| `traverseEach()`  | `traverse(getDimensions())` — iterate every element            |
| `consolidate()`   | `traverse(currentAxis - 1)` — coarser traversal                |
| `traverse()`      | `traverse(currentAxis + 1)` — finer traversal                  |

The `reshape` method supports dimension inference with -1:

```java
// Given a shape (4, 8, 16) = 512 elements total
shape.reshape(2, -1);   // produces (2, 256)
shape.reshape(-1, 8);   // produces (64, 8)
```

---

## IndexSet and TraversalOrdering

`IndexSet` defines membership testing for a set of integer indices. Its core method
returns an `Expression` (not a plain boolean), so membership tests can be embedded
in generated kernel code:

```java
public interface IndexSet {
    Expression<Boolean> containsIndex(Expression<Integer> index);
    default Optional<Boolean> containsIndex(int index);
    default OptionalInt getIndexCount();   // leading indices [0, count) it is defined over; empty = unbounded
}
```

`TraversalOrdering` extends both `IndexSet` and `Signature`, and adds index remapping,
kernel binding and a physical length:

```java
// Fragment: the members of io.almostrealism.collect.TraversalOrdering
public interface TraversalOrdering extends IndexSet, Signature {
    Expression<Integer> indexOf(Expression<Integer> idx);          // logical -> physical
    default Expression<Boolean> containsIndex(Expression<Integer> index); // indexOf(index) >= 0
    default TraversalOrdering bind(ArgumentProvider provider);      // returns this by default
    default String signature();                                     // null by default
    default int indexOf(int idx);
    default OptionalInt getLength();                                // physical element count
    default OptionalInt getIndexCountWithin(int positions);         // indices with positions below it
    default Optional<OrderingSegments> segments(int segmentLength); // empty by default
    default Optional<TraversalOrdering> transpose(int rows, int cols); // empty by default
    default TraversalOrdering compose(TraversalOrdering other);     // DelegatedTraversalOrdering
    default TraversalOrdering from(int offset);                     // elements from offset on
}
```

A `TraversalPolicy` can carry a `TraversalOrdering` (accessed via `getOrder()`)
that remaps indices before they reach the underlying memory. Orderings compose:
`traverse(ordering)` on a policy combines the new ordering with any existing one, and
`compose` returns a `DelegatedTraversalOrdering` that applies one ordering after the other.

### The contract

- **Absent elements read as zero.** A logical index with no physical position (an absent
  element of a compact or sparse ordering) maps to a negative position. It is not a member of
  the ordering in the sense of `containsIndex`, and readers treat it as zero, both on the host
  and in generated code.
- **Physical length, not logical length.** `getLength()` is the length of the backing memory
  the ordering reads from: every non-negative position `indexOf` returns is less than it. It
  sizes and bound-checks memory; it is not the number of logical indices the ordering maps.
- **Index count.** `getIndexCount()` is the number of leading logical indices the ordering is
  defined over (empty when every non-negative index is). An ordering that reads a lookup table
  is defined only over the table's entries, so data read through it must have no more elements
  than its index count; a composition takes its count from `getIndexCountWithin`, which counts
  the indices of the first ordering whose positions fall within the second's index count.
- **Views of ordered data.** `from(offset)` is the ordering of a view that starts `offset`
  logical elements into data laid out by this ordering: it composes a `DefaultTraversalOrdering`
  shift before it and addresses the same memory. `MemoryData.getViewOrdering` uses it so that a
  view's single `getMemOrdering()` already includes what it inherits from the data it views;
  the delegate is never consulted to find where an element is stored.
- **Kernel binding.** An ordering whose `indexOf` is a closed-form function of the index
  appears in generated code as it is. An ordering that reads a collection (a lookup table, a
  mask, a pair of index lanes) must have that collection delivered to the kernel as an
  argument: `bind(ArgumentProvider)` returns the equivalent ordering that reads the kernel
  argument instead. Binding is idempotent, so a caller may bind whenever it is prepared.
- **Signatures and kernel reuse.** `signature()` identifies the structure of an ordering so
  that two computations reading inputs with the same structure may share a compiled kernel.
  An ordering that reads a collection returns `null`, which prevents reuse: the collection is
  delivered to the kernel as an argument with no position in the computation's process tree,
  so a reused kernel would read the collection of the computation it was compiled for.
- **Segment enumeration.** `segments(segmentLength)` optionally returns an `OrderingSegments`
  enumeration of the members of each run of `segmentLength` consecutive logical indices (the
  rows of a matrix, when the segment length is its number of columns): `start(s)` and
  `length(s)` locate segment `s`'s members as a contiguous run of the enumeration, `offset(q)`
  gives the logical offset within its segment of member `q`, and `position(q)` gives the element
  of the backing memory that holds its value. `position` is the member itself by default, which
  is correct when the members are stored in enumeration order; an ordering whose members are not
  (the transpose of a compressed-sparse-row matrix) maps each member to where it is stored. A
  computation that needs only the members (a reduction of each row of a sparse matrix) visits
  them through it, instead of reading every logical index through `indexOf`. When it is empty
  (the default), reading through `indexOf` remains correct.
- **Structural transpose.** `transpose(rows, cols)` optionally returns an ordering that reads
  the `(cols, rows)` transpose of the matrix this ordering describes from the same physical
  positions, so a transpose moves no element. `SlicingFeatures.transpose` uses it for a 2D
  collection; when it is empty (the default) the transpose reads every element through
  `indexOf`.

### Ordered collections as kernel inputs

A `PackedCollection` whose shape carries an ordering may be the input to any kernel:
element-wise math, reshape, subset, pad and matrix multiplication all read it through the
ordering (`OrderedCollectionInputTests` in `engine/utils` covers each of these, on the native
backend and, where the host has one, on Metal). A computation's own output never carries an
ordering: `CollectionProducerComputationBase` strips the ordering from the output shape, because
a computation produces a dense output with one element per logical index. Writing only the
positions an ordering gives would be a scatter or a segmented reduction, not an ordinary
computation.

### Shipped orderings

| Ordering | Module | Mapping |
|---|---|---|
| `DefaultTraversalOrdering` | `base/code` | Identity, optionally with a fixed length; also the shift `idx + offset` that `from(int)` composes |
| `RepeatTraversalOrdering` | `base/code` | `idx % length`, so the sequence repeats |
| `IndexExpressionTraversalOrdering` | `base/code` | Positions read from a `TraversableExpression` |
| `DelegatedTraversalOrdering` | `base/code` | One ordering applied after another (what `compose` returns) |
| `ExplicitIndexTraversalOrdering` | `compute/algebra` | A lookup table in a `PackedCollection`; `-1` marks an absent element |
| `IndexMaskTraversalOrdering` | `compute/algebra` | A mask of the logical indices that are present, searched for each lookup |
| `SplitIndexTraversalOrdering` | `compute/algebra` | A lookup table split into high and low lanes, exact above 2^24 in FP32 |
| `CompressedRowTraversalOrdering` | `compute/algebra` | A compressed-sparse-row matrix: each row's entries searched for each lookup, enumerable by row through `segments(int)`, and transposed structurally through `transpose(int, int)` |

`IndexMaskTraversalOrdering`'s search has no closed form: it is a chain of comparisons against
the mask entries, so each lookup costs one comparison per mask entry. It suits small masks,
not a large sparse structure. `ExplicitIndexTraversalOrdering` stores positions as floating
point values, which a 32-bit backend holds exactly only up to 2^24; above that, use
`SplitIndexTraversalOrdering` (see
[Dynamic Indexing](dynamic-indexing.md#integer-exact-indices-above-224-split-index-ordering)).

---

## Relationship to PackedCollection

`PackedCollection` (in `org.almostrealism.collect`) holds a flat memory buffer
and a `TraversalPolicy` that gives it shape:

```java
// Create a 10x20 collection (200 elements of flat memory)
PackedCollection<?> data = new PackedCollection<>(new TraversalPolicy(10, 20));

// The shape is always accessible
TraversalPolicy shape = data.getShape();
shape.getDimensions();  // 2
shape.length(0);        // 10
shape.length(1);        // 20
shape.getTotalSize();   // 200
```

`PackedCollection` implements `Shape`, so all traversal and reshape operations
apply directly:

```java
PackedCollection<?> flat = data.flatten();          // shape (200)
PackedCollection<?> batched = data.traverse(1);     // count=10, size=20
PackedCollection<?> each = data.traverseEach();     // count=200, size=1
```

The traversal axis on a `PackedCollection`'s shape determines how operations
like kernel dispatch partition the data. The underlying flat memory is never
rearranged; only the `TraversalPolicy` interpretation changes.

---

## Additional Shape Operations

`TraversalPolicy` provides several methods for constructing derived shapes:

| Method                       | Description                                          |
|------------------------------|------------------------------------------------------|
| `prependDimension(size)`     | Add a new outermost dimension                        |
| `appendDimension(size)`      | Add a new innermost dimension                        |
| `append(TraversalPolicy)`    | Concatenate dimensions from another policy           |
| `permute(order)`             | Reorder dimensions (like NumPy transpose)            |
| `repeat(count)`              | Tile along the traversal axis                        |
| `repeat(axis, count)`        | Tile along a specific axis                           |
| `withRate(axis, num, denom)` | Change the traversal rate of the input axis an output axis reads |
| `subset(shape, index, loc)`  | Compute index mapping for extracting a sub-region    |

These methods return new `TraversalPolicy` instances; the original is immutable
with respect to its dimensions and axis configuration.
