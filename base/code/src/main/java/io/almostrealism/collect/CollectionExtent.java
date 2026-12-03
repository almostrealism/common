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

import io.almostrealism.code.Precision;
import io.almostrealism.relation.Countable;

import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;

/**
 * The extent of a multidimensional collection: the length of each dimension of its output
 * space, and the traversal axis that divides those dimensions into a {@link #getCountLong()
 * count} of items, each of a {@link #getSizeLong() size}.
 *
 * <p>An extent says nothing about where the elements of the collection come from. How a
 * position in the output space maps onto an index of the sequence of elements being traversed
 * (the permutation of the axes, the rate of traversal along each, and any
 * {@link TraversalOrdering}) is described by the subclass {@link TraversalPolicy}. Everything
 * that depends only on the lengths of the output dimensions, such as sizes, counts and
 * broadcast compatibility, is answered here.</p>
 *
 * @author  Michael Murray
 * @see TraversalPolicy
 */
public abstract class CollectionExtent implements Countable {
	/** Maximum allowed total element count, bounded by FP64 byte capacity. */
	public static long MAX_SIZE = Long.MAX_VALUE / Precision.FP64.bytes();

	/**
	 * Dimensions of the output space.
	 */
	protected final long dims[];

	/**
	 * Axis used to determine the {@link #getCountLong() count} and
	 * {@link #getSizeLong() size} of the collection when perform
	 * traversal operations in parallel.
	 */
	protected int traversalAxis;

	/** Whether the count of this extent is fixed; see {@link #isFixedCount()}. */
	protected final boolean fixed;

	/**
	 * Creates an extent with the given output dimensions, validating that their total size is
	 * positive and representable.
	 *
	 * @param tolerateZero  {@code true} to allow zero-valued dimensions
	 * @param tolerateLarge {@code true} to allow sizes that exceed {@link #MAX_SIZE}
	 * @param fixed         {@code true} for a fixed-count extent
	 * @param dims          the output-space dimensions
	 * @throws IllegalArgumentException if the total size is negative, too large, or zero when
	 *                                  zero is not tolerated
	 */
	protected CollectionExtent(boolean tolerateZero, boolean tolerateLarge, boolean fixed, long... dims) {
		this.dims = dims;
		this.fixed = fixed;

		if (dims.length > 0) {
			long total = dims[0];

			for (int i = 1; i < dims.length; i++) {
				total *= dims[i];

				if (total < 0 ||
						(!tolerateLarge && total > MAX_SIZE) ||
						(!tolerateZero && total == 0)) {
					throw new IllegalArgumentException();
				}
			}
		} else if (!tolerateZero) {
			throw new IllegalArgumentException();
		}
	}

	/**
	 * The length of the collection along the specified axis
	 * of the output space.
	 */
	public int length(int axis) {
		return Math.toIntExact(lengthLong(axis));
	}

	/**
	 * The length of the collection along the specified axis
	 * of the output space.
	 */
	public long lengthLong(int axis) {
		return dims[axis];
	}

	/**
	 * Returns the total number of elements from the given depth to the end of the output space.
	 *
	 * @param depth the starting dimension depth (0 = from the beginning)
	 * @return the element count from that depth
	 */
	public int size(int depth) {
		return Math.toIntExact(sizeLong(depth));
	}

	/**
	 * Returns the total number of output elements from the given depth as a {@code long}.
	 *
	 * @param depth the starting dimension depth
	 * @return the output element count from that depth
	 */
	public long sizeLong(int depth) {
		return sizeLong(depth, this::lengthLong);
	}

	/**
	 * Recursively computes the total element count from the given depth, taking the length of
	 * each axis from the given function. A dimension of length zero makes the count zero.
	 *
	 * @param depth  the starting dimension depth
	 * @param length the length of each axis, such as {@link #lengthLong(int)} for the output space
	 * @return the element count from that depth
	 */
	protected long sizeLong(int depth, IntToLongFunction length) {
		if (dims.length == 0) {
			return 0;
		} else if (depth == dims.length) {
			return 1;
		} else if (depth > dims.length) {
			throw new IllegalArgumentException("Depth is greater than the number of dimensions");
		} else if (dims[depth] == 0) {
			return 0;
		} else {
			long s = sizeLong(depth + 1, length);
			if (s < 0) {
				throw new UnsupportedOperationException();
			}

			long d = length.applyAsLong(depth);
			if (d <= 0) {
				throw new UnsupportedOperationException();
			}

			return s * d;
		}
	}

	/**
	 * Return the raw dimensions of the output space.
	 */
	public int[] extent() {
		int[] ext = new int[dims.length];
		for (int i = 0; i < dims.length; i++) {
			ext[i] = length(i);
		}
		return ext;
	}

	/**
	 * Return the raw dimensions of the output space.
	 */
	public long[] extentLong() {
		long[] ext = new long[dims.length];
		for (int i = 0; i < dims.length; i++) {
			ext[i] = lengthLong(i);
		}
		return ext;
	}

	/**
	 * Returns {@code true} if this extent has a fixed count,
	 * {@code false} if it has a variable count that may not be known until
	 * it is used in computation.
	 */
	@Override
	public boolean isFixedCount() { return fixed; }

	/**
	 * Returns the traversal axis index, which determines the boundary between the count
	 * and size dimensions.
	 *
	 * @return the traversal axis
	 */
	public int getTraversalAxis() { return traversalAxis; }

	/**
	 * Returns the size (number of elements per collection item) as an {@code int}.
	 *
	 * @return the size from the traversal axis onward
	 * @throws IllegalArgumentException if the traversal axis exceeds the number of dimensions
	 */
	public int getSize() {
		return Math.toIntExact(getSizeLong());
	}

	/**
	 * Returns the size (number of elements per collection item) as a {@code long}.
	 *
	 * @return the size from the traversal axis onward
	 * @throws IllegalArgumentException if the traversal axis exceeds the number of dimensions
	 */
	public long getSizeLong() {
		requireTraversalAxis();
		return sizeLong(traversalAxis);
	}

	/**
	 * Validates that the traversal axis is within the dimensions of this extent, as computing a
	 * size from it requires.
	 *
	 * @throws IllegalArgumentException if the traversal axis exceeds the number of dimensions
	 */
	protected void requireTraversalAxis() {
		if (traversalAxis > dims.length) {
			throw new IllegalArgumentException("Traversal axis is greater than the number of dimensions");
		}
	}

	/** Returns the total number of output elements across all dimensions. */
	public int getTotalSize() { return size(0); }

	/** Returns the total number of output elements across all dimensions as a {@code long}. */
	public long getTotalSizeLong() { return sizeLong(0); }

	@Override
	public long getCountLong() {
		if (getSizeLong() == 0) {
			throw new UnsupportedOperationException();
		}

		return getTotalSizeLong() / getSizeLong();
	}

	/** Returns the number of dimensions in this extent. */
	public int getDimensions() { return dims.length; }

	/**
	 * Returns the axes at which this extent and the given extent have different lengths.
	 *
	 * @param p the extent to compare against
	 * @return an array of axis indices where the lengths differ
	 * @throws IllegalArgumentException if the number of dimensions differs
	 */
	public int[] differingAxes(CollectionExtent p) {
		if (p.getDimensions() != getDimensions()) {
			throw new IllegalArgumentException();
		}

		return IntStream.range(0, getDimensions())
				.filter(i -> lengthLong(i) != p.lengthLong(i))
				.toArray();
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
	public int compatibleAxis(CollectionExtent target, boolean requireIdenticalTotalSize) {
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
	public boolean isBroadcastCompatible(CollectionExtent other) {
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
	public boolean broadcastsInto(CollectionExtent target) {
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
	public boolean broadcastsInto(CollectionExtent target, int offset) {
		if (offset < 0 || offset + getDimensions() > target.getDimensions()) return false;

		for (int i = 0; i < getDimensions(); i++) {
			long a = lengthLong(i);
			if (a != 1 && a != target.lengthLong(i + offset)) return false;
		}

		return true;
	}

	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder();
		sb.append("(");
		for (int i = 0; i < dims.length; i++) {
			sb.append(lengthLong(i));
			if (i < dims.length - 1) sb.append(", ");
		}
		sb.append(")");
		return sb.toString();
	}
}
