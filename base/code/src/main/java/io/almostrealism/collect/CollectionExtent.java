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

import java.util.Arrays;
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
 * that depends only on the lengths of the output dimensions, such as sizes and counts, is
 * answered here; how one shape relates to another is described by {@link ShapeRelations}.</p>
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
	 * non-negative, representable, and positive unless zero is tolerated.
	 *
	 * <p>The first dimension and then each running product of the dimensions is validated: the
	 * first dimension is checked on its own, and then each running product is checked in turn, so
	 * a one-dimensional extent is held to the same rules as any other. The running product is
	 * accumulated with {@link Math#multiplyExact(long, long)}, so a total that cannot be
	 * represented as a {@code long} is always rejected, even when {@code tolerateLarge} is set;
	 * {@code tolerateLarge} relaxes only the {@link #MAX_SIZE} ceiling.</p>
	 *
	 * <p>A zero dimension accepted under {@code tolerateZero} makes every later product zero, which
	 * would hide a negative or oversized dimension after it, so each later dimension is also
	 * {@link #requireValidDimension(boolean, int) validated on its own}. A negative dimension is
	 * therefore rejected whatever the flags say.</p>
	 *
	 * @param tolerateZero  {@code true} to allow zero-valued dimensions
	 * @param tolerateLarge {@code true} to allow sizes that exceed {@link #MAX_SIZE}
	 * @param fixed         {@code true} for a fixed-count extent
	 * @param dims          the output-space dimensions
	 * @throws IllegalArgumentException if any dimension is negative, or above {@link #MAX_SIZE}
	 *                                  when large sizes are not tolerated; if the first dimension
	 *                                  or any running product of the
	 *                                  dimensions is negative, zero when zero is not tolerated,
	 *                                  above {@link #MAX_SIZE} when large sizes are not tolerated,
	 *                                  or overflows a {@code long}; or if there are no dimensions
	 *                                  and zero is not tolerated
	 */
	protected CollectionExtent(boolean tolerateZero, boolean tolerateLarge, boolean fixed, long... dims) {
		this.dims = dims;
		this.fixed = fixed;

		if (dims.length > 0) {
			long total = requireValidTotal(tolerateZero, tolerateLarge, dims[0]);

			for (int i = 1; i < dims.length; i++) {
				try {
					total = Math.multiplyExact(total, dims[i]);
				} catch (ArithmeticException e) {
					throw new IllegalArgumentException(
							"Total size of " + Arrays.toString(dims) + " overflows a 64-bit element count", e);
				}

				requireValidTotal(tolerateZero, tolerateLarge, total);
				requireValidDimension(tolerateLarge, i);
			}
		} else if (!tolerateZero) {
			throw new IllegalArgumentException("A shape must have at least one dimension");
		}
	}

	/**
	 * Validates a size computed from the {@link #dims dimensions} of this extent: either the first
	 * dimension alone or a running product of the dimensions. The shape is rendered with
	 * {@link Arrays#toString(long[])} rather than the overridable {@link #toString()}, because this
	 * runs from the constructor before any subclass state is assigned.
	 *
	 * @param tolerateZero  {@code true} to allow a size of zero
	 * @param tolerateLarge {@code true} to allow a size above {@link #MAX_SIZE}
	 * @param total         the size to validate
	 * @return {@code total}, when it is valid
	 * @throws IllegalArgumentException if {@code total} is negative, zero when zero is not
	 *                                  tolerated, or above {@link #MAX_SIZE} when large sizes
	 *                                  are not tolerated
	 */
	private long requireValidTotal(boolean tolerateZero, boolean tolerateLarge, long total) {
		if (total < 0) {
			throw new IllegalArgumentException(
					"Shape " + Arrays.toString(dims) + " has a negative size: " + total);
		} else if (!tolerateZero && total == 0) {
			throw new IllegalArgumentException(
					"Shape " + Arrays.toString(dims) + " has size zero and zero is not permitted");
		} else if (!tolerateLarge && total > MAX_SIZE) {
			throw new IllegalArgumentException("Shape " + Arrays.toString(dims)
					+ " has a size of at least " + total + ", above the maximum of " + MAX_SIZE);
		}

		return total;
	}

	/**
	 * Validates one {@link #dims dimension} of this extent on its own, which the running product
	 * cannot do once a tolerated zero has made it zero.
	 *
	 * @param tolerateLarge {@code true} to allow a dimension above {@link #MAX_SIZE}
	 * @param axis          the axis of the dimension to validate
	 * @throws IllegalArgumentException if the dimension is negative, or above {@link #MAX_SIZE}
	 *                                  when large sizes are not tolerated
	 */
	private void requireValidDimension(boolean tolerateLarge, int axis) {
		if (dims[axis] < 0) {
			throw new IllegalArgumentException("Shape " + Arrays.toString(dims)
					+ " has a negative dimension " + dims[axis] + " at axis " + axis);
		} else if (!tolerateLarge && dims[axis] > MAX_SIZE) {
			throw new IllegalArgumentException("Shape " + Arrays.toString(dims) + " has a dimension "
					+ dims[axis] + " at axis " + axis + ", above the maximum of " + MAX_SIZE);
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
