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

import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.collect.UniformCollectionExpression;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Max;
import io.almostrealism.expression.Min;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * A computation that selects, element by element, the larger or the smaller of two
 * {@link PackedCollection}s:
 * <pre>
 * result[i] = max(a[i], b[i])    or    result[i] = min(a[i], b[i])
 * </pre>
 * where an operand of a single element is broadcast to every position. Rectification is the
 * maximum with zero, and clamping is a maximum followed by a minimum; neither has a computation
 * of its own.
 *
 * <p>The extremum is element-wise in both operands. Its partial derivative is one with respect to
 * the operand that is selected and zero with respect to the other, so its {@link ReduceAxis
 * reduced} delta masks the weight and passes it on without forming a Jacobian. Where the operands
 * are equal the second is the one selected, so the derivative of {@code max(x, 0)} at zero is
 * zero.</p>
 *
 * <p>An extremum with zero does not depend on the order of its operands or on how the zero is
 * written. A zero first operand is taken as the second, and a zero operand is held as the zeros
 * of the result shape, so {@code max(0, x)} and {@code max(x, 0)} are the same computation, with
 * the same signature and derivative, as are {@code min(0, x)} and {@code min(x, 0)}, whether the
 * zero is a single value or a collection of zeros.</p>
 *
 * @see AggregatedExtremumComputation
 * @see org.almostrealism.collect.CollectionFeatures#max(Producer, Producer)
 * @see org.almostrealism.collect.CollectionFeatures#min(Producer, Producer)
 * @see org.almostrealism.collect.CollectionFeatures#rectify(Producer)
 *
 * @author Michael Murray
 */
public class CollectionExtremumComputation extends TraversableExpressionComputation {
	/** Whether the larger operand is selected, rather than the smaller. */
	private final boolean maximum;

	/**
	 * Constructs an element-wise extremum computation.
	 *
	 * @param shape   the shape of the result
	 * @param maximum true to select the larger operand, false to select the smaller
	 * @param a       the first operand
	 * @param b       the second operand, selected where the two are equal; when the first operand
	 *                is {@link Algebraic#isZero() zero} it is that operand which is selected
	 */
	public CollectionExtremumComputation(TraversalPolicy shape, boolean maximum,
										 Producer<PackedCollection> a, Producer<PackedCollection> b) {
		super(maximum ? "max" : "min", shape,
				operand(shape, Algebraic.isZero(a) ? b : a),
				operand(shape, Algebraic.isZero(a) ? a : b));
		this.maximum = maximum;
	}

	/**
	 * Returns the form in which an operand is held: the zeros of the result shape for an operand
	 * that is {@link Algebraic#isZero() zero}, and otherwise the operand itself. A result whose
	 * count is variable has no zeros of a definite size, so its operands are held as given.
	 *
	 * @param shape   the shape of the result
	 * @param operand the operand, already aligned with the result
	 * @return the operand to compute with
	 */
	private static Producer<PackedCollection> operand(TraversalPolicy shape,
													  Producer<PackedCollection> operand) {
		return shape.isFixedCount() && Algebraic.isZero(operand) ?
				CollectionFeatures.getInstance().zeros(shape) : operand;
	}

	/**
	 * Generates the expression that selects between the operands. The maximum or minimum with
	 * zero is zero wherever the other operand is, so the non-zero structure of a sparse operand
	 * is kept.
	 *
	 * @param args the destination followed by the two operands
	 * @return the element-wise extremum
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		UniformCollectionExpression extremum = new UniformCollectionExpression(getName(), getShape(),
				in -> maximum ? Max.of(in[0], in[1]) : Min.of(in[0], in[1]), args[1], args[2]);
		extremum.setIndexPolicy(UniformCollectionExpression.NonZeroIndexPolicy.EXCLUSIVE);
		return extremum;
	}

	/**
	 * Generates a new extremum computation of the given children, preserving this
	 * computation's configuration.
	 *
	 * @param children the destination followed by the two operands
	 * @return the regenerated extremum
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return copyConfigurationTo(new CollectionExtremumComputation(getShape(), maximum,
				(Producer<PackedCollection>) children.get(1),
				(Producer<PackedCollection>) children.get(2)));
	}

	/**
	 * The derivative with respect to an operand: one where that operand is selected and zero
	 * elsewhere.
	 *
	 * @param index the position of the operand among {@link #getInputs()}
	 * @return the partial derivative with respect to that operand
	 */
	@Override
	protected CollectionProducer deltaElement(int index) {
		Producer<PackedCollection> a = getInputs().get(1);
		Producer<PackedCollection> b = getInputs().get(2);
		CollectionProducer first = c(index == 1 ? 1.0 : 0.0);
		CollectionProducer second = c(index == 1 ? 0.0 : 1.0);
		return maximum ? greaterThan(a, b, first, second) : lessThan(a, b, first, second);
	}
}
