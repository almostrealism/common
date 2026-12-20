/*
 * Copyright 2024 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.almostrealism.collect;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.uml.Signature;

import java.util.Optional;
import java.util.OptionalInt;

/**
 * Defines a reordering of element indices for traversal.
 *
 * <p>A {@code TraversalOrdering} maps each logical output index to the actual position
 * within the underlying element sequence. It is used by {@link TraversalPolicy} to
 * transform indices during collection traversal, enabling patterns such as repetition,
 * permutation, or arbitrary index remapping.</p>
 *
 * <p>A logical index that has no physical position (an absent element of a compact or
 * sparse ordering) maps to a negative position, and is not a member of the ordering in
 * the sense of {@link #containsIndex(Expression)}. Readers of an ordered collection treat
 * such an element as zero, both on the host and in generated code.</p>
 *
 * <h2>Generated code</h2>
 * <p>An ordering whose {@link #indexOf(Expression)} is a closed-form function of the index
 * (such as {@link RepeatTraversalOrdering}) can appear in generated code as it is. An
 * ordering that reads a collection to map an index (a lookup table or a mask) must have that
 * collection delivered to the kernel as an argument; {@link #bind(ArgumentProvider)} returns
 * the equivalent ordering that reads the kernel argument instead.</p>
 */
public interface TraversalOrdering extends IndexSet, Signature {
	/**
	 * Maps a logical traversal index to the physical position in the element sequence.
	 *
	 * @param idx the logical traversal index expression
	 * @return an expression representing the physical position, which is negative when the
	 *         logical index has no physical position
	 */
	Expression<Integer> indexOf(Expression<Integer> idx);

	/**
	 * {@inheritDoc}
	 *
	 * <p>For an ordering, membership means that the logical index has a physical position.
	 * Returns {@code indexOf(index) >= 0}.</p>
	 */
	@Override
	default Expression<Boolean> containsIndex(Expression<Integer> index) {
		return indexOf(index).greaterThanOrEqual(0);
	}

	/**
	 * Returns an ordering equivalent to this one that can appear in the generated code of a
	 * kernel whose arguments are obtained from the given {@link ArgumentProvider}.
	 *
	 * <p>An ordering that reads a collection in order to map an index obtains an argument for
	 * that collection from the provider, so that the collection is delivered to the kernel and
	 * {@link #indexOf(Expression)} renders as a read of it. The default returns this ordering,
	 * which is correct for an ordering whose mapping is a closed-form function of the index.</p>
	 *
	 * <p>Binding is idempotent: because the provider supplies the same argument for the same
	 * collection however often it is asked, binding again to the same provider yields an
	 * ordering that reads the same argument, so a caller may bind whenever it is prepared.</p>
	 *
	 * @param provider the provider of the kernel's arguments
	 * @return the equivalent ordering to use in generated code
	 */
	default TraversalOrdering bind(ArgumentProvider provider) {
		return this;
	}

	/**
	 * Returns the most kernel arguments {@link #bind(ArgumentProvider)} obtains from a provider:
	 * one for each collection this ordering reads in order to map an index.
	 *
	 * <p>These arguments have no position in the process tree of the computation whose kernel
	 * reads this ordering, so a structural bound on that kernel's arguments must add them
	 * explicitly. The count must never be lower than what {@link #bind(ArgumentProvider)}
	 * actually obtains. The default is zero, which is correct exactly when {@link #bind}
	 * returns this ordering without consulting the provider.</p>
	 *
	 * @return the most arguments binding this ordering adds to a kernel
	 */
	default int getArgumentCount() {
		return 0;
	}

	/**
	 * Returns a signature that identifies the structure of this ordering, so that two
	 * computations reading inputs with the same structure may share a compiled kernel.
	 *
	 * <p>The default returns {@code null}, which prevents the reuse of a compiled kernel. That
	 * is required of any ordering that reads a collection: the collection is delivered to the
	 * kernel as an argument with no position in the computation's process tree, so a reused
	 * kernel would read the collection of the computation it was compiled for.</p>
	 *
	 * @return the signature, or {@code null} if kernels reading this ordering must not be reused
	 */
	@Override
	default String signature() {
		return null;
	}

	/**
	 * Maps a concrete integer logical index to its physical position.
	 *
	 * @param idx the logical traversal index
	 * @return the physical position
	 * @throws java.util.NoSuchElementException if the index cannot be evaluated at compile time
	 */
	default int indexOf(int idx) {
		return indexOf(new IntegerConstant(idx)).intValue().orElseThrow();
	}

	/**
	 * Returns the number of physical elements this ordering addresses, or empty if unbounded.
	 * This is the length of the backing memory the ordering reads from: every non-negative
	 * position returned by {@link #indexOf(Expression)} is less than it. It is used to size
	 * and bound-check memory, and is not the number of logical indices the ordering maps.
	 *
	 * @return the optional physical element count
	 */
	default OptionalInt getLength() {
		return OptionalInt.empty();
	}

	/**
	 * Returns the number of logical indices this ordering maps to a position, or empty if every
	 * non-negative index is mapped. An ordering that looks each index up in a table with one
	 * entry per index maps only as many indices as the table has entries: an index beyond them
	 * has no position, and reading it would read past the table. This is unrelated to the
	 * {@link #getLength() length}, which is the extent of the positions, not the number of
	 * indices, so data read through this ordering must have no more elements than this.
	 *
	 * @return the number of logical indices mapped, or empty if there is no limit
	 */
	default OptionalInt getMappedIndexCount() {
		return OptionalInt.empty();
	}

	/**
	 * Returns the number of leading logical indices this ordering maps to a position below
	 * {@code positions}, or empty if every non-negative index is mapped to one. Index {@code i} is
	 * counted only when every index before it is counted too, and an index whose position is
	 * negative (an absent element) counts, since its position is never looked up. This is how a
	 * {@link #compose(TraversalOrdering) composition} learns how many of its indices the second
	 * ordering can map: only those whose first position is one of the second ordering's
	 * {@link #getMappedIndexCount() mapped indices}.
	 *
	 * <p>The default knows the positions only through the {@link #getLength() length}. When the
	 * length is at most {@code positions}, every mapped index has a position below it and this is
	 * the {@link #getMappedIndexCount() mapped index count}; otherwise no index is known to have
	 * one, and the result is zero. An ordering that can find its positions refines this.</p>
	 *
	 * @param positions the number of positions, from zero, that a position must be below
	 * @return the number of leading indices mapped below {@code positions}, or empty if unlimited
	 */
	default OptionalInt getMappedIndexCountBelow(int positions) {
		OptionalInt length = getLength();
		return length.isPresent() && length.getAsInt() <= positions ? getMappedIndexCount() : OptionalInt.of(0);
	}

	/**
	 * Returns an enumeration of the members of this ordering in segments of the given number of
	 * consecutive logical indices, if this ordering stores the members of each such segment
	 * contiguously and can locate them directly. A computation that needs only the members of
	 * each segment (for example, a reduction of each row of a sparse matrix, whose segment length
	 * is its number of columns) uses it to visit each member once, instead of reading every
	 * logical index through {@link #indexOf(Expression)}; when it is empty, reading through
	 * {@link #indexOf(Expression)} remains correct.
	 *
	 * <p>The default returns empty.</p>
	 *
	 * @param segmentLength the number of consecutive logical indices in each segment
	 * @return the enumeration, or empty if this ordering cannot enumerate segments of that length
	 */
	default Optional<OrderingSegments> segments(int segmentLength) {
		return Optional.empty();
	}

	/**
	 * Returns an ordering that reads the {@code (cols, rows)} transpose of the {@code (rows, cols)}
	 * matrix this ordering describes from the same physical positions, if this ordering can
	 * describe the transpose structurally. A collection whose shape carries this ordering is then
	 * transposed without moving any of its elements: the transpose is its memory read through the
	 * returned ordering, and a computation that needs only the members of each row of the
	 * transpose finds them through the {@link #segments(int) segments} of the returned ordering
	 * rather than by reading every logical element.
	 *
	 * <p>The default returns empty, in which case a transpose reads every logical element through
	 * {@link #indexOf(Expression)}, which remains correct.</p>
	 *
	 * @param rows the number of rows of the matrix this ordering describes
	 * @param cols the number of columns of the matrix this ordering describes
	 * @return the ordering of the transpose, or empty if this ordering cannot describe it
	 */
	default Optional<TraversalOrdering> transpose(int rows, int cols) {
		return Optional.empty();
	}

	/**
	 * Returns an ordering that maps the physical position of each member of this ordering to the
	 * {@link #segments(int) segment} it belongs to: its {@link #indexOf(Expression)} of a position
	 * is the segment of the member stored there. A computation with one result per stored member,
	 * such as the gradient of a product with respect to the stored entries of a sparse matrix,
	 * reads the segment (the row) of each member through it. The ordering is bound to the
	 * arguments of a kernel independently of this one.
	 *
	 * <p>The default returns empty.</p>
	 *
	 * @param segmentLength the number of consecutive logical indices in each segment
	 * @return the ordering of the segment of each member, or empty if this ordering cannot form it
	 */
	default Optional<TraversalOrdering> memberSegments(int segmentLength) {
		return Optional.empty();
	}

	/**
	 * Returns a composed ordering that first applies this ordering, then the given ordering.
	 *
	 * <p>If {@code other} is {@code null}, returns {@code this} unchanged.</p>
	 *
	 * @param other the ordering to apply after this one, or {@code null}
	 * @return the composed ordering
	 */
	default TraversalOrdering compose(TraversalOrdering other) {
		if (other == null) {
			return this;
		} else {
			return new DelegatedTraversalOrdering(this, other);
		}
	}

	/**
	 * Returns the ordering of the elements of this ordering from logical index {@code offset}
	 * on: index {@code i} of the result is mapped as this ordering maps {@code offset + i}. This
	 * is the ordering of a view that starts {@code offset} elements into data laid out by this
	 * ordering, and it addresses the same memory, so it has the same
	 * {@link #getLength() length}.
	 *
	 * <p>The shift is only ever applied before an ordering that describes memory. A shift on its
	 * own would address memory beyond the logical elements it maps, which no length could
	 * describe, so it is never available as a layout by itself.</p>
	 *
	 * @param offset the logical index at which the result starts
	 * @return this ordering if {@code offset} is zero, otherwise the shifted ordering
	 * @throws IllegalArgumentException if {@code offset} is negative
	 */
	default TraversalOrdering from(int offset) {
		return offset == 0 ? this : DefaultTraversalOrdering.shift(offset).compose(this);
	}
}
