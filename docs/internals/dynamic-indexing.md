# Dynamic Indexing: traverseEach and integers()

## Overview

Dynamic indexing allows collections to be accessed with computed indices rather than
static offsets. This is essential for operations like gather, scatter, and permutation.

## Key Functions

### `integers(start, count)`

Creates a producer that generates a sequence of integers from `start` to `start + count - 1`.

**Location**: `CollectionFeatures.java`

```java
// Creates [0, 1, 2, 3, 4, 5]
Producer<PackedCollection> indices = integers(0, 6);

// Creates [5, 6, 7, 8, 9]
Producer<PackedCollection> indices = integers(5, 5);
```

**Implementation**: Uses `IndexProjectionProducerComputation` to generate index values at runtime.

### `traverseEach(producer)`

Creates a traversal that uses values from another producer as indices.

**Location**: `CollectionFeatures.java`

```java
// Use values from 'indices' collection as the index for each element
TraversalPolicy policy = traverseEach(p(indices));
```

**Implementation**: Returns a `TraversalPolicy` where the index at position `i` comes from
`indices.valueAt(i)` rather than being `i` itself.

### `traverse(axis, producer)`

Traverses a collection along a specific axis with dynamic indexing.

**Location**: `CollectionFeatures.java`

```java
// Traverse axis 0 of buffer, using dynamic indices
Producer<?> view = traverse(0, c(p(buffer), shape, indexProducer, traverseEach(p(indices))));
```

## Common Patterns

### Gather (Reading with Dynamic Indices)

Read from positions specified by an index array:

```java
PackedCollection data = new PackedCollection(shape(10)).fill(/* values */);
PackedCollection indices = new PackedCollection(shape(5)).fill(3, 1, 4, 1, 5);

// gathered[i] = data[indices[i]]
Producer<?> gathered = traverse(0, c(p(data), shape(10),
                                      integers(0, 5),
                                      traverseEach(p(indices))));
```

### Integer-Exact Indices Above 2^24 (Split-Index Ordering)

Index data is ordinarily held in a floating-point `PackedCollection`. On a single-precision
backend (Metal, or any FP32 context) a `float` represents integers exactly only up to
`2^24` (16,777,216), so an index above that bound is **rounded when it is stored** — before
any kernel runs. A gather over a table with more than `2^24` elements then reads the wrong
element: `2^24 + 1` is stored as `2^24`, and `2^24 + 5` as `2^24 + 4`. The same applies to the
positions of an `ExplicitIndexTraversalOrdering`.

For such positions, read the table through a `SplitIndexTraversalOrdering`
(`compute/algebra`, `org.almostrealism.collect`). A gather is then nothing more than a
collection configured with that ordering: every computation that reads it respects the
ordering, so there is no special-purpose gather operation.

```java
// gathered[i] = data[positions[i]], exact for every int position
SplitIndexTraversalOrdering order = SplitIndexTraversalOrdering.of(16777216, 16777217, 16777221);
PackedCollection gathered = new PackedCollection(shape(3), 0, data, 0, order);

// Any computation reads it through the ordering, including the index argument of c()
Producer<?> doubled = cp(gathered).multiply(2.0);
```

Computations never refer to a particular ordering. The ordering travels with the collection's
shape, and when a kernel is compiled the ordering's lane collection is delivered as a kernel
argument through `TraversalOrdering.bind`, exactly as for `ExplicitIndexTraversalOrdering`.
`c(shape, collection, index)` therefore respects an ordering on either its collection or its
index argument.

**Representation.** Each integer position `v` is stored as two values, interleaved so logical
index `i` occupies elements `2i` and `2i + 1` of an `(n, 2)` lane collection:

```
hi = floorDiv(v, BASE)
lo = floorMod(v, BASE)
v  = hi * BASE + lo
```

`BASE` is `SplitIndexTraversalOrdering.BASE = 2^12`. For any `int` position the high lane's
magnitude is at most `2^19` and the low lane lies in `[0, 2^12)`, so both lanes are exactly
representable in FP32 (any power of two in `[2^12, 2^24]` would also work; `2^12` leaves the
widest margin on the low lane). A negative position marks an absent element, which reads as
zero; the high lane carries the sign. The ordering owns both directions of the layout:
`SplitIndexTraversalOrdering.encode(int...)` produces the lanes, `of(int...)` stores them in one
transfer (through the host ingest factory `PackedCollection.ofSplitIndices`), and `indexOf`
decodes them. The constructor rejects a lane collection whose last
dimension is not `LANES = 2`, so an ordinary single-lane index table cannot be misread as lanes.

**Exactness guarantee.** `SplitIndexTraversalOrdering.indexOf` reads both lanes, converts each to
an integer, and computes `hi * BASE + lo` on integer expressions inside the kernel — the same
technique `CollectionFeatures.rows` uses for row addresses — so the position never passes back
through a floating-point value. The reconstruction is exact for the full `int` range
(below `2^31`); positions beyond that would need a `long` reconstruction, which is not provided.

**When to use it.** Prefer the split ordering for positions that can exceed `2^24`: sparse row
offsets, edge lists, and gathers over large flat tables. For small position sets
`ExplicitIndexTraversalOrdering` or the plain gather `c(shape, collection, index)` is simpler and
equivalent. The representation is opt-in — ordinary collections keep their precision.

**Testing on FP32.** A position above `2^24` cannot be read back from an FP32 output buffer, and a
table holding `data[i] = i` rounds its payload exactly as a float index rounds the address, so
the bug is invisible with such data. Exactness is observable only through *which element* is
read, using a payload that is exact and distinct between adjacent addresses (for example the
address modulo 16, computed from the integer kernel index). See `SplitIndexTests`.

### Sparse Matrices (Compressed-Sparse-Row Ordering)

A sparse matrix is an ordinary `PackedCollection` whose shape carries a
`CompressedRowTraversalOrdering` (`compute/algebra`, `org.almostrealism.collect`). The ordering
holds the compressed-sparse-row index structure — row offsets and the column of each entry, both
in the split layout above — and the collection's memory holds only the entries:

```java
// [[1, 0, 2],
//  [0, 0, 0],
//  [0, 3, 0]]
CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(3,
        new int[] { 0, 2, 2, 3 }, new int[] { 0, 2, 1 });
PackedCollection matrix = new PackedCollection(new TraversalPolicy(order, 3, 3));
matrix.fill(1.0, 2.0, 3.0);   // the three stored entries
```

Every existing computation reads the collection as the dense matrix: `indexOf(i * cols + j)`
searches row `i` for column `j` and an absent element reads as zero (see
`CompressedRowOrderedComputationTests`, which checks dozens of computations against the dense
equivalent). That search costs one comparison per entry of the longest row.

A computation that needs only the stored entries asks the ordering for an enumeration of its
rows with `TraversalOrdering.segments(cols)`, which gives the start and length of each row and
the column of each entry. `matmul` does this: when the matrix's ordering enumerates its rows, the
product is a `SegmentedWeightedSumComputation` — one work item per output element, whose
native loop bound (the row length) is read from device memory, each output written once with no
atomics. On Metal each work item is a SIMD group whose lanes share the row's entries and combine
their partial sums with `simd_sum`. It never forms a logical index of the matrix, so the matrix's logical size may exceed
the range of an `int` (only its memory, the entries, is bounded by `int`); because its iteration
count is data-dependent, it is always compiled into a kernel of its own.

The transposed product `Aᵀ · g` (the input gradient of `A · x`) uses the same kernel, and needs
nothing from the caller beyond the ordinary transpose:

```java
CollectionProducer gradient = matmul(cp(matrix).transpose(), cp(g));
```

`CollectionProducer.transpose()` delegates to `SlicingFeatures.transpose(Producer)`, which asks
the ordering of a 2D collection for the ordering of its transpose
(`TraversalOrdering.transpose(rows, cols)`, empty by default). Every other way of writing the
transpose of a 2D collection resolves to the same structural transpose: an enumeration that
amounts to a transpose (`PackedCollectionEnumerate.isTranspose()`, so `transpose(1)` and
`enumerate(1, 1)`) and `permute(1, 0)`, so none of them falls back to the dense path. A
`CompressedRowTraversalOrdering` answers with `transpose()`: a compressed-sparse-row ordering of
`Aᵀ` (the compressed-sparse-column structure of `A`) over the **same physical positions**. Its
rows are the columns of `A`, and since a column's entries are not contiguous in memory, it also
carries `positions`, the physical position of each member, so the entries are never copied or
reordered. The transpose is a view of the same memory read through that ordering, so it stays
lazy and composes with any producer. Its index structure is derived once, from the host copy of
the row offsets and columns, and kept on the ordering. The enumeration exposes the indirection
through `OrderingSegments.position(member)`, which is the member itself unless the ordering says
otherwise, and `SegmentedWeightedSumComputation` reads each entry there. Every index array is in
the split layout, so the transpose is exact above `2^24`. Reading the transpose element by
element (any dense consumer) remains correct through `indexOf`, which searches a column of `A`
and returns the position of the entry. Transposing twice gives an ordering of `A` again (see
`CompressedRowTransposeTests`).

The reduced deltas of the sparse product use the same transpose and copy nothing, so a gradient
reads the entries as they are when it is evaluated (a trained sparse weight changes between
steps). `SegmentedWeightedSumComputation.deltaDependent` forms the input gradient
`matmul(A, x).delta(x, ReduceAxis.OUT, g)` as the product of `cp(A).transpose()` with `g`, which
is itself a `SegmentedWeightedSumComputation` that reads the memory of `A` in place. The gradient
with respect to the stored entries, `delta(A, ReduceAxis.OUT, g)`, is a
`SegmentedOuterProductComputation`: one element per stored entry `k`,
`Σ_w g[row(k), w] · x[column(k), w]`, where `row(k)` is read through
`TraversalOrdering.memberSegments(segmentLength)` (a split-layout index of the row of each entry,
index metadata derived once on the host). Neither delta forms a Jacobian, so both apply to
matrices whose logical size exceeds `int` (see `CompressedRowDeltaTests`). The `ReduceAxis.IN`
(forward-mode) deltas are the product of `A` with the input's tangent and the product with the
input of a matrix whose entries are the tangent; the full Jacobian (`ReduceAxis.NONE`) has no
reduced form, and the general implementation refuses it with an `UnsupportedOperationException`
because the segmented product is not a `TraversableExpression`.

```java
CollectionProducer input = cp(x);
CollectionProducer weights = cp(sparseMatrix);
CollectionProducer inputGradient = matmul(cp(sparseMatrix), input).delta(input, ReduceAxis.OUT, cp(g));
CollectionProducer entryGradient = matmul(weights, cp(x)).delta(weights, ReduceAxis.OUT, cp(g));
```

### Scatter (Writing with Dynamic Indices)

Write to positions specified by an index array:

```java
PackedCollection buffer = new PackedCollection(shape(rows, cols));
PackedCollection rowIndices = new PackedCollection(shape(rows)).fill(/* row indices */);
PackedCollection values = new PackedCollection(shape(rows)).fill(/* values to write */);

// buffer[i, rowIndices[i]] = values[i]
Producer<?> dest = traverse(0, c(p(buffer), shape(buffer),
                                  integers(0, rows),
                                  traverseEach(p(rowIndices))));
a(dest, p(values)).get().run();
```

### Multi-Dimensional Dynamic Indexing

Access with multiple dynamic index dimensions:

```java
// buffer[i, j, indices[i,j]]
Producer<?> view = traverse(2, c(p(buffer), shape(buffer),
                                  integers(0, lastDimSize),
                                  traverseEach(p(indices))));
```

## TraversableExpression Interface

Dynamic indexing is implemented through `TraversableExpression`:

```java
public interface TraversableExpression<T> {
    Expression<T> getValueAt(Expression<?> index);
    Expression<T> getValueRelative(Expression<?> offset);
}
```

When an expression has dynamic indices, `getValueAt(index)` returns an expression that
computes the actual memory offset at runtime rather than compile time.

## Assignment with Dynamic Destinations

**Important**: When assigning to a dynamically indexed destination, the scope-based
assignment path must be used (see `assignment-optimization.md`).

The scope-based path generates code like:
```c
destination[computeIndex(i)] = source[i];
```

Rather than the short-circuit path which would evaluate the destination to a temporary.

## Expression Simplification

Dynamic index expressions often need simplification to generate efficient code:

```java
// Before simplification: complex nested index computation
// After simplification: simpler form that generates better native code
Expression simplified = expression.simplify(context);
```

See `ScopeSettings.isSeriesSimplificationTarget()` for simplification configuration.

## Debugging Tips

1. **Check index bounds**: Ensure index producer values are within valid range
2. **Verify traversal axis**: Wrong axis leads to incorrect memory offsets
3. **Check destination type**: Dynamic destinations require scope-based assignment
4. **Examine generated code**: Use logging to see what native code is generated

## Test Cases

See `CollectionComputationTests.java`:
- `integersIndex` - Basic reading with integers()
- `integersIndexAssignment` - Writing with dynamic indices
- `integersRangeLarge` - Large-scale integer sequences

See `SplitIndexTests.java`:
- `storageIsExactAboveSinglePrecision` - Split lanes recover positions above 2^24 exactly
- `readIsExactAboveSinglePrecision` - A kernel reading through the split ordering selects the exact element above 2^24
- `kernelReadsEveryStoredPosition` - Reads across the lane boundary (`BASE - 1`, `BASE`, `BASE + 1`)
- `gatherRespectsOrderedCollection` / `gatherRespectsOrderedIndex` - `c(shape, collection, index)` respects an ordering on either argument
- `retraversedViewReadsTheSameElements` - Re-traversing an ordered view keeps reading the same elements
- `reshapedOffsetViewReadsTheSameElements` - Reshaping an ordered view at a non-zero offset, at traversal axis 0 or beyond the first dimension, keeps the offset and applies the ordering once
- `negativePositionIsAbsent` - Negative positions keep their sign in the high lane and read as zero
- `storageRoundTripsIntExtremes` - `Integer.MAX_VALUE` and `Integer.MIN_VALUE` round-trip with a high lane of magnitude at most 2^19
- `lengthCoversLargestPosition` - The ordering addresses one more position than the largest stored
- `lengthIsZeroWhenEveryPositionIsAbsent` - An ordering whose positions are all negative addresses no positions rather than reporting a negative length
- `lengthDoesNotOverflowAtIntLimit` - The length is computed without `int` overflow; a stored `Integer.MAX_VALUE` is rejected
- `rejectsIndexWithoutTwoLanes` - The ordering refuses a lane collection whose last dimension is not 2

## See Also

- [Kernel Count Propagation](kernel-count-propagation.md) - How traversal affects kernel counts
- [Assignment Optimization](assignment-optimization.md) - How dynamic destinations affect assignment paths
- [Expression Evaluation](expression-evaluation.md) - Overall compilation pipeline
