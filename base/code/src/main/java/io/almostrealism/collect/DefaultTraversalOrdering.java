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

import io.almostrealism.expression.Expression;

import java.util.OptionalInt;

/**
 * A {@link TraversalOrdering} that maps every index to itself, optionally shifted by a
 * constant number of positions: {@link #indexOf(Expression)} returns {@code idx + offset}.
 *
 * <p>With no offset this is the identity ordering. With an offset it describes a contiguous
 * run of elements that starts {@code offset} positions into another sequence, which is how
 * the start of a view into the logical elements of an ordered collection is expressed: the
 * view's elements are the collection's elements from {@code offset} on, so composing this
 * ordering with the collection's ordering maps each element of the view to its position in
 * memory.</p>
 *
 * <p>Optionally records a fixed element count. When a length is provided, callers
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
	 * @param length the number of logical indices this ordering maps, or empty if unbounded;
	 *               the positions they map to extend to {@code offset + length}
	 * @throws IllegalArgumentException if the offset or the length is negative
	 */
	public DefaultTraversalOrdering(int offset, OptionalInt length) {
		if (offset < 0) {
			throw new IllegalArgumentException("Offset must not be negative: " + offset);
		} else if (length.isPresent() && length.getAsInt() < 0) {
			throw new IllegalArgumentException("Length must not be negative: " + length.getAsInt());
		}

		this.offset = offset;
		this.length = length;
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

	/**
	 * {@inheritDoc}
	 *
	 * <p>Every non-negative index has a position, so membership is {@code idx >= 0}.</p>
	 */
	@Override
	public Expression<Boolean> containsIndex(Expression<Integer> index) {
		return index.greaterThanOrEqual(0);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The last of the {@code length} indices is mapped to {@code offset + length - 1}, so the
	 * extent of the positions this ordering addresses is {@code offset + length}.</p>
	 */
	@Override
	public OptionalInt getLength() {
		return length.isPresent() ? OptionalInt.of(Math.addExact(offset, length.getAsInt())) : length;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Every non-negative index has a position, with or without a fixed length, so the last of
	 * the {@code count} indices is mapped to {@code offset + count - 1} and the extent is
	 * {@code offset + count}. When {@code count} exceeds a fixed length, this is beyond the
	 * {@link #getLength() length}, which is how memory sized for that length is found to be too
	 * small for those indices.</p>
	 */
	@Override
	public long getExtent(long count) {
		return Math.addExact(offset, count);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The mapping is a closed-form function of the index determined by the offset. A fixed
	 * length also determines the {@link #getLength() extent} of the positions addressed, which
	 * decides the physical length of a collection read through this ordering, so the signature
	 * includes it as well: two orderings with the same offset but different lengths must not
	 * share a kernel compiled for the layout of the other.</p>
	 */
	@Override
	public String signature() {
		return length.isPresent() ? "shift:" + offset + "/" + length.getAsInt() : "shift:" + offset;
	}

	/**
	 * Returns {@code true} if the other object is a {@link DefaultTraversalOrdering} with the same
	 * offset and the same optional length, so that two such orderings that map every index to
	 * the same position are equal even when they were created separately.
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
		return 31 * offset + length.hashCode();
	}
}
