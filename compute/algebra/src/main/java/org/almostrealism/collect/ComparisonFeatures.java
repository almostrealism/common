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

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.ComparisonExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.computations.CollectionComparisonComputation;
import org.almostrealism.collect.computations.CollectionConjunctionComputation;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.collect.computations.GreaterThanCollection;
import org.almostrealism.collect.computations.LessThanCollection;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Factory interface for comparison and logical operations on collections.
 * This interface provides methods for equals, greaterThan, lessThan, and, and related operations.
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author Michael Murray
 * @see CollectionFeatures
 */
public interface ComparisonFeatures extends AggregationFeatures, ExpressionFeatures {

	/**
	 * Performs element-wise equality comparison between two collections with custom return values.
	 * This method compares corresponding elements and returns specified values based on the comparison result.
	 * 
	 * to produce
	 * @param a the first collection to compare
	 * @param b the second collection to compare  
	 * @param trueValue the value to return when elements are equal
	 * @param falseValue the value to return when elements are not equal
	 * @return a {@link CollectionProducer} that generates comparison results
	 * 
	 * @see org.almostrealism.collect.computations.CollectionComparisonComputation
	 */
	default CollectionProducer equals(Producer<PackedCollection> a, Producer<PackedCollection> b,
									  Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue) {
		return compute((shape, args) ->
						new CollectionComparisonComputation("equals", shape,
								args.get(0), args.get(1), args.get(2), args.get(3)),
				null,
				a, b, trueValue, falseValue);
	}

	/**
	 * Performs element-wise greater-than comparison between two collections with custom return values.
	 *
	 * @param a the first collection to compare
	 * @param b the second collection to compare
	 * @param trueValue the value to return when the first element is greater than the second
	 * @param falseValue the value to return when the first element is not greater than the second
	 * @return a {@link CollectionProducer} that generates comparison results
	 */
	default CollectionProducer greaterThan(Producer<PackedCollection> a, Producer<PackedCollection> b,
										   Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue) {
		return greaterThan(a, b, trueValue, falseValue, false);
	}

	/**
	 * Performs element-wise greater-than comparison between two collections with custom return values.
	 *
	 * @param a the first collection to compare
	 * @param b the second collection to compare
	 * @param trueValue the value to return when the first element is greater than the second
	 * @param falseValue the value to return when the first element is not greater than the second
	 * @param includeEqual whether to treat elements which are equal as meeting the comparison condition
	 * @return a {@link CollectionProducer} that generates comparison results
	 */
	default CollectionProducer greaterThan(Producer<PackedCollection> a, Producer<PackedCollection> b,
										   Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue,
										   boolean includeEqual) {
		return compute((shape, args) ->
						new GreaterThanCollection(shape,
								args.get(0), args.get(1), args.get(2), args.get(3), includeEqual),
				null,
				a, b, trueValue, falseValue);
	}

	/**
	 * Scales a collection so that its peak magnitude becomes {@code target}, provided
	 * that peak exceeds {@code threshold}; otherwise the collection is returned
	 * unchanged. The peak is the single largest absolute value over the whole
	 * collection, so the result is
	 * {@code input * (peak > threshold ? target / peak : 1)}.
	 *
	 * <p>The peak is reduced over every element regardless of how {@code input} is
	 * traversed: the input is flattened to a single traversal item before
	 * {@link #max(Producer)} is applied. Without this, {@code max} would reduce once
	 * per traversal item, so an element-traversed input (for example the result of an
	 * {@code evaluate()} that traverses each element, or an explicit {@code traverse(1)})
	 * would receive one peak per group and every group would be rescaled
	 * independently rather than to a single whole-collection peak.</p>
	 *
	 * <p>The threshold expresses what the scaling is for. A threshold near zero
	 * normalizes any signal that is not silent to the target level, while a threshold
	 * at or above the target only limits a signal that is too loud. The guard selects
	 * rather than branches, so for a peak at or below the threshold the unused
	 * quotient is computed and discarded instead of dividing by zero on the host.</p>
	 *
	 * <p>The peak is a whole-collection reduction read by every element of the
	 * result. Evaluate the returned producer through the optimizing path
	 * ({@link io.almostrealism.relation.Producer#evaluate(Object...)}, or
	 * {@link io.almostrealism.compute.Process#optimized(java.util.function.Supplier)}
	 * followed by {@code into(destination)} to write in place) so the optimizer can
	 * isolate the reduction. Calling {@code into} on the producer itself skips
	 * optimization, inlines the reduction at every element, and fails to compile once
	 * the collection is long enough.</p>
	 *
	 * @param input     the collection to scale
	 * @param threshold the peak magnitude that must be exceeded for scaling to apply
	 * @param target    the peak magnitude of the result when scaling applies
	 * @return a {@link CollectionProducer} with the shape of {@code input}
	 */
	default CollectionProducer scaleToPeak(Producer<PackedCollection> input, double threshold, double target) {
		CollectionProducer peak = max(abs(reshape(shape(input).flatten(), input)));
		return multiply(input, greaterThan(peak, c(threshold), c(target).divide(peak), c(1.0)));
	}

	/**
	 * Returns the true value where {@code a > b}, the false value elsewhere.
	 *
	 * @param a          the left-hand operand collection
	 * @param b          the right-hand operand collection
	 * @param trueValue  the value returned where the condition holds
	 * @param falseValue the value returned where the condition does not hold
	 * @return a producer for the conditional result
	 */
	default CollectionProducer greaterThanConditional(Producer<PackedCollection> a, Producer<PackedCollection> b,
													  Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue) {
		return greaterThanConditional(a, b, trueValue, falseValue, false);
	}

	/**
	 * Returns the true value where {@code a > b} (or {@code a >= b} if {@code includeEqual} is true),
	 * the false value elsewhere.
	 *
	 * @param a            the left-hand operand collection
	 * @param b            the right-hand operand collection
	 * @param trueValue    the value returned where the condition holds
	 * @param falseValue   the value returned where the condition does not hold
	 * @param includeEqual if true, the condition also includes equality (i.e., {@code >=})
	 * @return a producer for the conditional result
	 */
	default CollectionProducer greaterThanConditional(Producer<PackedCollection> a, Producer<PackedCollection> b,
													  Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue,
													  boolean includeEqual) {
		return compute((shape, args) -> (Producer<PackedCollection>)
						new DefaultTraversableExpressionComputation("greaterThan", shape,
								e -> new ComparisonExpression("greaterThan", shape,
										(l, r) -> greater(l, r, includeEqual),
										e[1], e[2], e[3], e[4]),
								args.toArray(Producer[]::new)),
				null, a, b, trueValue, falseValue);
	}

	/**
	 * Returns the true value where {@code a < b}, the false value elsewhere.
	 *
	 * @param a          the left-hand operand collection
	 * @param b          the right-hand operand collection
	 * @param trueValue  the value returned where the condition holds
	 * @param falseValue the value returned where the condition does not hold
	 * @return a producer for the conditional result
	 */
	default CollectionProducer lessThan(Producer<PackedCollection> a, Producer<PackedCollection> b,
										Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue) {
		return lessThan(a, b, trueValue, falseValue, false);
	}

	/**
	 * Returns the true value where {@code a < b} (or {@code a <= b} if {@code includeEqual} is true),
	 * the false value elsewhere.
	 *
	 * @param a            the left-hand operand collection
	 * @param b            the right-hand operand collection
	 * @param trueValue    the value returned where the condition holds
	 * @param falseValue   the value returned where the condition does not hold
	 * @param includeEqual if true, the condition also includes equality (i.e., {@code <=})
	 * @return a producer for the conditional result
	 */
	default CollectionProducer lessThan(Producer<PackedCollection> a, Producer<PackedCollection> b,
										Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue,
										boolean includeEqual) {
		return compute((shape, args) ->
						new LessThanCollection(shape,
								args.get(0), args.get(1), args.get(2), args.get(3), includeEqual),
				null,
				a, b, trueValue, falseValue);
	}

	/**
	 * Selects, element by element, the value that accompanies the least of several keys, as one
	 * computation. The candidates are folded into a running choice, and a later candidate
	 * replaces it only when its key is strictly less, so the earliest candidate wins a tie.
	 *
	 * <p>Every step is element-wise, so when the keys vary over a batch each item of the batch
	 * makes its own selection. A key that marks a candidate as absent should be a large finite
	 * value rather than an infinity.</p>
	 *
	 * @param keys   the key of each candidate, at least one
	 * @param values the value of each candidate, in the order of the keys
	 * @return a producer of the value whose key is least
	 * @throws IllegalArgumentException if there are no candidates, or the number of keys and
	 *                                  values differs
	 */
	default Producer<PackedCollection> valueOfLeast(List<? extends Producer<PackedCollection>> keys,
													List<? extends Producer<PackedCollection>> values) {
		if (keys.isEmpty() || keys.size() != values.size()) {
			throw new IllegalArgumentException(keys.size() + " keys for " + values.size() + " values");
		}

		Producer<PackedCollection> least = keys.get(0);
		Producer<PackedCollection> selected = values.get(0);

		for (int i = 1; i < keys.size(); i++) {
			selected = lessThan(keys.get(i), least, values.get(i), selected);
			least = min(keys.get(i), least);
		}

		return selected;
	}

	/**
	 * Performs element-wise equality comparison, returning 1.0 for true and 0.0 for false.
	 *
	 * @param a the first collection to compare
	 * @param b the second collection to compare
	 * @return a {@link CollectionProducer} that generates 1.0 where a == b, 0.0 otherwise
	 */
	default CollectionProducer equals(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		return equals(a, b, c(1.0), c(0.0));
	}

	/**
	 * Performs element-wise greater-than comparison, returning 1.0 for true and 0.0 for false.
	 *
	 * @param a the first collection to compare
	 * @param b the second collection to compare
	 * @return a {@link CollectionProducer} that generates 1.0 where a > b, 0.0 otherwise
	 */
	default CollectionProducer greaterThan(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		return greaterThan(a, b, c(1.0), c(0.0));
	}

	/**
	 * Performs element-wise greater-than-or-equal comparison, returning 1.0 for true and 0.0 for false.
	 *
	 * @param a the first collection to compare
	 * @param b the second collection to compare
	 * @return a {@link CollectionProducer} that generates 1.0 where a >= b, 0.0 otherwise
	 */
	default CollectionProducer greaterThanOrEqual(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		return greaterThan(a, b, c(1.0), c(0.0), true);
	}

	/**
	 * Performs element-wise less-than comparison, returning 1.0 for true and 0.0 for false.
	 *
	 * @param a the first collection to compare
	 * @param b the second collection to compare
	 * @return a {@link CollectionProducer} that generates 1.0 where a < b, 0.0 otherwise
	 */
	default CollectionProducer lessThan(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		return lessThan(a, b, c(1.0), c(0.0), false);
	}

	/**
	 * Performs element-wise less-than-or-equal comparison, returning 1.0 for true and 0.0 for false.
	 *
	 * @param a the first collection to compare
	 * @param b the second collection to compare
	 * @return a {@link CollectionProducer} that generates 1.0 where a <= b, 0.0 otherwise
	 */
	default CollectionProducer lessThanOrEqual(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		return lessThan(a, b, c(1.0), c(0.0), true);
	}

	/**
	 * Performs element-wise logical AND operation on two collections with custom return values.
	 * Returns trueValue if both operands are non-zero (considered true), otherwise returns falseValue.
	 * This is useful for combining multiple conditions with custom result values.
	 *
	 * to produce
	 * @param a the first operand (non-zero = true)
	 * @param b the second operand (non-zero = true)
	 * @param trueValue the value to return when both a AND b are non-zero
	 * @param falseValue the value to return otherwise
	 * @return a {@link CollectionProducer} that generates the logical AND result
	 */
	default CollectionProducer and(
			Producer<PackedCollection> a, Producer<PackedCollection> b,
			Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue) {
		return compute((shape, args) ->
						new CollectionConjunctionComputation(shape,
								args.get(0), args.get(1), args.get(2), args.get(3)),
				null,
				a, b, trueValue, falseValue);
	}

	/**
	 * Performs element-wise logical AND operation on two collections, returning 1.0 for true
	 * and 0.0 for false. Returns 1.0 if both operands are non-zero, otherwise returns 0.0.
	 * This is useful for chaining multiple conditions.
	 *
	 * @param a the first operand (non-zero = true)
	 * @param b the second operand (non-zero = true)
	 * @return a {@link CollectionProducer} that generates 1.0 where both operands are non-zero, 0.0 otherwise
	 */
	default CollectionProducer and(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		return and(a, b, c(1.0), c(0.0));
	}

	/**
	 * Internal utility method for constructing comparison computations.
	 * Implementations must provide the logic for determining the output shape
	 * and constructing the computation kernel from the provided producers.
	 *
	 * @param <P>         the specific computation type produced
	 * @param processor   a function that takes the output shape and list of input producers and returns a computation
	 * @param description an optional function for describing the operation (may be null)
	 * @param arguments   the input producer arguments to the computation
	 * @return a CollectionProducer wrapping the computation
	 */
	<P extends Producer<PackedCollection>> CollectionProducer compute(BiFunction<TraversalPolicy, List<Producer<PackedCollection>>, P> processor,
																	  Function<List<String>, String> description, Producer<PackedCollection>... arguments);
}
