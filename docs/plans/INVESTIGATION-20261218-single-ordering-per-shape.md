---
status: proposed
created: 2026-12-18
closed:
tracker: []
---

# One Shape, One Layout: Is It Impossible?

## The rule under examination

Every `Shape` (a `PackedCollection`, a `CollectionProducer`, a provider of a
`PackedCollection`) has exactly one `TraversalPolicy`, and that policy carries exactly one
`TraversalOrdering`.

- For a `PackedCollection`, the ordering *is* its memory layout. Element `i` is stored at
  `offset + order.indexOf(i)`, and it is absent when that position is negative.
- For a `Producer`, the ordering is the layout of the `PackedCollection` you will get back
  when you evaluate it.
- The single exception is a destination the caller supplies whose layout differs from the
  producer's. There the result is remapped into the destination's layout.

The owner asked for a defence of the claim that this cannot work, and for the specific
operations that are impossible under it.

## Answer: it is not impossible

I went through every operation this branch touches, one at a time (the table is below). None of
them needs a second ordering, a "read" ordering beside a "memory" ordering, or a method that
resolves an ordering differently for a particular caller. The rule can be implemented as stated.

There is no impossibility proof to give. What follows explains why the branch looks the way it
does anyway. It then lists each operation and shows how it works under the rule.

## Why the branch grew several ordering concepts

The concepts were not invented because the single-ordering rule failed. They came from a
decision the branch never revisited: **a view's shape was left as whatever the caller passed in.**

On master, a view (`range`, `reshape`, `setDelegate`) stores the caller's `TraversalPolicy`
unchanged. Whatever the view inherits from an ordered delegate is not in that shape. It lives in
`MemoryData.getMemOrdering()`, which walks the delegation chain. So master already has two
answers to the question "how is this laid out":

| Method on master | What it returns |
|---|---|
| `getShape().getOrder()` / `getDelegateOrdering()` | the ordering the caller passed to the view |
| `getMemOrdering()` | that ordering composed with every delegate's ordering |
| `Shape.getOrdering()` | defaults to the first. `CollectionVariable` already writes `source.getShape().withOrder(source.getOrdering())` |

Master also had a real defect here. In an ordered delegate, the offset counts the delegate's
*logical* elements, but `getOffset()` adds it to a *memory* position. Fixing that defect was the
point of this branch.

The correct fix is to make the shape the layout. Instead, the branch kept the shape as the
caller's and taught every consumer to look somewhere else:

- `PackedCollection.getOrdering()` was overridden to return `getMemOrdering()`.
- `CollectionProviderProducer`, `ReshapeProducer` and `DelegatedCollectionProducer` were each
  patched to forward to it.
- `getDelegateMemOrdering()` was added for "the delegate's part only".
- `getOrdering(TraversalOrdering)`, `getMemOrdering(TraversalOrdering)` and
  `Shape.readOrdering(TraversalOrdering)` were added for the sparse transpose.
- The `|stored=` and `|forwarded=` signature suffixes were added because two producers with
  equal shapes could now read memory differently.
- `getViewableLength`, `requireOrderedViewWithinRoot`, `requireExtentWithin`, `getExtent` and
  `getMappedIndexCount` were added to bound views whose shape no longer described their reach.
- `OrderingSegments.contains` and `storedPosition` were added to carry membership through the
  second ordering.

Each addition was a patch for a consumer that read `shape.getOrder()` and got the wrong answer,
because the shape was not the layout.

One recorded episode shows the cost. Composing an ordering in `Shape.readOrdering` "double-applies
the permutation", because the kernel argument has already applied the inherited ordering. That
can only happen when two places each believe they own part of the layout.

The honest reason the shape was never changed: changing what `getShape()` returns for a view
affects everything that compares shapes, checks `isRegular()`, or reshapes. Patching consumers
looked smaller and safer than redefining the view. That optimises for a small diff, not for the
platform. The result is the "looks kind of like it" design the owner rejected.

## How the rule is implemented

There is one mechanism. When any view is constructed, its shape's ordering is computed:

```
view.order = own ∘ shift(offsetIntoParent) ∘ parent.order      (∘ = "then")
```

- Factors that are absent are dropped.
- The shift is a `DefaultTraversalOrdering` offset, so it counts the parent's logical elements.
- The view's memory is the root's memory, and its offset is the root's offset.
- `parent.order` is itself already composed, so a chain of views never needs to be walked again.

After this, the shape the view reports *is* its layout. There is nothing left for
`getMemOrdering`, `getDelegateMemOrdering`, `getOrdering(order)`, `readOrdering` or the signature
suffixes to do.

## Every operation, under the rule

| Operation | Under one ordering per Shape | Impossible? |
|---|---|---|
| Owned collection with an ordering | `memory[offset + order.indexOf(i)]`. The allocation size is `order.getLength()`, a property of the ordering, not a second layout. | No |
| `range(shape, start)` on an ordered collection | `shape.order ∘ shift(start) ∘ this.order`, over the root memory. This fixes master's logical-offset-added-to-memory-position defect. | No |
| `reshape(shape)` with an ordering | `shape.order ∘ this.order` | No |
| `reshape` with no ordering | Keeps `this.order` as it is (same flat index, same layout). | No |
| `repeat`, `traverse`, `traverseEach` | Special cases of the two reshape rows. | No |
| Transpose of a sparse (CSR) matrix | Not a reshape. The transposed ordering maps *entries*, not the matrix's logical elements, which is why master's `reshape` has the `readsSameMembers` special case and the branch added `getOrdering(order)`. Under the rule it is `TraversalOrdering.transpose(rows, cols)` (already on master) applied to the composed ordering. `DelegatedTraversalOrdering` keeps its parts, so for `csr ∘ E` it returns `csr.transpose() ∘ E`. That is one new override of an existing method, and the transpose shape has one ordering. | No |
| Sparse matmul / scatter (`SegmentedWeightedSumComputation`, `SegmentedScatterAddComputation`) | Read the matrix operand through `matrix.getShape().getOrder().segments(...)`. `DelegatedTraversalOrdering.segments` already enumerates a composed ordering. The entry gradient reads the transpose shape from the previous row. No `getMatrixOrdering` resolution is needed. | No |
| Membership of a segment member | The composed ordering is an `IndexSet`: membership is `order.containsIndex(...)`. `OrderingSegments.contains` duplicates that and is removed. | No |
| Provider of a collection (`CollectionProviderProducer`) | Shape is the value's shape, which now includes the full ordering. The kernel binds the root memory at the root offset and reads it through that ordering. The signature is the ordering's signature, with no `\|stored=`. | No |
| `ReshapeProducer` of producer `P` with ordering `O` | Shape order is `O ∘ P.order`, computed at construction. Evaluating it reshapes the result into exactly that shape. | No |
| `DelegatedCollectionProducer` | Has the wrapped producer's shape, so no `\|forwarded=` and no override. | No |
| Computed producer | Its shape is the layout of what it writes, normally dense (no ordering). Every result is laid out the way its shape says. | No |
| Binding an ordering that reads an index table (explicit, split-index, CSR) | `bind(ArgumentProvider)` delivers the table to the kernel. It is the same ordering with its arguments resolved, not a second layout. | No |
| Host read `toDouble(i)` | `memory[offset + order.indexOf(i)]`, or zero when absent. | No |
| Host write `setMem(i, v)` | The same position as the read. Master writes at `getOffset() + i` and ignores the ordering, which is the "separate physical" path the review rejected. Writing to an *absent* element of a sparse layout throws: the layout has no cell for it. A collection's stored values are filled through the regular collection that owns the memory, of which the ordered collection is a view. That is how CSR entries and split-index tables are already built. | No |
| Bounds of a view | One check at construction: the composed ordering's extent over the view's elements must fit in the root's memory. `getViewableLength` and `requireOrderedViewWithinRoot` collapse into it. | No |
| Kernel reuse (`Signature`) | Shape plus the single ordering's signature. Two producers with equal shapes now have equal layouts, so the suffixes are unnecessary. | No |
| Shape equality | `TraversalPolicy.equals` does not compare orderings. A caller that means "same layout" compares orderings too, as `CollectionProvider.into` already does. This is existing behaviour, not a second concept. | No |
| `isRegular()` / `isRegularLayout()` | A view of an ordered collection carries an ordering, so it is correctly irregular. `isRegularLayout` becomes `isRegular`. | No |
| Evaluating into a caller-supplied destination with a different layout | The one sanctioned wrinkle. The output is written at `dest.order.indexOf(i)`, or computed dense and then remapped by a computation. It lives in the evaluate-into path (today `CollectionProvider.into` refuses this case) and nowhere else. | No (this is the exception) |

## The one genuine constraint found

`MemoryData.setDelegate` can be called after construction. `PackedCollection.extract` does this
to re-point a bank of small collections. `PackedCollection.shape` is `final`, so re-pointing a
collection at an *ordered* delegate would change its layout without changing its shape.

This is not an argument for a second ordering. It is a conflict between mutable delegation and
an immutable shape, and it is resolved within the rule in one of two ways:

1. `setDelegate` refuses an ordered delegate (or a nonzero offset into one) after construction.
   This is not free: `PackedCollection.extract` delegates each entry to `this`, which may be
   ordered, and `MemorySharingRegimeTest.relocationOfOrderedMemoryIsRefused` gives an owned
   collection an ordering through `setDelegate(null, 0, order)`.

2. The shape is recomputed when the delegate changes.

The branch takes option 2 in its narrowest form. `PackedCollection.setDelegate` with a non-null
ordering gives the shape that ordering, as the layout over the delegate's memory (the
`MemoryDataAdapter` contract), and `extract` passes each entry the ordering
`getViewOrdering(null, offset, atomicLength)` composes for it. A null ordering moves the memory
and keeps the layout, and is still refused for a view of ordered memory.

## What this means for the branch

The code on the branch should not be patched further. The work is a rewrite toward the table
above:

- Compose at view construction.
- Delete `getDelegateMemOrdering`, `getMemOrdering(TraversalOrdering)`,
  `Shape.getOrdering(TraversalOrdering)`, `Shape.readOrdering`, the `PackedCollection` and
  producer `getOrdering()` overrides, the `|stored=` and `|forwarded=` signatures,
  `getViewableLength`, `requireOrderedViewWithinRoot` and `OrderingSegments.contains`/`storedPosition`.
- Make `MemoryData.getMemOrdering()` return the single stored ordering, which for a
  `PackedCollection` is `getShape().getOrder()`.
- Route `setMem` through that ordering.
- Add `DelegatedTraversalOrdering.transpose`.
- Give the sparse transpose its own operation in place of the `readsSameMembers` branch in
  `reshape`.

The tests the branch added (`OrderedCollectionInputTests`, `CompressedRowTransposeTests`,
`CompressedRowDeltaTests`, `SegmentedScatterAddComputationTests`) describe values, not mechanisms.
They remain the acceptance criteria for that rewrite. Assertions on the removed methods'
existence go with the methods.

## The open review comments

- **`MemoryData.getOffset` and writes through a view of an ordered delegate.** Under the rule
  the offset is the root's and the shift lives in the ordering, so `setMem` must write through
  the ordering exactly as `toDouble` reads. That is the fix. No separate physical write offset is
  introduced.
- **`OrderingSegments.contains` duplicating `IndexSet`.** Under the rule, membership of a member
  is the composed ordering's `containsIndex`, and the ordering already is an `IndexSet`. The
  method is removed rather than renamed, so no second membership concept remains for
  `OrderingSegments` to carry.
