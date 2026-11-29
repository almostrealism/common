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

import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.computations.CollectionCustomGradientComputation;
import org.almostrealism.collect.computations.CollectionStopGradientComputation;

import java.util.function.UnaryOperator;

/**
 * Factory interface for gradient and differentiation operations on collections.
 * This interface provides methods for computing deltas and for contracting a full
 * Jacobian with an upstream gradient, the reference that a
 * {@link ReduceAxis#OUT output-reduced} delta must agree with.
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author Michael Murray
 * @see CollectionFeatures
 */
public interface GradientFeatures extends ComparisonFeatures {

	/**
	 * Computes the derivative of a collection producer with respect to a target producer,
	 * for use in automatic differentiation and gradient computation, by way of
	 * {@link CollectionProducer#delta(Producer)}.
	 *
	 * @param producer the collection producer to differentiate
	 * @param target   the producer with respect to which the derivative is taken
	 * @return a {@link CollectionProducer} representing the derivative
	 */
	default CollectionProducer delta(Producer<PackedCollection> producer, Producer<?> target) {
		return CollectionFeatures.getInstance().c(producer).delta(target);
	}

	/**
	 * Returns the values of {@code producer}, held constant with respect to differentiation:
	 * the result evaluates exactly as {@code producer} does, and embeds into a kernel as
	 * {@code producer} would, but its {@link CollectionProducer#delta(Producer) delta} with
	 * respect to any target other than itself is zero, and every derivative rule that works from
	 * the producer graph leaves it out of the derivative of a computation that consumes it.
	 *
	 * <p>This is not a strict stop-gradient. A consumer whose Jacobian falls back to
	 * differentiating its own expression as a whole (see {@link CollectionStopGradientComputation})
	 * still differentiates through the stopped value. Use it only where the dependence of the
	 * value on the variables being differentiated contributes nothing to the true derivative, such
	 * as the shift a numerically stable softmax subtracts from its logits. There, whichever path a
	 * consumer takes, the derivative is correct, and the stop only avoids building terms that
	 * cancel. Where that dependence does contribute, the result depends on which path is taken,
	 * so do not use it there.</p>
	 *
	 * @param producer the producer whose values to hold constant
	 * @return a producer of the same values, with the same shape, through which nothing is
	 *         differentiated
	 * @throws IllegalArgumentException if {@code producer} does not have a shape
	 */
	default CollectionProducer stopGradient(Producer<PackedCollection> producer) {
		return new CollectionStopGradientComputation(producer);
	}

	/**
	 * Returns the values of {@code forward}, differentiated in reverse mode by a supplied
	 * rule: the {@link ReduceAxis#OUT output-reduced} delta of the result, the
	 * vector-Jacobian product, is taken through {@code source} with
	 * {@code vectorJacobianProduct} instead of being derived from the graph of
	 * {@code forward}. The result evaluates exactly as {@code forward} does, and embeds into a
	 * kernel as {@code forward} would; every other delta is that of {@code forward}.
	 *
	 * <p>The rule must be the true vector-Jacobian product of {@code forward} with respect to
	 * {@code source}, and {@code forward} must depend on every target of differentiation only
	 * through {@code source} (see {@link CollectionCustomGradientComputation}).</p>
	 *
	 * @param forward               the producer whose values to pass through
	 * @param source                the producer that {@code forward} is a function of
	 * @param vectorJacobianProduct maps a weight in the shape of {@code forward} to the
	 *                              vector-Jacobian product of {@code forward} with respect to
	 *                              {@code source}, in the shape of {@code source}
	 * @return a producer of the values of {@code forward}, differentiated by the rule
	 * @throws IllegalArgumentException if {@code forward} or {@code source} does not have a shape
	 */
	default CollectionProducer customGradient(Producer<PackedCollection> forward,
											  Producer<PackedCollection> source,
											  UnaryOperator<CollectionProducer> vectorJacobianProduct) {
		return new CollectionCustomGradientComputation(forward, source, vectorJacobianProduct);
	}

	/**
	 * Combines the Jacobian of a function with an upstream gradient to produce the
	 * input gradient via the chain rule. The Jacobian is computed as
	 * {@code func.delta(input)}, reshaped to {@code [outSize, inSize]} (where {@code outSize}
	 * is the size of the upstream gradient, or of the function when there is none), multiplied
	 * by the upstream gradient (broadcast over inputs), then summed over output dimensions
	 * to yield the gradient with respect to {@code input}.
	 *
	 * <p>This always materializes the full Jacobian, so it is the reference that any
	 * {@link ReduceAxis#OUT output-reduced} delta must agree with.</p>
	 *
	 * @param func     the differentiable collection producer representing the forward function
	 * @param input    the input collection producer for which the gradient is computed
	 * @param gradient the upstream gradient producer (output gradient from the next layer),
	 *                 or null to weight every output by one
	 * @return a {@link CollectionProducer} containing the gradient with respect to {@code input}
	 */
	default CollectionProducer jacobianGradient(
			CollectionProducer func,
			Producer<?> input, Producer<PackedCollection> gradient) {
		int inSize = shape(input).getTotalSize();
		int outSize = gradient == null ? func.getShape().getTotalSize() : shape(gradient).getTotalSize();
		CollectionProducer jacobian = func.delta(input).reshape(outSize, inSize).traverse(1);
		if (gradient != null) {
			jacobian = multiplyGradient(jacobian, gradient, inSize);
		}

		return jacobian
				.traverse(0)
				.enumerate(1, 1)
				.sum(1)
				.reshape(shape(inSize))
				.each();
	}

	/**
	 * Computes a {@link ReduceAxis reduced} delta of a collection producer by contracting
	 * its full Jacobian, {@code func.delta(target)}: the
	 * {@link #jacobianGradient vector-Jacobian product} for {@link ReduceAxis#OUT}, and the
	 * Jacobian-vector product for {@link ReduceAxis#IN}. This always materializes the
	 * Jacobian, so it is the fallback for a producer that has no reduced delta of its own,
	 * and the reference that any such delta must agree with.
	 *
	 * @param func   the collection producer to differentiate
	 * @param target the producer with respect to which to differentiate
	 * @param axis   the axis of the Jacobian to sum away, {@link ReduceAxis#OUT} or
	 *               {@link ReduceAxis#IN}
	 * @param weight the weight of each entry along that axis, or null to weight every
	 *               entry by one
	 * @return the reduced delta, in the shape of the axis that remains
	 * @throws IllegalArgumentException if {@code axis} is {@link ReduceAxis#NONE}, for
	 *                                  which there is nothing to contract
	 */
	default CollectionProducer jacobianContraction(CollectionProducer func, Producer<?> target,
												  ReduceAxis axis, Producer<PackedCollection> weight) {
		if (axis == ReduceAxis.NONE) {
			throw new IllegalArgumentException("The Jacobian of " + func.describe() + " has no axis to contract");
		} else if (axis == ReduceAxis.OUT) {
			return jacobianGradient(func, target, weight).reshape(axis.resultShape(func.getShape(), shape(target)));
		}

		int outSize = func.getShape().getTotalSize();
		int inSize = shape(target).getTotalSize();
		CollectionProducer jacobian = func.delta(target).reshape(outSize, inSize).traverse(1);
		if (weight != null) {
			jacobian = jacobian.multiply(CollectionFeatures.getInstance().c(weight).reshape(shape(inSize)).repeat(outSize));
		}

		return jacobian.traverse(1).sum().reshape(axis.resultShape(func.getShape(), shape(target)));
	}

	/**
	 * Multiplies a Jacobian-shaped producer by an upstream gradient broadcast over
	 * the input dimension. The gradient is reshaped to {@code [outSize]}, traversed
	 * at axis 1, and repeated {@code inSize} times so each input position receives
	 * the corresponding output gradient for element-wise multiplication.
	 *
	 * @param p        the Jacobian producer shaped {@code [outSize, inSize]} traversed at axis 1
	 * @param gradient the upstream gradient producer
	 * @param inSize   the number of input elements (repeat count for broadcast)
	 * @return a {@link CollectionProducer} with the gradient broadcast and applied
	 */
	default CollectionProducer multiplyGradient(
			CollectionProducer p, Producer<PackedCollection> gradient, int inSize) {
		int outSize = shape(gradient).getTotalSize();
		return p.multiply(CollectionFeatures.getInstance().c(gradient).reshape(outSize).traverse(1).repeat(inSize));
	}
}
