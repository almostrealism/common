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

package org.almostrealism.geometry;

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.collect.WeightedSumExpression;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerComputation;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionProducerComputationBase;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.collect.computations.ReshapeProducer;

import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * A feature interface providing factory methods for creating and manipulating transformation matrices.
 * Extends {@link MatrixFeatures} to provide specialized methods for 4x4 homogeneous transformation matrices.
 *
 * <p>Key capabilities include:</p>
 * <ul>
 *   <li>Creating translation and scale matrices</li>
 *   <li>Transforming vectors as locations (with translation) or offsets (without translation)</li>
 *   <li>Hardware-accelerated matrix-vector multiplication</li>
 * </ul>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author Michael Murray
 * @see TransformMatrix
 * @see MatrixFeatures
 */
public interface TransformMatrixFeatures extends MatrixFeatures {
	/** Controls whether collection expressions are used for optimization. */
	boolean enableCollectionExpression = true;

	/**
	 * Wraps a {@link TransformMatrix} value as a producer.
	 *
	 * @param v the matrix to wrap
	 * @return a producer that yields the specified matrix
	 */
	default CollectionProducer v(TransformMatrix v) { return value(v); }

	/**
	 * Creates a fixed producer for the given {@link TransformMatrix} value.
	 *
	 * @param v the matrix to wrap
	 * @return a producer that yields the specified matrix
	 */
	default CollectionProducer value(TransformMatrix v) {
		return DefaultTraversableExpressionComputation.fixed(v, (BiFunction) TransformMatrix.postprocessor());
	}

	/**
	 * Creates a translation matrix from the specified offset vector.
	 * The resulting matrix translates points by (x, y, z) when multiplied.
	 *
	 * @param offset the translation offset vector
	 * @return a producer for the translation matrix
	 */
	default CollectionProducer translationMatrix(Producer<PackedCollection> offset) {
		CollectionProducer m = pad(shape(4, 4), c(offset).reshape(3, 1), 0, 3)
				.add(identity(4));

		if (m instanceof ReshapeProducer) {
			((CollectionProducerComputationBase) ((ReshapeProducer) m).getComputation())
					.setPostprocessor((BiFunction) TransformMatrix.postprocessor());
		} else {
			((CollectionProducerComputationBase) m)
					.setPostprocessor((BiFunction) TransformMatrix.postprocessor());
		}

		return m;
	}

	/**
	 * Creates a scale matrix from the specified scale factors.
	 * The resulting matrix scales points by (sx, sy, sz) when multiplied.
	 *
	 * @param scale a vector containing (scaleX, scaleY, scaleZ) factors
	 * @return a producer for the scale matrix
	 */
	default CollectionProducer scaleMatrix(Producer<PackedCollection> scale) {
		CollectionProducerComputationBase m = (CollectionProducerComputationBase)
				diagonal(concat(shape(4), scale, c(1.0)));
		return m.setPostprocessor((BiFunction) TransformMatrix.postprocessor());
	}

	/**
	 * Transforms a vector as a location (point in space), including translation.
	 *
	 * @param matrix the transformation matrix
	 * @param vector the vector to transform
	 * @return a producer for the transformed vector
	 */
	default CollectionProducerComputation transformAsLocation(TransformMatrix matrix,
															  Producer<PackedCollection> vector) {
		return transformAsLocation((Producer) v(matrix), vector);
	}

	/**
	 * Transforms a vector as a location (point in space), including translation.
	 *
	 * @param matrix a producer for the transformation matrix
	 * @param vector the vector to transform
	 * @return a producer for the transformed vector
	 */
	default CollectionProducerComputation transformAsLocation(Producer<TransformMatrix> matrix,
															  Producer<PackedCollection> vector) {
		return transform(matrix, vector, true);
	}

	/**
	 * Transforms a vector as an offset (direction), excluding translation.
	 * This is appropriate for transforming direction vectors or normals.
	 *
	 * @param matrix the transformation matrix
	 * @param vector the vector to transform
	 * @return a producer for the transformed vector
	 */
	default CollectionProducerComputation transformAsOffset(TransformMatrix matrix,
															Producer<PackedCollection> vector) {
		return transformAsOffset((Producer) v(matrix), vector);
	}

	/**
	 * Transforms a vector as an offset (direction), excluding translation.
	 * This is appropriate for transforming direction vectors or normals.
	 *
	 * @param matrix a producer for the transformation matrix
	 * @param vector the vector to transform
	 * @return a producer for the transformed vector
	 */
	default CollectionProducerComputation transformAsOffset(Producer<TransformMatrix> matrix,
															Producer<PackedCollection> vector) {
		return transform(matrix, vector, false);
	}

	/**
	 * Transforms a vector by a matrix with control over translation inclusion.
	 *
	 * <p>Component {@code r} of the result is the product of row {@code r} of the linear part of
	 * the matrix with the vector, plus the matrix element {@code (r, 3)} when the translation is
	 * included.</p>
	 *
	 * <p>The vector may be a batch of vectors (for example a variable input of shape
	 * {@code (-1, 3)}), in which case each output vector is computed from the
	 * corresponding input vector and the single matrix. The output index is therefore
	 * split into the batch row ({@code outputIndex / 3}) and the vector component
	 * ({@code outputIndex % 3}): the input vector is addressed by the batch row, while the
	 * matrix is addressed by the component alone, so that every row reads the same matrix
	 * elements. The same expression serves a single vector, a fixed-count batch and a
	 * variable-count batch.</p>
	 *
	 * <p>When the vector is a fixed-count batch of {@code n} vectors (shape {@code (n, 3)}),
	 * the result has shape {@code (n, 3)}, so that it can be evaluated on its own; a single
	 * vector or a variable-count batch yields a result of shape {@code (3)} whose count is
	 * taken from the destination.</p>
	 *
	 * @param matrix a producer for the transformation matrix
	 * @param vector the vector to transform
	 * @param includeTranslation if true, includes translation (for points); if false, excludes it (for directions)
	 * @return a producer for the transformed vector
	 */
	default CollectionProducerComputation transform(Producer<TransformMatrix> matrix,
													Producer<PackedCollection> vector, boolean includeTranslation) {
		int components = 3;
		int columns = 4;
		TraversalPolicy inputShape = shape(vector);
		int rows = inputShape.isFixedCount() ? (int) (inputShape.getTotalSizeLong() / components) : 1;
		TraversalPolicy shape = rows > 1 ? shape(rows, components).traverse(1) : shape(components);

		return new DefaultTraversableExpressionComputation("transform", shape,
				args -> {
					WeightedSumExpression linear = new WeightedSumExpression(shape, components, args[1], args[2],
							(groupIndex, operandIndex) -> outputIndex -> operandIndex == 0 ?
									(Expression) outputIndex.divide(components).multiply(components).add(e(groupIndex)) :
									(Expression) outputIndex.imod(components).multiply(columns).add(e(groupIndex)));
					if (!includeTranslation) return linear;

					return sum(shape, linear, CollectionExpression.create(shape, outputIndex ->
							args[2].getValueAt(outputIndex.imod(components).multiply(columns).add(e(components)))));
				},
				vector, (Producer) matrix);
	}

	/**
	 * Returns a default instance of {@link TransformMatrixFeatures}.
	 * Useful for accessing transformation utilities without implementing the interface.
	 *
	 * @return a default TransformMatrixFeatures instance
	 */
	static TransformMatrixFeatures getInstance() {
		return new TransformMatrixFeatures() {};
	}
}
