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

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * A computation that takes the remainder of dividing one {@link PackedCollection} by another
 * element by element, {@code a - q * b} for the whole quotient {@code q}, where an operand of a
 * single element is broadcast to every position.
 *
 * <p>The whole quotient is constant between its jumps, so the remainder is element-wise in both
 * operands with partial derivatives {@code 1} with respect to the dividend and {@code -q} with
 * respect to the divisor.</p>
 *
 * @see CollectionQuotientComputation
 * @see org.almostrealism.collect.CollectionFeatures#mod(Producer, Producer)
 *
 * @author Michael Murray
 */
public class CollectionModuloComputation extends TraversableExpressionComputation {
	/**
	 * Constructs a remainder computation.
	 *
	 * @param shape    the shape of the result
	 * @param dividend the collection to divide
	 * @param divisor  the collection to divide by
	 */
	public CollectionModuloComputation(TraversalPolicy shape,
									   Producer<PackedCollection> dividend,
									   Producer<PackedCollection> divisor) {
		super("mod", shape, dividend, divisor);
	}

	/**
	 * Generates the expression for the remainder.
	 *
	 * @param args the destination followed by the dividend and the divisor
	 * @return the element-wise remainder
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		return mod(getShape(), args[1], args[2]);
	}

	/**
	 * Generates a new remainder computation of the given children, preserving this
	 * computation's configuration.
	 *
	 * @param children the destination followed by the dividend and the divisor
	 * @return the regenerated remainder
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return copyConfigurationTo(new CollectionModuloComputation(getShape(),
				(Producer<PackedCollection>) children.get(1),
				(Producer<PackedCollection>) children.get(2)));
	}

	/**
	 * The derivative with respect to an operand: one for the dividend, and the negated whole
	 * quotient {@code -(a - a mod b) / b} for the divisor.
	 *
	 * @param index the position of the operand among {@link #getInputs()}
	 * @return the partial derivative with respect to that operand
	 */
	@Override
	protected CollectionProducer deltaElement(int index) {
		if (index == 1) return c(1.0);

		Producer<PackedCollection> dividend = getInputs().get(1);
		Producer<PackedCollection> divisor = getInputs().get(2);
		return minus(divide(subtract(dividend, this), divisor));
	}
}
