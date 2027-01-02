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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Nameable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Default implementation of {@link BackPropagation} that uses automatic differentiation
 * to compute gradients and update learnable weights.
 *
 * <p>Given a forward operator (a {@link Factor} that maps input to output), this class
 * uses the operator's {@code delta} to compute:</p>
 * <ul>
 *   <li>The gradient with respect to the layer input ({@code δOut/δIn}), which is
 *       propagated upstream via the provided {@link Receptor}.</li>
 *   <li>The gradient with respect to each weight tensor ({@code δOut/δWeight}), which
 *       is applied to the weights via the corresponding {@link ParameterUpdate}.</li>
 * </ul>
 *
 * <p>Both gradients are the operator's {@link ReduceAxis#OUT output-reduced} delta weighted
 * by the upstream gradient, so an operator whose computations know their structure (a dense
 * layer's matrix multiply, for its weights and its input, at any width) never
 * forms its full Jacobian. Computations without a reduced delta contract their full
 * Jacobian instead.</p>
 *
 * <h2>Ownership</h2>
 * <p>Each {@link #propagate} allocates the collections its operations write gradients into: the
 * gradient with respect to the input, any weight gradient that must be stored before the weights
 * are updated, and those of the diagnostic mode. Each backward pass that is built has its own, so
 * passes compiled from the same layer never share them. Nothing else refers to them, so this
 * propagation owns them and {@link #destroy()} releases all of them. It is destroyed with the
 * {@link BackPropagationCell} that owns it, once the backward passes that run the operations are
 * no longer used (when the model the layer belongs to is destroyed). The weights, the upstream
 * gradient and the layer input belong to others and are never released here.</p>
 *
 * <p>{@link #enableDiagnosticGrad} adds the full input Jacobian to each backward pass, as further
 * assignments of the same operation, so that a profile of the pass shows it.</p>
 *
 * @see BackPropagation
 * @see BackPropagationCell
 * @author Michael Murray
 */
public class DefaultGradientPropagation implements BackPropagation, Learning, Nameable, CodeFeatures {

	/** When true, logs a message when the upstream receptor is null and gradients are skipped. */
	public static boolean verbose = false;

	/**
	 * When true (or when the environment variable {@code AR_DIAGNOSTIC_GRADIENT} is enabled), each
	 * backward pass also stores the full Jacobian of the layer with respect to its input and a copy
	 * of the upstream gradient. The input gradient itself is computed the same way either way.
	 */
	public static boolean enableDiagnosticGrad = SystemUtils.isEnabled("AR_DIAGNOSTIC_GRADIENT").orElse(false);

	/** The differentiable forward operator whose gradients are computed during back-propagation. */
	private final Factor<PackedCollection> operator;

	/** One update strategy per weight tensor; must be the same length as {@link #weights}. */
	private final ParameterUpdate<PackedCollection>[] updates;

	/** The learnable weight producers whose values are updated after each backward pass. */
	private final Producer<PackedCollection>[] weights;

	/**
	 * The collections allocated by the backward passes built so far to hold gradients, released
	 * by {@link #destroy()}; {@code null} once this propagation has been destroyed.
	 */
	@Owned private List<PackedCollection> gradients = new ArrayList<>();

	/** The human-readable name used for logging and operation metadata. */
	private String name;

	/**
	 * Creates a new gradient propagation strategy.
	 *
	 * @param name     a human-readable name used in logging and profiling
	 * @param operator the differentiable forward operator
	 * @param updates  one {@link ParameterUpdate} per weight tensor
	 * @param weights  the weight producers whose values are adjusted during training
	 * @throws IllegalArgumentException if {@code updates} and {@code weights} have different lengths
	 */
	protected DefaultGradientPropagation(String name,
										 Factor<PackedCollection> operator,
									     ParameterUpdate<PackedCollection>[] updates,
									     Producer<PackedCollection>[] weights) {
		setName(name);
		this.operator = operator;
		this.updates = updates;
		this.weights = weights;

		if (updates.length != weights.length) {
			throw new IllegalArgumentException();
		}
	}

	/** {@inheritDoc} */
	@Override
	public String getName() { return name; }

	/** {@inheritDoc} */
	@Override
	public void setName(String name) { this.name = name; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Sets the same update strategy for every weight tensor managed by this propagation.</p>
	 */
	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		Arrays.fill(updates, update);
	}

	/**
	 * Sets the update strategy for a single weight tensor by index.
	 *
	 * @param index  the zero-based index of the weight whose update strategy is being replaced
	 * @param update the new parameter update strategy
	 */
	public void setParameterUpdate(int index, ParameterUpdate<PackedCollection> update) {
		updates[index] = update;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Computes the input gradient ({@code δOut/δIn}) and all weight gradients
	 * ({@code δOut/δWeight_i}), applies the weight updates, and pushes the input
	 * gradient to {@code next} (if non-null).</p>
	 *
	 * <p>Every gradient is computed from the weights as the forward pass used them, before any
	 * of them is updated: the gradient of one weight may read another (the factors of a
	 * product of several weights, for instance), so updating each weight as soon as its
	 * gradient is known would differentiate the later weights at a point the forward pass
	 * never evaluated. The gradient of a later weight that
	 * {@link #readsEarlierWeight(Producer, Producer, int) may read the memory} of an earlier one
	 * is therefore stored first. Every other gradient is computed by its own update: the first
	 * weight's, as no weight has changed when it runs, and any gradient that reads none of the
	 * earlier weights, such as a dense layer's bias. A layer with a single weight, or with
	 * independent weight gradients, stores nothing.</p>
	 *
	 * <p>A weight that is {@link #isFrozen(int) frozen} when the backward pass is built is
	 * skipped entirely: no gradient is formed for it and its update is never applied.</p>
	 *
	 * @throws IllegalArgumentException if any entry in the updates array for a weight that is not
	 *                                  frozen is {@code null}
	 * @throws IllegalStateException if this propagation has been destroyed
	 */
	@Override
	public Supplier<Runnable> propagate(Producer<PackedCollection> gradient,
										Producer<PackedCollection> input,
										Receptor<PackedCollection> next) {
		boolean[] frozen = new boolean[weights.length];
		for (int i = 0; i < weights.length; i++) {
			frozen[i] = isFrozen(i);
			if (!frozen[i] && updates[i] == null) {
				throw new IllegalArgumentException("No ParameterUpdate for weights");
			}
		}

		if (next == null && verbose) {
			log("Gradient will not be computed for " + getName() +
					" because there is no provided Receptor");
		}

		TraversalPolicy shape = shape(input);

		Supplier<CollectionProducer> function = () -> (CollectionProducer) operator.getResultant(input);
		PackedCollection gradOut = next == null ? null : allocateGradient(shape);

		int inSize = shape.getTotalSize();
		int outSize = shape(gradient).getTotalSize();

		OperationList op = new OperationList("Gradient Propagation");

		if (next != null) {
			Producer<PackedCollection> deltaOutDeltaIn =
					function.get().delta(input, ReduceAxis.OUT, gradient).reshape(inSize).each();

			if (enableDiagnosticGrad) {
				PackedCollection gradIn = allocateGradient(shape(gradient));
				PackedCollection deltaOut = allocateGradient(shape(outSize, inSize)).traverse(1);
				Producer<PackedCollection> delta = function.get().delta(input).reshape(outSize, inSize).traverse(1);

				op.add(a(getName() + " delta", p(deltaOut), delta));
				op.add(a(getName() + " upstream gradient", traverseEach(p(gradIn)), traverseEach(gradient)));
			}

			op.add(a(getName() + " (\u03B4Out/\u03B4In)", traverseEach(p(gradOut)), deltaOutDeltaIn));
		}

		List<Supplier<Runnable>> weightUpdates = new ArrayList<>();

		for (int i = 0; i < weights.length; i++) {
			if (frozen[i]) continue;

			int weightSize = shape(weights[i]).getTotalSize();
			Producer<PackedCollection> weightFlat = reshape(shape(weightSize), weights[i]);

			Producer<PackedCollection> deltaOutDeltaWeight = weightGradient(gradient, input, i);

			if (readsEarlierWeight(deltaOutDeltaWeight, i)) {
				PackedCollection weightGradient = allocateGradient(shape(weightSize));
				op.add(a(getName() + " (\u03b4Out/\u03b4Weights " + i + ")",
						traverseEach(p(weightGradient)), deltaOutDeltaWeight));
				deltaOutDeltaWeight = traverseEach(p(weightGradient));
			}

			weightUpdates.add(updates[i].apply(getName(), weightFlat, deltaOutDeltaWeight));
		}

		weightUpdates.forEach(op::add);

		if (next != null) op.add(next.push(p(gradOut)));
		return op;
	}

	/**
	 * Allocates a collection to hold a gradient, released when this propagation is destroyed.
	 *
	 * @param shape the shape of the gradient
	 * @return a new collection owned by this propagation
	 * @throws IllegalStateException if this propagation has been destroyed
	 */
	private synchronized PackedCollection allocateGradient(TraversalPolicy shape) {
		if (gradients == null) {
			throw new IllegalStateException(getName() + " has been destroyed");
		}

		PackedCollection allocated = new PackedCollection(shape);
		gradients.add(allocated);
		return allocated;
	}

	/**
	 * Returns {@code true} if the gradient of the weight at {@code index}, formed by this
	 * propagation's operator for the given upstream gradient and input, may read the memory of
	 * any of the weights before it, whose updates are applied before that gradient would otherwise
	 * be evaluated. Such a gradient must be stored before any update runs; one that reads none of
	 * them (a dense layer's bias, whose gradient is the upstream gradient alone) is evaluated by
	 * its own update, as every value it reads is still the one the forward pass used.
	 *
	 * @param gradient the upstream gradient ({@code δLoss/δOut})
	 * @param input    the layer input
	 * @param index    the position of the weight in {@link #weights}
	 * @return {@code false} only if the gradient is known to read none of the earlier weights
	 */
	public boolean readsEarlierWeight(Producer<PackedCollection> gradient,
									  Producer<PackedCollection> input, int index) {
		return readsEarlierWeight(weightGradient(gradient, input, index), index);
	}

	/**
	 * Forms the gradient of the weight at {@code index}: the operator's
	 * {@link ReduceAxis#OUT output-reduced} delta with respect to that weight, weighted by the
	 * upstream gradient and flattened to the weight's total size.
	 *
	 * @param gradient the upstream gradient ({@code δLoss/δOut})
	 * @param input    the layer input
	 * @param index    the position of the weight in {@link #weights}
	 * @return the flattened {@code δOut/δWeight} of the weight at {@code index}
	 */
	private Producer<PackedCollection> weightGradient(Producer<PackedCollection> gradient,
													  Producer<PackedCollection> input, int index) {
		int weightSize = shape(weights[index]).getTotalSize();
		CollectionProducer function = (CollectionProducer) operator.getResultant(input);
		return function.delta(weights[index], ReduceAxis.OUT, gradient).reshape(weightSize).each();
	}

	/**
	 * Returns {@code true} if a gradient this propagation formed for the weight at {@code index}
	 * may read the memory of any earlier weight.
	 *
	 * <p>The memory each side holds is found by walking its process tree with
	 * {@link MemoryRegionList#providers(Process)}. When either walk is not
	 * {@link MemoryRegionList#isComplete() complete}, or an earlier weight exposes no region, the
	 * gradient may read memory the walk could not find, so it is taken to read the weight. An
	 * earlier weight that is {@link #isFrozen(int) frozen} is never updated, so reading it is
	 * harmless.</p>
	 *
	 * @param weightGradient the gradient of the weight at {@code index}, from {@link #weightGradient}
	 * @param index          the position of that weight in {@link #weights}
	 * @return {@code false} only if the gradient is known to read none of the earlier weights
	 */
	private boolean readsEarlierWeight(Producer<PackedCollection> weightGradient, int index) {
		if (index == 0) return false;

		MemoryRegionList reads = MemoryRegionList.providers(Process.asProcess(weightGradient));
		if (!reads.isComplete()) return true;

		for (int j = 0; j < index; j++) {
			if (isFrozen(j)) continue;
			if (reads.mayTouch(MemoryRegionList.providers(Process.asProcess(weights[j])))) return true;
		}

		return false;
	}

	/**
	 * Returns {@code true} if the weight at {@code index} is frozen: every region of memory its
	 * producer provides is either {@link MemoryData#isReadOnly() read-only}, as a weight mapped
	 * from a checkpoint is, and so can never be updated, or memory its {@link ParameterUpdate}
	 * is not {@link ParameterUpdate#isAppliedTo(MemoryData) applied to}, as the weights a
	 * {@link org.almostrealism.model.Model#freeze(java.util.Collection) model freezes} and every
	 * weight of a {@link ParameterUpdate#disabled() disabled} update are. A weight whose memory
	 * cannot be found by walking its producer with {@link MemoryRegionList#providers(Process)}
	 * is trainable.
	 *
	 * @param index the position of the weight in {@link #weights}
	 * @return whether no gradient is formed for the weight and it is never updated
	 */
	public boolean isFrozen(int index) {
		MemoryRegionList regions = MemoryRegionList.providers(Process.asProcess(weights[index]));
		ParameterUpdate<PackedCollection> update = updates[index];
		return regions.isComplete() && !regions.isEmpty() &&
				regions.getRegions().stream().allMatch(region -> ParameterUpdate.isFrozen(update, region));
	}

	/**
	 * Creates a gradient propagation strategy from a stream of weight producers.
	 *
	 * @param name     a human-readable name for logging and profiling
	 * @param operator the differentiable forward operator
	 * @param weights  a stream of weight producers to be updated during training
	 * @return a new {@code DefaultGradientPropagation} with no initial update strategy
	 */
	public static DefaultGradientPropagation create(String name,
													Factor<PackedCollection> operator,
												    Stream<Producer<PackedCollection>> weights) {
		return create(name, operator, weights.toArray(Producer[]::new));
	}

	/**
	 * Creates a gradient propagation strategy with no initial update strategy.
	 *
	 * <p>A {@link ParameterUpdate} must be assigned via {@link #setParameterUpdate} before
	 * the first backward pass.</p>
	 *
	 * @param name     a human-readable name for logging and profiling
	 * @param operator the differentiable forward operator
	 * @param weights  the weight producers to be updated during training
	 * @return a new {@code DefaultGradientPropagation}
	 */
	public static DefaultGradientPropagation create(String name,
													Factor<PackedCollection> operator,
													Producer<PackedCollection>... weights) {
		return create(name, operator, null, weights);
	}

	/**
	 * Creates a gradient propagation strategy with the given update strategy applied
	 * to all weights.
	 *
	 * @param name     a human-readable name for logging and profiling
	 * @param operator the differentiable forward operator
	 * @param update   the parameter update strategy to use for all weights, or {@code null}
	 *                 to defer assignment
	 * @param weights  the weight producers to be updated during training
	 * @return a new {@code DefaultGradientPropagation}
	 */
	public static DefaultGradientPropagation create(String name,
													Factor<PackedCollection> operator,
													ParameterUpdate<PackedCollection> update,
												    Producer<PackedCollection>... weights) {
		ParameterUpdate<PackedCollection>[] updates = new ParameterUpdate[weights.length];
		Arrays.fill(updates, update);

		return new DefaultGradientPropagation(name, operator, updates, weights);
	}
}
