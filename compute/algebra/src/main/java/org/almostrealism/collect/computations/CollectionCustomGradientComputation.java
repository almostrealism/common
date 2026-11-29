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
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.UniformCollectionExpression;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The values of a forward producer, differentiated in reverse mode by a supplied rule: a custom
 * gradient.
 *
 * <p>The computation evaluates to exactly the values of its forward producer, element by element,
 * and its expression is the forward producer's own expression, so a kernel that embeds it computes
 * nothing it would not have computed for the forward producer itself. What it adds is the
 * derivative. The forward producer is a function of one producer, its source, and the
 * {@link ReduceAxis#OUT output-reduced} delta (the vector-Jacobian product of reverse-mode
 * differentiation) is taken through the source with the supplied rule instead of being derived
 * from the forward producer's graph:</p>
 * <pre>
 * gᵀ d(this)/dx  =  source.delta(x, OUT, vectorJacobianProduct(g))
 * </pre>
 * <p>The rule maps the weight of this computation's outputs, in the shape of this computation, to
 * the weight of the source's elements, in the shape of the source. Every other delta, the full
 * Jacobian and the {@link ReduceAxis#IN input-reduced} delta, is that of the forward producer, as
 * is the derivative of any consumer that differentiates its own expression as a whole
 * ({@link TraversableDeltaComputation}): the expression embedded there is the forward producer's,
 * so that path still differentiates the true function, only without the rule.</p>
 *
 * <p>This is for a composite computation whose derivative has a closed form far smaller than the
 * one the derivative rules produce from its graph. Normalization is the standard case: the
 * normalized value of a group reads the group's mean and variance, so differentiating its graph
 * differentiates through both reductions along every path that reaches the input, while the
 * closed form needs two reductions of the upstream gradient. The rule must be the true
 * vector-Jacobian product of the forward producer with respect to the source, and the forward
 * producer must depend on every target of differentiation only through the source; a rule that
 * is not makes the derivative depend on which path a consumer takes.</p>
 *
 * <p>Its shape is the shape of the forward producer, which it takes from the producer itself
 * rather than accepting one that would have to agree with it; a forward producer with no shape is
 * rejected.</p>
 *
 * @see org.almostrealism.collect.GradientFeatures#customGradient(Producer, Producer, UnaryOperator)
 *
 * @author Michael Murray
 */
public class CollectionCustomGradientComputation extends TraversableExpressionComputation {
	/** The producer the forward producer is a function of, through which deltas are taken. */
	private final Producer<PackedCollection> source;

	/** Maps the weight of this computation's outputs to the weight of the source's elements. */
	private final UnaryOperator<CollectionProducer> vectorJacobianProduct;

	/**
	 * Creates a custom gradient over the given forward producer, with the shape of that producer.
	 *
	 * @param forward               the producer whose values this computation passes through
	 * @param source                the producer that {@code forward} is a function of
	 * @param vectorJacobianProduct maps a weight in the shape of {@code forward} to the
	 *                              vector-Jacobian product of {@code forward} with respect to
	 *                              {@code source}, in the shape of {@code source}
	 * @throws IllegalArgumentException if {@code forward} or {@code source} does not have a shape
	 */
	public CollectionCustomGradientComputation(Producer<PackedCollection> forward,
											   Producer<PackedCollection> source,
											   UnaryOperator<CollectionProducer> vectorJacobianProduct) {
		super("customGradient", Shape.requireShape("Custom gradient", forward), forward);
		Shape.requireShape("Custom gradient source", source);
		this.source = source;
		this.vectorJacobianProduct = vectorJacobianProduct;
	}

	/**
	 * Returns the expression of the forward producer, unchanged.
	 *
	 * @param args the traversable arguments, where {@code args[1]} is the forward producer
	 * @return an expression with the value of the forward producer at every position
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		return new UniformCollectionExpression(getName(), getShape(), in -> in[0], args[1]);
	}

	/**
	 * Takes the {@link ReduceAxis#OUT output-reduced} delta through the source with the supplied
	 * vector-Jacobian product, weighting every output by one when there is no weight; every other
	 * delta is the forward producer's own.
	 *
	 * @param target the producer with respect to which to differentiate
	 * @param axis   the axis of the Jacobian to sum away
	 * @param weight the weight of each entry along that axis, or null to weight every entry by one
	 * @return the delta, in the shape of the axes that remain
	 */
	@Override
	protected CollectionProducer deltaDependent(Producer<?> target, ReduceAxis axis, Producer<PackedCollection> weight) {
		if (axis != ReduceAxis.OUT) {
			return c(getInputs().get(1)).delta(target, axis, weight);
		}

		CollectionProducer upstream = weight == null ? constant(getShape(), 1.0) : c(weight).reshape(getShape());
		CollectionProducer sourceWeight = vectorJacobianProduct.apply(upstream).reshape(shape(source));
		return c(source).delta(target, axis, sourceWeight);
	}

	/**
	 * Regenerates this custom gradient over new children, with the same source and rule, the
	 * shape of the regenerated forward producer, and this computation's postprocessor,
	 * description, short circuit and dependent lifecycles.
	 *
	 * @param children the child processes, where {@code children.get(1)} is the forward producer
	 * @return the regenerated custom gradient
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return new CollectionCustomGradientComputation((Producer<PackedCollection>) children.get(1),
						source, vectorJacobianProduct)
				.setPostprocessor(getPostprocessor())
				.setDescription(getDescription())
				.setShortCircuit(getShortCircuit())
				.addAllDependentLifecycles(getDependentLifecycles());
	}
}
