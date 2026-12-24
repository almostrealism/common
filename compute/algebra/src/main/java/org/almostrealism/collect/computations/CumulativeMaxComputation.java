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

package org.almostrealism.collect.computations;

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.MinimumValue;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * A {@link PrefixAccumulationComputation} that produces the running maximum of a collection:
 * element i is the largest of input elements 0 through i.
 *
 * @see PrefixAccumulationComputation
 * @see org.almostrealism.collect.AggregationFeatures#cumulativeMax(Producer)
 *
 * @author Michael Murray
 */
public class CumulativeMaxComputation extends PrefixAccumulationComputation {

	/**
	 * Creates a running maximum over the given input.
	 *
	 * @param shape the output {@link TraversalPolicy}, matching the input shape with each
	 *              element traversed by its own kernel thread
	 * @param input the collection to scan
	 */
	public CumulativeMaxComputation(TraversalPolicy shape, Producer<PackedCollection> input) {
		super("cumulativeMax", shape, false, input);
	}

	/**
	 * Returns the smallest representable value, which no element is below.
	 *
	 * @return an {@link Expression} for the smallest representable value
	 */
	@Override
	protected Expression<?> identity() { return new MinimumValue(); }

	/**
	 * Returns the larger of the accumulator and the factor.
	 *
	 * @param accumulator the maximum so far
	 * @param factor      the factor to absorb
	 * @return an {@link Expression} for the maximum
	 */
	@Override
	protected Expression<?> combine(Expression<?> accumulator, Expression<?> factor) {
		return accumulator.max(factor);
	}

	/**
	 * Returns the input element at the given position.
	 *
	 * @param input    the traversable input collection
	 * @param position the input element index
	 * @return an {@link Expression} for the input value at that position
	 */
	@Override
	protected Expression<?> term(TraversableExpression input, Expression<?> position) {
		return input.getValueAt(position);
	}

	/**
	 * Generates a new instance of this computation with updated child processes.
	 *
	 * @param children the child processes, where the first element is the output destination
	 * @return a new {@link CumulativeMaxComputation} over the remaining child as input
	 */
	@Override
	public CumulativeMaxComputation generate(List<Process<?, ?>> children) {
		return new CumulativeMaxComputation(getShape(),
				children.stream().skip(1).toArray(Producer[]::new)[0]);
	}
}
