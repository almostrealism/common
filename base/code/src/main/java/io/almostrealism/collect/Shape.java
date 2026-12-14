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
import io.almostrealism.relation.Delegated;
import org.almostrealism.io.Describable;

import java.util.stream.IntStream;

/**
 * Represents an object that has a defined multi-dimensional shape defined by a
 * {@link TraversalPolicy}. This interface provides methods for reshaping, flattening,
 * and traversing collections along different axes.
 *
 * <p>{@code Shape} extends {@link Traversable} to support axis-based traversal,
 * {@link IndexSet} for index containment checking, and {@link Describable} for
 * human-readable descriptions.</p>
 *
 * <p>Common operations include:</p>
 * <ul>
 *   <li>{@link #reshape(int...)} - Change dimensions while preserving total element count</li>
 *   <li>{@link #flatten()} - Convert to a single dimension</li>
 *   <li>{@link #traverse(int)} - Change the traversal axis for iteration</li>
 *   <li>{@link #each()} - Traverse each individual element</li>
 * </ul>
 *
 * @param <T> the type returned by shape transformation operations
 *
 * @see TraversalPolicy
 * @see Traversable
 * @see Collection
 */
public interface Shape<T> extends Traversable<T>, IndexSet, Describable {

	/**
	 * Returns the {@link TraversalPolicy} that defines the multi-dimensional shape
	 * and traversal behavior of this object.
	 *
	 * @return the shape policy for this object
	 */
	TraversalPolicy getShape();

	/**
	 * Returns the {@code value} as a {@link Shape}, rejecting any value that an
	 * operation cannot be performed on because it is not a {@link Shape}.
	 *
	 * @param operation the name of the operation, used in the error message
	 * @param value     the input the operation requires to be a {@link Shape}
	 * @param <T>       the declared type of {@code value}
	 * @return {@code value} as a {@link Shape}
	 * @throws IllegalArgumentException if {@code value} does not implement {@link Shape}
	 */
	static <T> Shape<?> asShape(String operation, T value) {
		if (!(value instanceof Shape))
			throw new IllegalArgumentException(operation + " cannot be performed without a TraversalPolicy");

		return (Shape<?>) value;
	}

	/**
	 * Returns the {@link Shape} that describes a value, or null if it declares none: the value
	 * itself if it implements {@link Shape}, otherwise the {@link Delegated#getDelegate() delegate}
	 * of a {@link Delegated} value if that implements {@link Shape}. This is the rule by which a
	 * producer is given a collection variable whose reads honour its shape and ordering, so an
	 * operation that must read an input by value can use it to reject an unshaped input when it is
	 * constructed.
	 *
	 * @param value the value whose shape is wanted
	 * @param <T>   the declared type of {@code value}
	 * @return the shape describing {@code value}, or null if it declares none
	 */
	static <T> Shape<?> shapeOf(T value) {
		Object shaped = value instanceof Delegated && !(value instanceof Shape)
				? ((Delegated<?>) value).getDelegate() : value;
		return shaped instanceof Shape ? (Shape<?>) shaped : null;
	}

	/**
	 * Returns the {@link TraversalPolicy} of a value that an operation cannot
	 * be performed without, rejecting any value that is not a {@link Shape}.
	 *
	 * @param operation the name of the operation, used in the error message
	 * @param value     the input whose shape the operation requires
	 * @param <T>       the declared type of {@code value}
	 * @return the shape of {@code value}
	 * @throws IllegalArgumentException if {@code value} does not implement {@link Shape}
	 * @see #asShape(String, Object)
	 */
	static <T> TraversalPolicy requireShape(String operation, T value) {
		return asShape(operation, value).getShape();
	}

	/**
	 * Requires that a value has the given {@link TraversalPolicy shape}, returning the value so the
	 * validated input can be used inline. The dimensions, order and rates must match; the traversal
	 * axis is ignored, so a value traversed along a different axis still satisfies the requirement as
	 * long as its dimensions agree. A null or mis-shaped value is rejected here with a clear message
	 * rather than failing further on.
	 *
	 * @param operation the name of the operation, used in the error message
	 * @param value     the input the operation requires to have a particular shape
	 * @param shape     the shape {@code value} is required to have
	 * @param <T>       the declared type of {@code value}
	 * @return {@code value}
	 * @throws IllegalArgumentException if {@code value} is not a {@link Shape}, or its shape does not
	 *                                  match {@code shape}
	 * @see #requireShape(String, Object)
	 */
	static <T> T requireShape(String operation, T value, TraversalPolicy shape) {
		TraversalPolicy actual = requireShape(operation, value);
		if (!shape.equalsIgnoreAxis(actual)) {
			throw new IllegalArgumentException(operation + " must have shape " + shape + ", got " + actual);
		}

		return value;
	}

	/**
	 * Reshapes this object to the specified dimensions. The total number of elements
	 * must remain the same. A dimension value of -1 indicates that dimension should
	 * be inferred from the total size and other dimensions.
	 *
	 * @param dims the new dimensions; at most one dimension may be -1 (inferred)
	 * @return a reshaped version of this object
	 * @throws IllegalArgumentException if a dimension is 0, or if more than one
	 *                                  dimension is negative (to be inferred)
	 */
	default T reshape(int... dims) {
		if (IntStream.range(0, dims.length).filter(i -> dims[i] == 0).findAny().isPresent())
			throw new IllegalArgumentException("Cannot reshape with a dimension of length 0");

		int inf[] = IntStream.range(0, dims.length).filter(i -> dims[i] < 0).toArray();
		if (inf.length > 1) throw new IllegalArgumentException("Only one dimension can be inferred");
		if (inf.length == 1) {
			TraversalPolicy shape = getShape();
			long tot = shape.getTotalSizeLong();
			int known = IntStream.of(dims).filter(i -> i >= 0).reduce(1, (a, b) -> a * b);
			return reshape(new TraversalPolicy(IntStream.range(0, dims.length)
					.mapToLong(i -> i == inf[0] ? tot / known : dims[i]).toArray()));
		}

		return reshape(new TraversalPolicy(dims));
	}

	/**
	 * Reshapes this object to match the specified {@link TraversalPolicy}.
	 *
	 * @param shape the new shape policy to apply
	 * @return a reshaped version of this object
	 */
	T reshape(TraversalPolicy shape);

	/**
	 * Flattens this object to a single dimension containing all elements.
	 *
	 * @return a flattened version of this object with shape [totalSize]
	 */
	default T flatten() {
		return reshape(getShape().getTotalSize());
	}

	/**
	 * Traverses each individual element. Equivalent to {@link #traverseEach()}.
	 *
	 * @return this object configured to traverse each element
	 */
	default T each() {
		return traverseEach();
	}

	/**
	 * Configures traversal to process all elements along axis 0.
	 *
	 * @return this object configured for traversal at axis 0
	 */
	default T traverseAll() {
		return traverse(0);
	}

	/**
	 * Configures traversal to process each individual element by setting
	 * the traversal axis to the total number of dimensions.
	 *
	 * @return this object configured for element-wise traversal
	 */
	default T traverseEach() {
		return traverse(getShape().getDimensions());
	}

	/**
	 * Consolidates traversal by moving to the previous axis (current axis - 1).
	 *
	 * @return this object with traversal consolidated to a lower axis
	 */
	default T consolidate() { return traverse(getShape().getTraversalAxis() - 1); }

	/**
	 * Advances traversal to the next axis (current axis + 1).
	 *
	 * @return this object with traversal advanced to a higher axis
	 */
	default T traverse() { return traverse(getShape().getTraversalAxis() + 1); }

	/**
	 * Checks whether the given index is contained within the valid index range
	 * for this shape's ordering.
	 *
	 * <p>When the shape carries a {@link TraversalOrdering}, membership is the ordering's:
	 * an index is a member when it has a physical position. Otherwise every index within
	 * the total size of the shape is a member.</p>
	 *
	 * @param index the index expression to check
	 * @return a boolean expression that is true if the index is valid
	 */
	@Override
	default Expression<Boolean> containsIndex(Expression<Integer> index) {
		TraversalOrdering order = getShape().getOrder();
		if (order != null) return order.containsIndex(index);

		return index.greaterThanOrEqual(0).and(index.lessThan(getShape().getTotalSize()));
	}

	/**
	 * Returns the {@link TraversalOrdering} through which generated code reads the elements
	 * of this shape. The default is the ordering of {@link #getShape()}, which is correct for
	 * any ordering whose mapping is a closed-form function of the index. A shape whose ordering
	 * reads a collection obtains the kernel argument for that collection while its scope is
	 * prepared, and returns the {@link TraversalOrdering#bind bound} ordering here until its
	 * arguments are reset.
	 *
	 * @return the ordering applied to reads of the elements, or {@code null} if none
	 */
	default TraversalOrdering getOrdering() { return getShape().getOrder(); }

	/**
	 * Returns the {@link TraversalOrdering} through which generated code reads the elements of
	 * this shape when they are visited in the given order rather than through this shape's own
	 * ordering, as a reshape with an ordering of its own or the transpose of a sparse matrix
	 * visits them. The order addresses the elements where this shape stores them. The default
	 * stores them in order, so the given order alone describes the reads; a shape whose elements
	 * are themselves stored through an ordering (a view of an ordered collection, or a producer
	 * that delivers one) composes that storage after the given order.
	 *
	 * <p>The result is not bound to the arguments of any kernel; a caller that compiles it binds
	 * it as it binds any other ordering.</p>
	 *
	 * @param order the order in which the elements are visited, which must not be null
	 * @return the ordering that maps each visited element to where it is read
	 */
	default TraversalOrdering getOrdering(TraversalOrdering order) { return order; }

	/**
	 * Returns the {@link TraversalOrdering} through which generated code reads the elements of
	 * this shape when a consumer visits them in the given order, an order the consumer recorded
	 * earlier (for example, when it was built) rather than one it reads off this shape now:
	 * <ul>
	 *   <li>a shape with no ordering of its own stores its elements in order, so the given order
	 *       alone describes the reads;</li>
	 *   <li>when the order is this shape's own, the reads are {@link #getOrdering() this shape's
	 *       ordering}, including any binding of it to the kernel being compiled;</li>
	 *   <li>any other order is read {@link #getOrdering(TraversalOrdering) as this shape reads
	 *       it}.</li>
	 * </ul>
	 *
	 * @param order the order in which the elements are visited, which must not be null
	 * @return the ordering that maps each visited element to where it is read
	 */
	default TraversalOrdering readOrdering(TraversalOrdering order) {
		TraversalOrdering own = getShape().getOrder();
		if (own == null) return order;
		if (own == order) return getOrdering();
		return getOrdering(order);
	}

	/**
	 * Returns a detailed string description of this object's shape.
	 *
	 * @return a string representation of the shape details
	 */
	@Override
	default String describe() {
		return getShape().toStringDetail();
	}
}
