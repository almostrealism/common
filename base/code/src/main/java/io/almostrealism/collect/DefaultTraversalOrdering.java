/*
 * Copyright 2026 Michael Murray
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

import io.almostrealism.expression.Expression;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * A {@link TraversalOrdering} that maps every index to itself, optionally shifted by a constant
 * number of positions: {@link #indexOf(Expression)} returns {@code idx + offset}.
 *
 * <p>With no offset this is the identity ordering. A shift, which only
 * {@link TraversalOrdering#from(int)} creates, describes the elements of a sequence from
 * {@code offset} on, which is how the start of a view into the
 * logical elements of an ordered collection is part of the view's single ordering: composing the
 * shift with the collection's ordering maps each element of the view to its position in memory.</p>
 *
 * <p>The identity optionally records a fixed element count. When a length is provided, callers
 * can query it via {@link #getLength()}; otherwise the length is reported as empty
 * (unbounded).</p>
 */
public class DefaultTraversalOrdering implements TraversalOrdering {
	/** The number of positions every index is shifted by. */
	private final int offset;

	/** The optional fixed element count for this ordering. */
	private final OptionalInt length;

	/** Creates an unbounded identity ordering with no fixed element count. */
	public DefaultTraversalOrdering() {
		this(0, OptionalInt.empty());
	}

	/**
	 * Creates an identity ordering with the given fixed element count.
	 *
	 * @param length the number of elements in this ordering
	 */
	public DefaultTraversalOrdering(int length) {
		this(0, OptionalInt.of(length));
	}

	/**
	 * Creates an ordering that shifts every index by the given offset.
	 *
	 * @param offset the number of positions every index is shifted by
	 * @param length the number of physical elements addressed, or empty if unbounded
	 */
	private DefaultTraversalOrdering(int offset, OptionalInt length) {
		this.offset = offset;
		this.length = length;
	}

	/**
	 * Returns the unbounded ordering that maps index {@code i} to position {@code offset + i}.
	 * It is only created to be composed before another ordering, by
	 * {@link TraversalOrdering#from(int)}, since on its own it addresses memory beyond its
	 * logical elements and has no length that could bound that memory.
	 *
	 * @param offset the number of positions every index is shifted by
	 * @return the shift
	 * @throws IllegalArgumentException if {@code offset} is negative
	 */
	static DefaultTraversalOrdering shift(int offset) {
		if (offset < 0) {
			throw new IllegalArgumentException("A shift must not be negative: " + offset);
		}

		return new DefaultTraversalOrdering(offset, OptionalInt.empty());
	}

	/**
	 * Returns the number of positions every index is shifted by.
	 *
	 * @return the offset, which is zero for the identity ordering
	 */
	public int getOffset() {
		return offset;
	}

	/** {@inheritDoc} Returns {@code idx + offset}, which is {@code idx} for the identity. */
	@Override
	public Expression<Integer> indexOf(Expression<Integer> idx) {
		return offset == 0 ? idx : (Expression<Integer>) idx.add(offset);
	}

	/** {@inheritDoc} */
	@Override
	public OptionalInt getLength() {
		return length;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>With a fixed length, index {@code i} is at position {@code offset + i} and every position
	 * is less than the length, so the ordering is defined over the indices below
	 * {@code length - offset}; any later index would be read from beyond the memory it addresses.
	 * Without a length the mapping is defined over every index.</p>
	 */
	@Override
	public OptionalInt getIndexCount() {
		return length.isPresent() ? OptionalInt.of(Math.max(0, length.getAsInt() - offset)) : length;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Index {@code i} is at position {@code offset + i}, so the indices below
	 * {@code positions - offset} are the ones counted. A fixed length also bounds the positions,
	 * since no position of this ordering reaches it.</p>
	 */
	@Override
	public OptionalInt getIndexCountWithin(int positions) {
		int limit = length.isPresent() ? Math.min(positions, length.getAsInt()) : positions;
		return OptionalInt.of(Math.max(0, limit - offset));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The mapping is a closed-form function of the index determined by the offset, so the
	 * offset identifies it. A fixed length is included because it decides the length of the
	 * memory a collection read through this ordering has.</p>
	 */
	@Override
	public String signature() {
		return length.isPresent() ? "shift:" + offset + "/" + length.getAsInt() : "shift:" + offset;
	}

	/**
	 * Returns {@code true} if the other object is a {@link DefaultTraversalOrdering} with the same
	 * offset and the same optional length, so that two such orderings created separately for the
	 * same layout are equal.
	 *
	 * @param obj the object to compare with
	 * @return {@code true} if both orderings shift by the same offset over the same length
	 */
	@Override
	public boolean equals(Object obj) {
		if (obj == this) return true;
		if (obj == null || obj.getClass() != getClass()) return false;

		DefaultTraversalOrdering other = (DefaultTraversalOrdering) obj;
		return offset == other.offset && length.equals(other.length);
	}

	/** {@inheritDoc} Consistent with {@link #equals(Object)}. */
	@Override
	public int hashCode() {
		return Objects.hash(offset, length);
	}
}
