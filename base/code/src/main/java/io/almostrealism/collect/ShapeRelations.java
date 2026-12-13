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

/**
 * The relationships between a {@link TraversalPolicy shape} and another shape: whether a
 * collection of one can be broadcast against, reshaped into, or viewed through the other, and at
 * which axis their sizes align. These questions compare two shapes rather than describe one, so
 * they are kept apart from the structure of a shape itself, which {@link TraversalPolicy} owns
 * and implements this interface over. Every relation is expressed through the accessors declared
 * here, on both sides, so it holds between any two implementations of this interface.
 *
 * @see TraversalPolicy
 *
 * @author Michael Murray
 */
public interface ShapeRelations {
	/**
	 * Returns the number of dimensions of this shape.
	 *
	 * @return the number of axes
	 */
	int getDimensions();

	/**
	 * Returns the length of the given axis of the output space of this shape.
	 *
	 * @param axis the axis
	 * @return its length
	 */
	int length(int axis);

	/**
	 * Returns the length of the given axis of the output space of this shape.
	 *
	 * @param axis the axis
	 * @return its length
	 */
	long lengthLong(int axis);

	/**
	 * Returns the number of elements spanned by the axes of this shape from the given depth on.
	 *
	 * @param depth the first axis included
	 * @return the product of the lengths of the axes from {@code depth}
	 */
	long sizeLong(int depth);

	/**
	 * Returns the number of elements of each item along the traversal axis of this shape.
	 *
	 * @return the size of each item
	 */
	long getSizeLong();

	/**
	 * Returns the total number of elements of this shape.
	 *
	 * @return the total size
	 */
	long getTotalSizeLong();

	/**
	 * Returns the ordering through which a collection of this shape reads its memory.
	 *
	 * @return the ordering, or null if the memory is read in logical order
	 */
	TraversalOrdering getOrder();

	/**
	 * Returns whether a collection of the given shape, reading the memory of a collection of this
	 * shape directly through the ordering of the given shape, is another view of the same members
	 * rather than an ordering of the logical elements of this shape. That holds when both shapes
	 * carry an ordering and the ordering of the given shape is the ordering of this shape itself,
	 * or the {@link TraversalOrdering#transpose(int, int) transpose} of the matrix this shape
	 * describes carried by a shape of the transposed dimensions {@code (cols, rows)}; the ordering
	 * of the transpose decodes positions with those dimensions, so another shape of the same size
	 * carrying it does not read the members in the order it implies. A reshape into such a shape
	 * reads the memory directly through its ordering; a reshape into any other ordering must
	 * compose it with the ordering of this shape.
	 *
	 * <p>The relationship is recognised from both sides only when the transpose of the transpose
	 * is the original ordering itself, so an ordering that describes its transpose structurally
	 * must return itself as the transpose of that transpose.</p>
	 *
	 * @param other the shape of the new view
	 * @return true if the ordering of {@code other} reads the members the ordering of this shape reads
	 */
	default boolean readsSameMembers(ShapeRelations other) {
		TraversalOrdering otherOrder = other.getOrder();
		TraversalOrdering order = getOrder();
		if (order == null || otherOrder == null) return false;
		if (otherOrder == order) return true;
		if (getDimensions() != 2 || other.getDimensions() != 2) return false;
		if (other.lengthLong(0) != lengthLong(1) || other.lengthLong(1) != lengthLong(0)) return false;
		return order.transpose(length(0), length(1))
				.filter(t -> t == otherOrder).isPresent();
	}

	/**
	 * Returns the axis of this shape at which its size matches the size of {@code target},
	 * optionally requiring the total sizes to match as well.
	 *
	 * @param target                    the target shape whose size to match
	 * @param requireIdenticalTotalSize {@code true} to also require equal total sizes
	 * @return the compatible axis index, or {@code -1} if none is found
	 * @see TraversalAxisAlignment
	 */
	default int compatibleAxis(ShapeRelations target, boolean requireIdenticalTotalSize) {
		for (int i = 0; i < getDimensions() + 1; i++) {
			if (sizeLong(i) == target.getSizeLong() &&
					(!requireIdenticalTotalSize ||
							getTotalSizeLong() == target.getTotalSizeLong())) {
				return i;
			}
		}

		return -1;
	}

	/**
	 * Returns whether a collection of this shape can be combined element-wise with one of the
	 * given shape under trailing-axis broadcasting. Comparing the two shapes axis by axis from
	 * the trailing end, every pair of lengths must be equal or one of them must be 1: a length-1
	 * axis broadcasts along that axis, and a missing leading axis counts as length 1. A total
	 * size of 1 (a scalar) is therefore compatible with any shape.
	 *
	 * <p>There is no tiling of an operand along an axis that is not length 1, and no reading of a
	 * shorter operand modulo its own length; a pair that is not compatible by this rule is
	 * rejected when the computation is created.</p>
	 *
	 * @param other the shape to combine this one with
	 * @return {@code true} if the two shapes are trailing-axis broadcast compatible
	 */
	default boolean isBroadcastCompatible(ShapeRelations other) {
		int axes = Math.max(getDimensions(), other.getDimensions());
		for (int i = 1; i <= axes; i++) {
			long a = i <= getDimensions() ? lengthLong(getDimensions() - i) : 1;
			long b = i <= other.getDimensions() ? other.lengthLong(other.getDimensions() - i) : 1;
			if (a != b && a != 1 && b != 1) {
				return false;
			}
		}

		return true;
	}

	/**
	 * Returns whether a collection of this shape broadcasts <em>into</em> {@code target}: it has
	 * no more dimensions than {@code target}, and comparing from the trailing end every axis of
	 * this shape either equals the corresponding axis of {@code target} or has length 1. This is
	 * the directional form of {@link #isBroadcastCompatible} used when {@code target} is already
	 * known to be the broadcast result shape.
	 *
	 * @param target the broadcast result shape this shape is combined into
	 * @return {@code true} if this shape broadcasts into {@code target}
	 */
	default boolean broadcastsInto(ShapeRelations target) {
		return broadcastsInto(target, target.getDimensions() - getDimensions());
	}

	/**
	 * Returns whether a collection of this shape broadcasts into {@code target} with its first
	 * axis placed at axis {@code offset} of {@code target}: the shape fits within {@code target}
	 * from that axis, and each of its axes equals the corresponding axis of {@code target} or has
	 * length 1. The axes of {@code target} outside the placement are broadcast.
	 *
	 * @param target the broadcast result shape this shape is combined into
	 * @param offset the axis of {@code target} aligned with the first axis of this shape
	 * @return {@code true} if this shape broadcasts into {@code target} at {@code offset}
	 */
	default boolean broadcastsInto(ShapeRelations target, int offset) {
		if (offset < 0 || offset + getDimensions() > target.getDimensions()) return false;

		for (int i = 0; i < getDimensions(); i++) {
			long a = lengthLong(i);
			if (a != 1 && a != target.lengthLong(i + offset)) return false;
		}

		return true;
	}

	/**
	 * Validates that a collection of this shape can be reshaped to {@code shape}: a reshape
	 * preserves the number of elements, so both shapes must describe the same total size.
	 * Returns {@code shape} so the validated target can be used inline, mirroring
	 * {@link Shape#requireShape(String, Object)}.
	 *
	 * @param <S>   the type of the target shape
	 * @param shape the target shape of the reshape
	 * @return {@code shape}, when it has the same total size as this shape
	 * @throws IllegalArgumentException if the total sizes differ
	 */
	default <S extends ShapeRelations> S requireReshape(S shape) {
		if (getTotalSizeLong() != shape.getTotalSizeLong()) {
			throw new IllegalArgumentException("Cannot reshape " + this + " to " + shape +
					"; the total size differs (" + getTotalSizeLong() + " vs " +
					shape.getTotalSizeLong() + ")");
		}

		return shape;
	}
}
