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

package org.almostrealism.collect;

import io.almostrealism.collect.Algebraic;
import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.kernel.KernelPreferences;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.computations.WeightedSumComputation;
import org.almostrealism.collect.computations.CollectionCustomGradientComputation;
import org.almostrealism.collect.computations.CollectionMaxComputation;
import org.almostrealism.collect.computations.CollectionMinComputation;
import org.almostrealism.collect.computations.CollectionSumComputation;
import org.almostrealism.collect.computations.CumulativeProductComputation;
import org.almostrealism.collect.computations.IndexOfMaxComputation;
import org.almostrealism.collect.computations.IndexOfMinComputation;

import java.util.function.Function;

/**
 * Factory interface for aggregation and reduction operations on collections.
 * This interface provides methods for sum, mean, max, indexOfMax, variance, and related operations.
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author Michael Murray
 * @see CollectionFeatures
 */
public interface AggregationFeatures extends ArithmeticFeatures, ExpressionFeatures {
	/** When true, enables a unary (single-input) form of the weighted sum computation. */
	boolean enableUnaryWeightedSum = false;

	/** When true, enables subdivision of inputs, tied to {@link #enableUnaryWeightedSum}. */
	boolean enableSubdivide = enableUnaryWeightedSum;

	/**
	 * Finds the maximum element in a collection.
	 * This reduction operation scans through all elements and returns
	 * the largest value as a single-element collection.
	 *
	 * @param input the collection to find the maximum element in
	 * @return a {@link CollectionProducer} that generates the maximum value
	 *
	 *
	 * <pre>{@code
	 * // Find maximum in a vector
	 * CollectionProducer values = c(3.0, 7.0, 2.0, 9.0, 5.0);
	 * CollectionProducer maximum = max(values);
	 * // Result: Producer that generates [9.0]
	 *
	 * // Find maximum in a matrix (flattened)
	 * CollectionProducer matrix = c(shape(2, 3), 1.0, 8.0, 3.0, 4.0, 2.0, 6.0);
	 * CollectionProducer matrixMax = max(matrix);
	 * // Result: Producer that generates [8.0] (maximum across all elements)
	 *
	 * // Maximum of negative numbers
	 * CollectionProducer negatives = c(-5.0, -2.0, -8.0, -1.0);
	 * CollectionProducer negMax = max(negatives);
	 * // Result: Producer that generates [-1.0] (least negative = maximum)
	 * }</pre>
	 */
	default CollectionProducer max(Producer<PackedCollection> input) {
		return new CollectionMaxComputation(input);
	}

	/**
	 * Finds the minimum element in a collection.
	 * This reduction operation scans through all elements and returns
	 * the smallest value as a single-element collection. It is the mirror of
	 * {@link #max(Producer)} and is distinct from the element-wise
	 * {@link ArithmeticFeatures#min(Producer, Producer) min(a, b)}.
	 *
	 * @param input the collection to find the minimum element in
	 * @return a {@link CollectionProducer} that generates the minimum value
	 *
	 *
	 * <pre>{@code
	 * // Find minimum in a vector
	 * CollectionProducer values = c(3.0, 7.0, 2.0, 9.0, 5.0);
	 * CollectionProducer minimum = min(values);
	 * // Result: Producer that generates [2.0]
	 *
	 * // Minimum of negative numbers
	 * CollectionProducer negatives = c(-5.0, -2.0, -8.0, -1.0);
	 * CollectionProducer negMin = min(negatives);
	 * // Result: Producer that generates [-8.0] (most negative = minimum)
	 * }</pre>
	 */
	default CollectionProducer min(Producer<PackedCollection> input) {
		return new CollectionMinComputation(input);
	}

	/**
	 * Creates a computation that finds the index of the maximum value in each group of a
	 * collection, where the groups are the items of the input at its traversal axis.
	 *
	 * @param input The collection to find the maximum index in
	 *
	 * @return A computation that produces the index of the maximum element of each group
	 * @see IndexOfMaxComputation
	 */
	default CollectionProducer indexOfMax(Producer<PackedCollection> input) {
		return new IndexOfMaxComputation(input);
	}

	/**
	 * Creates a computation that finds the index of the minimum value in each group of a
	 * collection, where the groups are the items of the input at its traversal axis.
	 *
	 * @param input The collection to find the minimum index in
	 *
	 * @return A computation that produces the index of the minimum element of each group
	 * @see IndexOfMinComputation
	 */
	default CollectionProducer indexOfMin(Producer<PackedCollection> input) {
		return new IndexOfMinComputation(input);
	}

	/**
	 * Computes the cumulative product of the elements of the input collection.
	 * If {@code pad} is true, the result is shifted by one position with 1.0 prepended
	 * (making element i the product of input elements 0 through i-1).
	 *
	 * <p>The scan compiles to a single kernel; see {@link CumulativeProductComputation}.</p>
	 *
	 * @param input the input collection
	 * @param pad   if true, prepend 1.0 and compute the exclusive cumulative product
	 * @return a producer for the cumulative product collection
	 */
	default CollectionProducer cumulativeProduct(Producer<PackedCollection> input, boolean pad) {
		return new CumulativeProductComputation(shape(input).traverseEach(), pad, input);
	}

	/**
	 * Computes the sum of all elements in a collection.
	 * This reduction operation adds up all elements to produce a single scalar result.
	 * It's one of the most common aggregation operations in numerical computing.
	 * 
	 * @param input the collection to sum
	 * @return a {@link CollectionProducer} that generates a single-element collection containing the sum
	 * 
	 *
	 * <pre>{@code
	 * // Sum all elements in a vector
	 * CollectionProducer vector = c(1.0, 2.0, 3.0, 4.0);
	 * CollectionProducer total = sum(vector);
	 * // Result: Producer that generates [10.0] (1+2+3+4)
	 * 
	 * // Sum elements in a matrix (flattened)
	 * CollectionProducer matrix = c(shape(2, 2), 1.0, 2.0, 3.0, 4.0);
	 * CollectionProducer matrixSum = sum(matrix);
	 * // Result: Producer that generates [10.0] (1+2+3+4)
	 * 
	 * // Sum of zeros returns zero
	 * CollectionProducer zeros = zeros(shape(5));
	 * CollectionProducer zeroSum = sum(zeros);
	 * // Result: Producer that generates [0.0]
	 * }</pre>
	 */
	default CollectionProducer sum(Producer<PackedCollection> input) {
		TraversalPolicy targetShape = shape(input).replace(shape(1));

		if (Algebraic.isZero(input)) {
			// Mathematical optimization: sum(zeros) = 0
			return zeros(targetShape);
		}

		CollectionProducer result = null;

		if (enableSubdivide && shape(input).getSize() > KernelPreferences.getWorkSubdivisionMinimum()) {
			CollectionProducer sum = subdivide(input, this::sum);

			if (sum != null) {
				if (!shape(sum).equals(targetShape)) {
					result = sum.reshape(targetShape);
				} else {
					result = sum;
				}
			}
		}

		boolean tryUnaryWeighted = enableUnaryWeightedSum && !CollectionProducer.isReduction(input);

		if (result == null && tryUnaryWeighted &&
				shape(input).getSize() <= KernelPreferences.getWorkSubdivisionMinimum()) {
			TraversalPolicy shape = shape(input);

			TraversalPolicy resultShape = shape.replace(new TraversalPolicy(1));
			TraversalPolicy positions = padDimensions(resultShape, 1, shape.getDimensions(), true);
			TraversalPolicy groupShape = padDimensions(shape.item(), shape.getDimensions());
			result = new WeightedSumComputation(
					positions, positions, positions,
					groupShape, groupShape,
					input, c(1.0).reshape(shape)).reshape(resultShape);
		}

		return result == null ? new CollectionSumComputation(input) : result;
	}

	/**
	 * Computes the arithmetic mean (average) of all elements in a collection.
	 * This is calculated as the sum of all elements divided by the number of elements.
	 * 
	 *
	 * @param input the collection to compute the mean for
	 * @return a {@link CollectionProducer} that generates a single-element collection containing the mean
	 * 
	 *
	 * <pre>{@code
	 * // Calculate mean of a vector
	 * CollectionProducer vector = c(2.0, 4.0, 6.0, 8.0);
	 * CollectionProducer average = mean(vector);
	 * // Result: Producer that generates [5.0] ((2+4+6+8)/4)
	 * 
	 * // Mean of a single element
	 * CollectionProducer single = c(42.0);
	 * CollectionProducer singleMean = mean(single);
	 * // Result: Producer that generates [42.0] (42/1)
	 * 
	 * // Mean of mixed positive/negative values
	 * CollectionProducer mixed = c(-2.0, 0.0, 2.0);
	 * CollectionProducer mixedMean = mean(mixed);
	 * // Result: Producer that generates [0.0] ((-2+0+2)/3)
	 * }</pre>
	 */
	default CollectionProducer mean(Producer<PackedCollection> input) {
		return sum(input).divide(c(shape(input).getSize()));
	}

	/**
	 * Subtracts the mean of a collection from each of its elements (mean-centering).
	 * The mean is computed over all elements and broadcast back for subtraction.
	 *
	 * @param input the collection producer whose elements are mean-centered
	 * @return a {@link CollectionProducer} containing the mean-centered values
	 */
	default CollectionProducer subtractMean(Producer<PackedCollection> input) {
		CollectionProducer mean = mean(input);
		return subtract(input, mean);
	}

	/**
	 * Computes the variance of a collection as the mean of the squared deviations from
	 * the collection's mean. Equivalent to {@code mean(sq(subtractMean(input)))}.
	 *
	 * @param input the collection producer to compute variance over
	 * @return a {@link CollectionProducer} producing the scalar variance value
	 */
	default CollectionProducer variance(Producer<PackedCollection> input) {
		return mean(sq(subtractMean(input)));
	}

	/**
	 * Standardizes each item of a collection to zero mean and unit variance: the deviation
	 * of every element from its item's {@link #mean mean}, divided by the square root of the
	 * item's {@link #variance variance} plus {@code epsilon}. The items are those of the
	 * input's traversal, as they are for {@link #mean} and {@link #variance}, so an input
	 * traversed to its last axis is standardized along that axis, which is what layer and
	 * group normalization do.
	 *
	 * <p>The result differentiates in reverse mode by the closed form of standardization,
	 * carried as a {@link CollectionCustomGradientComputation custom gradient}. For an item
	 * with standardized values {@code x̂}, standard deviation {@code σ} and upstream gradient
	 * {@code g}, the gradient with respect to the item is
	 * {@code (g - mean(g) - x̂ · mean(g · x̂)) / σ}, two reductions of the gradient, where
	 * the derivative rules applied to the graph of the standardization would differentiate
	 * through its mean and its variance along every path that reaches the input. The mean is
	 * computed once, for both the deviation and the variance.</p>
	 *
	 * @param input   the collection producer whose items to standardize
	 * @param epsilon the constant added to the variance for numerical stability
	 * @return a {@link CollectionProducer} of the standardized values, in the shape of the
	 *         deviation of {@code input} from its mean
	 */
	default CollectionProducer standardize(Producer<PackedCollection> input, double epsilon) {
		TraversalPolicy shape = shape(input);
		CollectionProducer deviation = subtractMean(input);
		CollectionProducer standardDeviation = mean(sq(deviation)).add(c(epsilon)).sqrt();
		CollectionProducer standardized = deviation.divide(standardDeviation);

		return new CollectionCustomGradientComputation(standardized, input, gradient -> {
			CollectionProducer g = gradient.reshape(shape);
			CollectionProducer projection = mean(g.multiply(standardized).reshape(shape));
			return subtractMean(g).subtract(standardized.multiply(projection)).divide(standardDeviation);
		});
	}

	/**
	 * Attempts to subdivide a large collection producer into smaller slices and apply an
	 * operation to each slice, then combine the results. The slice size starts at the
	 * kernel work-subdivision unit and halves until a valid subdivision is found or
	 * no subdivision is possible. Returns {@code null} if the collection cannot be
	 * subdivided (e.g. its size is below the threshold).
	 *
	 * @param input     the large collection producer to subdivide
	 * @param operation a function to apply to each slice of the subdivided collection
	 * @return a {@link CollectionProducer} over the combined result, or {@code null}
	 *         if no valid subdivision exists
	 */
	default CollectionProducer subdivide(
			Producer<PackedCollection> input, Function<Producer<PackedCollection>, CollectionProducer> operation) {
		TraversalPolicy shape = shape(input);
		int size = shape.getSize();

		int split = KernelPreferences.getWorkSubdivisionUnit();

		if (size > split) {
			while (split > 1) {
				CollectionProducer slice = subdivide(input, operation, split);
				if (slice != null) return slice;
				split /= 2;
			}
		}

		return null;
	}

	/**
	 * Subdivides a collection producer into slices of the given size and applies an operation
	 * to the resulting traversal, consolidating the intermediate result before applying the
	 * operation a second time. Returns {@code null} if the collection's total size is not
	 * evenly divisible by {@code sliceSize}.
	 *
	 * @param input     the collection producer to subdivide
	 * @param operation a function applied first to the sliced input and then to its consolidation
	 * @param sliceSize the number of elements per slice; must evenly divide the total size
	 * @return a {@link CollectionProducer} over the subdivided and recombined result,
	 *         or {@code null} if the size is not divisible by {@code sliceSize}
	 */
	default CollectionProducer subdivide(
			Producer<PackedCollection> input, Function<Producer<PackedCollection>, CollectionProducer> operation, int sliceSize) {
		TraversalPolicy shape = shape(input);
		int size = shape.getSize();

		if (size % sliceSize == 0) {
			TraversalPolicy split = shape.replace(shape(sliceSize, size / sliceSize)).traverse();
			CollectionProducer inner = operation.apply((Producer<PackedCollection>) reshape(split, input)).consolidate();
			return operation.apply(inner);
		}

		return null;
	}
}
