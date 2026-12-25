/*
 * Copyright 2025 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.algebra;

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.IndexProjectionExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.Sum;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;

import java.util.function.IntFunction;

/**
 * Provides convenient factory methods for creating {@link Vector} computations and vector operations.
 *
 * <p>
 * {@link VectorFeatures} extends {@link ScalarFeatures} to provide specialized methods for working
 * with 3D vectors in the computation graph framework. This interface is designed to be mixed into
 * classes that need to create vector computations.
 * </p>
 *
 * <h2>Usage Examples</h2>
 * <pre>{@code
 * public class VectorComputation implements VectorFeatures {
 *     public Producer<PackedCollection> compute() {
 *         // Create constant vectors
 *         CollectionProducer v1 = vector(1.0, 0.0, 0.0);
 *         CollectionProducer v2 = value(new Vector(0, 1, 0));
 *
 *         // Vector operations
 *         CollectionProducer dot = dotProduct(v1, v2);
 *         CollectionProducer cross = crossProduct(v1, v2);
 *         CollectionProducer normalized = normalize(v1);
 *
 *         // Component extraction
 *         CollectionProducer x = x(v1);
 *         CollectionProducer y = y(v1);
 *         CollectionProducer z = z(v1);
 *
 *         // Dynamic vector from components
 *         return vector(x, y, z);
 *     }
 * }
 * }</pre>
 *
 * <h2>Vector Construction Patterns</h2>
 * <pre>{@code
 * // From explicit coordinates
 * CollectionProducer v1 = vector(1.0, 2.0, 3.0);
 *
 * // From array
 * double[] coords = {1, 2, 3};
 * CollectionProducer v2 = vector(coords);
 *
 * // From function
 * CollectionProducer v3 = vector(i -> i * 2.0);  // (0, 2, 4)
 *
 * // From existing Vector
 * Vector existing = new Vector(1, 2, 3);
 * CollectionProducer v4 = v(existing);
 *
 * // From component producers
 * CollectionProducer v5 = vector(scalar(1.0), scalar(2.0), scalar(3.0));
 *
 * // From vector bank at index
 * Producer<PackedCollection> bank = vectorBank(10);
 * CollectionProducer v6 = vector(bank, 5);  // 6th vector
 * }</pre>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author  Michael Murray
 * @see Vector
 * @see ScalarFeatures
 * @see CollectionProducer
 */
public interface VectorFeatures extends ScalarFeatures {
	/**
	 * Short form of {@link #value(Vector)}.
	 *
	 * @param value  the vector value
	 * @return a producer for the constant vector
	 */
	default CollectionProducer v(Vector value) { return value(value); }

	/**
	 * Produces a one-hot vector: {@code 1.0} at {@code position} and zero elsewhere.
	 *
	 * @param length   the length of the vector
	 * @param position the index to set
	 * @return a producer for the one-hot vector
	 */
	default CollectionProducer oneHot(int length, int position) {
		return oneHot(length, c(position));
	}

	/**
	 * Produces a one-hot vector whose set index is itself computed.
	 *
	 * @param length   the length of the vector
	 * @param position a producer for the index to set
	 * @return a producer for the one-hot vector
	 */
	default CollectionProducer oneHot(int length, Producer<PackedCollection> position) {
		return equals(integers(0, length), position, c(1.0), c(0.0));
	}

	/**
	 * Produces one one-hot row per position: row {@code r} is {@code 1.0} at index
	 * {@code positions[r]} and zero elsewhere. The positions and the class indices are broadcast
	 * against each other and compared, so the whole matrix is a single computation.
	 *
	 * @param length    the length of each row (the number of classes)
	 * @param positions a producer of the indices to set, one per row
	 * @return a producer of the one-hot rows, shape {@code (positions, length)}
	 */
	default CollectionProducer oneHotRows(int length, Producer<PackedCollection> positions) {
		int count = shape(positions).getTotalSize();
		TraversalPolicy grid = shape(1, count, length);
		return equals(broadcast(grid, 1, positions), broadcast(grid, 2, integers(0, length)),
				c(1.0), c(0.0)).reshape(shape(count, length));
	}

	/**
	 * Creates a {@link CollectionProducer} that produces a constant {@link Vector} value.
	 * This method creates a computation that returns the values from the provided {@link Vector},
	 * effectively creating a constant computation that always returns the same values.
	 *
	 * @param value  the {@link Vector} containing the constant values
	 * @return a {@link CollectionProducer} that evaluates to the specified {@link Vector}
	 */
	default CollectionProducer value(Vector value) {
		return DefaultTraversableExpressionComputation.fixed(value);
	}

	/**
	 * Creates a {@link CollectionProducer} for a constant vector from explicit coordinates.
	 *
	 * @param x  the x coordinate
	 * @param y  the y coordinate
	 * @param z  the z coordinate
	 * @return a producer for the constant vector (x, y, z)
	 */
	default CollectionProducer vector(double x, double y, double z) { return value(new Vector(x, y, z)); }

	/**
	 * Creates a {@link CollectionProducer} for a constant vector from an array of coordinates.
	 * The array must contain at least 3 elements.
	 *
	 * @param v  the coordinate array [x, y, z]
	 * @return a producer for the constant vector
	 * @throws ArrayIndexOutOfBoundsException if the array has fewer than 3 elements
	 */
	default CollectionProducer vector(double[] v) { return vector(v[0], v[1], v[2]); }

	/**
	 * Creates a {@link CollectionProducer} for a constant vector from a function.
	 * The function is called with indices 0, 1, 2 to produce the x, y, z coordinates.
	 *
	 * @param values  function mapping index to coordinate value
	 * @return a producer for the constant vector
	 */
	default CollectionProducer vector(IntFunction<Double> values) {
		return vector(values.apply(0), values.apply(1), values.apply(2));
	}

	/**
	 * Creates a {@link CollectionProducer} for a dynamic vector by concatenating three component producers.
	 * Each component producer should produce a single scalar value, or a batch of them with
	 * shape {@code (n, 1)}, in which case the result is the {@code (n, 3)} batch of vectors
	 * (see {@link #batchShape(io.almostrealism.collect.TraversalPolicy, Producer[])}).
	 *
	 * @param x  producer for the x coordinate
	 * @param y  producer for the y coordinate
	 * @param z  producer for the z coordinate
	 * @return a producer that combines the three components into a vector
	 */
	default CollectionProducer vector(
												Producer<PackedCollection> x,
												Producer<PackedCollection> y,
												Producer<PackedCollection> z) {
		return concat(batchShape(shape(3), x, y, z), x, y, z);
	}

	/**
	 * Returns the point {@code origin + a * u + b * v} of the plane through {@code origin}
	 * spanned by {@code u} and {@code v}. The vectors have shape {@code (3)}; the coefficients
	 * may be single scalars or batches of shape {@code (n, 1)}, giving a batch of points of
	 * shape {@code (n, 3)}. Each component is combined separately and assembled with
	 * {@link #vector(Producer, Producer, Producer)}, so the batch never has to be broadcast
	 * against a vector.
	 *
	 * @param origin  the origin of the plane
	 * @param u       the first spanning vector
	 * @param a       the coefficient of {@code u}
	 * @param v       the second spanning vector
	 * @param b       the coefficient of {@code v}
	 * @return a producer for the point, or the batch of points
	 */
	default CollectionProducer planePoint(Producer<PackedCollection> origin,
										  Producer<PackedCollection> u, Producer<PackedCollection> a,
										  Producer<PackedCollection> v, Producer<PackedCollection> b) {
		CollectionProducer[] components = new CollectionProducer[3];
		for (int i = 0; i < 3; i++) {
			components[i] = multiply(a, vectorComponent(u, i))
					.add(multiply(b, vectorComponent(v, i)))
					.add(vectorComponent(origin, i));
		}

		return vector(components[0], components[1], components[2]);
	}

	/**
	 * Creates a {@link CollectionProducer} that extracts a vector from a vector bank at the specified index.
	 * The vector is stored in the bank as 3 consecutive values starting at position (3 * index).
	 *
	 * @param bank  the packed collection containing multiple vectors
	 * @param index  the index of the vector to extract (0-based)
	 * @return a producer for the vector at the specified index
	 */
	default CollectionProducer vector(Producer<PackedCollection> bank, int index) {
		return c(shape(3), bank, c(3 * index, 3 * index + 1, 3 * index + 2));
	}

	/**
	 * Wraps an arbitrary {@link Producer} as a vector producer.
	 * This method projects the producer's values into a 3-element vector structure.
	 *
	 * @param value  the producer to wrap
	 * @return a vector producer wrapping the input producer
	 */
	default CollectionProducer vector(Producer<PackedCollection> value) {
		return new DefaultTraversableExpressionComputation(
				"vector", shape(3),
				args ->
						new IndexProjectionExpression(shape(3), i -> i, args[1]),
				value);
	}

	/**
	 * Creates a blank {@link Producer} for a {@link Vector}.
	 * This is typically used as a placeholder or output destination.
	 *
	 * @return a blank vector producer
	 */
	default Producer<PackedCollection> vector() { return Vector.blank(); }

	/**
	 * Extracts the x component (first element) from a vector producer, or from every vector
	 * of a batch, as described by {@link #vectorComponent(Producer, int)}.
	 *
	 * @param v  the vector producer, {@code (3)} or {@code (n, 3)}
	 * @return a producer for the x component, {@code (1)} or {@code (n, 1)}
	 */
	default CollectionProducer x(Producer<PackedCollection> v) {
		return vectorComponent(v, 0);
	}

	/**
	 * Extracts the y component (second element) from a vector producer, or from every vector
	 * of a batch, as described by {@link #vectorComponent(Producer, int)}.
	 *
	 * @param v  the vector producer, {@code (3)} or {@code (n, 3)}
	 * @return a producer for the y component, {@code (1)} or {@code (n, 1)}
	 */
	default CollectionProducer y(Producer<PackedCollection> v) {
		return vectorComponent(v, 1);
	}

	/**
	 * Extracts the z component (third element) from a vector producer, or from every vector
	 * of a batch, as described by {@link #vectorComponent(Producer, int)}.
	 *
	 * @param v  the vector producer, {@code (3)} or {@code (n, 3)}
	 * @return a producer for the z component, {@code (1)} or {@code (n, 1)}
	 */
	default CollectionProducer z(Producer<PackedCollection> v) {
		return vectorComponent(v, 2);
	}

	/**
	 * Extracts one component of a vector, or of every vector of a batch. For a single vector
	 * the result is the {@code (1)} value at {@code index}. For a batch, whose last axis holds
	 * the components of each vector, the result keeps every other axis and has one component
	 * along the last, such as {@code (n, 1)} for {@code (n, 3)} vectors, in the same way as
	 * {@link #dotProduct(Producer, Producer)} and {@link #length(Producer)} produce one value per
	 * vector. A batch must not be reduced to a single value, since every vector of it would
	 * then be given the component of the first.
	 *
	 * <p>The components are held by the last axis whose length exceeds one, so trailing axes of
	 * length one are skipped: a column-shaped vector {@code (3, 1)} gives {@code (1, 1)} and a
	 * batch {@code (n, 3, 1)} gives {@code (n, 1, 1)}. Any multi-dimensional input keeps all of
	 * its axes, including a batch of one vector {@code (1, 3)}, which gives {@code (1, 1)}.</p>
	 *
	 * @param v     the vector producer, {@code (3)} or a batch such as {@code (n, 3)}
	 * @param index the index of the component within each vector
	 * @return a producer for the component of every vector
	 * @throws IllegalArgumentException if {@code index} is not within the component axis, or
	 *                                  within a 1-D vector
	 */
	default CollectionProducer vectorComponent(Producer<PackedCollection> v, int index) {
		TraversalPolicy shape = shape(v);
		if (shape.getDimensions() < 2) {
			if (index < 0 || index >= shape.getTotalSizeLong()) {
				throw new IllegalArgumentException("component " + index
						+ " is out of range for a vector of shape " + shape);
			}

			return c(v, index);
		}

		int axis = shape.getDimensions() - 1;
		while (axis > 0 && shape.length(axis) == 1) {
			axis--;
		}

		return slice(axis, index, 1, v);
	}

	/**
	 * Computes the dot product (inner product) of two vectors.
	 *
	 * <p>For batch processing with shape (N, 3), this computes the dot product for each
	 * of the N vector pairs, returning a shape (N, 1) result.</p>
	 *
	 * @param a  the first vector
	 * @param b  the second vector
	 * @return a producer for the scalar dot product
	 */
	default CollectionProducer dotProduct(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		CollectionProducer p = multiply(a, b);

		int axis = p.getShape().getDimensions() - 1;
		return multiply(a, b).sum(axis);
	}

	/**
	 * Computes the cross product (vector product) of two vectors.
	 * Returns a x b = (a2*b3 - a3*b2, a3*b1 - a1*b3, a1*b2 - a2*b1).
	 *
	 * <p>
	 * The cross product produces a vector perpendicular to both input vectors,
	 * with magnitude equal to the area of the parallelogram formed by the vectors.
	 * The direction follows the right-hand rule.
	 * </p>
	 *
	 * <p>The batch row of an output element is its index divided by three in integer
	 * arithmetic, so the operands are always addressed with an integer index. This holds even
	 * when the index is a folded constant, which happens when a consumer such as a concatenation
	 * reads a single element, and keeps operands that address their own inputs with integer
	 * arithmetic (a concatenation, a transform) composable with the cross product.</p>
	 *
	 * @param a  the first vector
	 * @param b  the second vector
	 * @return a producer for the cross product vector
	 */
	default CollectionProducer crossProduct(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		TraversalPolicy inputShape = shape(a);

		return new DefaultTraversableExpressionComputation("crossProduct", inputShape, args ->
				CollectionExpression.create(inputShape, idx -> {
					// For batch processing with shape (N, 3):
					// idx ranges from 0 to N*3-1
					// batchIdx = idx / 3, componentIdx = idx % 3
					Expression batchIdx = idx.divide(3);
					Expression componentIdx = idx.imod(3);

					// Calculate base indices for this batch item
					Expression base = batchIdx.multiply(e(3));

					// Access components using batch-aware indexing
					Expression a0 = args[1].getValueAt(base.add(e(0)));
					Expression a1 = args[1].getValueAt(base.add(e(1)));
					Expression a2 = args[1].getValueAt(base.add(e(2)));
					Expression b0 = args[2].getValueAt(base.add(e(0)));
					Expression b1 = args[2].getValueAt(base.add(e(1)));
					Expression b2 = args[2].getValueAt(base.add(e(2)));

					// Compute cross product components
					Expression x = Sum.of(Product.of(a1, b2), Product.of(a2, b1).minus());
					Expression y = Sum.of(Product.of(a2, b0), Product.of(a0, b2).minus());
					Expression z = Sum.of(Product.of(a0, b1), Product.of(a1, b0).minus());

					// Select component based on idx % 3
					Expression result = conditional(componentIdx.eq(1), y, x);
					result = conditional(componentIdx.eq(2), z, result);
					return result;
				}), a, b);
	}

	/**
	 * Computes the length (magnitude) of a value at a specified traversal depth.
	 * The depth parameter determines how many dimensions to traverse before computing length.
	 *
	 * @param depth  the traversal depth
	 * @param value  the value producer
	 * @return a producer for the length
	 */
	default CollectionProducer length(int depth, Producer<PackedCollection> value) {
		return length(traverse(depth, value));
	}

	/**
	 * Computes the length (magnitude) of a vector: ||v|| = sqrt(v1^2 + v2^2 + v3^2).
	 *
	 * @param value  the vector producer
	 * @return a producer for the vector length
	 */
	default CollectionProducer length(Producer<PackedCollection> value) {
		return sqrt(lengthSq(value));
	}

	/**
	 * Computes the squared length (squared magnitude) of a vector: ||v||^2 = v1^2 + v2^2 + v3^2.
	 * This is more efficient than {@link #length(Producer)} when only comparisons are needed,
	 * as it avoids the square root computation.
	 *
	 * <p>For batch vectors with shape (N, M), this returns shape (N, 1).
	 * For a single vector with shape (M), this returns shape (1).</p>
	 *
	 * @param value  the vector producer
	 * @return a producer for the squared vector length
	 */
	default CollectionProducer lengthSq(Producer<PackedCollection> value) {
		CollectionProducer squared = multiply(value, value);

		int axis = shape(value).getDimensions() - 1;
		return squared.sum(axis);
	}

	/**
	 * Normalizes a vector to unit length: v_hat = v / ||v||.
	 * The resulting vector has the same direction as the input but magnitude 1.
	 *
	 * <p>For batch vectors with shape (N, M), the length has shape (N, 1),
	 * which is repeated M times to match the input shape for element-wise division.</p>
	 *
	 * @param value  the vector producer
	 * @return a producer for the normalized (unit) vector
	 */
	default CollectionProducer normalize(Producer<PackedCollection> value) {
		return scale(value, length(value).pow(-1.0));
	}

	/**
	 * Multiplies every vector by its own scalar. For a single vector the scalar has shape
	 * {@code (1)}; for a batch of vectors with shape {@code (N, M)} the scalars have shape
	 * {@code (N, 1)}, one per vector, and are repeated along the innermost axis so that each
	 * scales every component of its vector.
	 *
	 * @param vectors the vector, or batch of vectors, to scale
	 * @param scalars the scale of each vector
	 * @return a producer for the scaled vectors, with the shape of {@code vectors}
	 */
	default CollectionProducer scale(Producer<PackedCollection> vectors, Producer<PackedCollection> scalars) {
		TraversalPolicy shape = shape(vectors);
		Producer<PackedCollection> s = scalars;

		if (shape.getDimensions() >= 2) {
			int vectorDim = shape.length(shape.getDimensions() - 1);
			s = repeat(vectorDim, s).reshape(shape);
		}

		return multiply(vectors, s);
	}

	/**
	 * Computes the distance from a point to the nearest point of a line segment. The point is
	 * projected onto the line of the segment and the projection is bounded to its two ends, so a
	 * segment of zero length is measured as the single point it is.
	 *
	 * @param point   the point, relative to the start of the segment
	 * @param segment the vector from the start of the segment to its end
	 * @return a producer for the distance
	 */
	default CollectionProducer distanceToSegment(Producer<PackedCollection> point,
												 Producer<PackedCollection> segment) {
		CollectionProducer position = dotProduct(point, segment)
				.divide(max(dotProduct(segment, segment), c(1e-30)));
		return length(subtract(point, scale(segment, bound(position, 0.0, 1.0))));
	}

	/**
	 * Returns a singleton instance of {@link VectorFeatures}.
	 *
	 * @return a VectorFeatures instance
	 */
	static VectorFeatures getInstance() {
		return new VectorFeatures() { };
	}
}
