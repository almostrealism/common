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
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationWithInfo;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Nameable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * <p>Diagnostic flags ({@link #enableDiagnosticGrad}, {@link #enableDiagnosticWeight})
 * can be enabled to wrap operations in {@code OperationWithInfo} for profiling.</p>
 *
 * @see BackPropagation
 * @see BackPropagationCell
 * @author Michael Murray
 */
public class DefaultGradientPropagation implements BackPropagation, Learning, Nameable, CodeFeatures {

	/** When true, logs a message when the upstream receptor is null and gradients are skipped. */
	public static boolean verbose = false;

	/**
	 * When true, uses {@link io.almostrealism.compute.Process#optimized(Producer)} for the
	 * input-gradient evaluable in diagnostic mode.
	 */
	public static boolean enableOptimizedDiagnostics = false;

	/**
	 * When true (or when the environment variable {@code AR_DIAGNOSTIC_GRADIENT} is set),
	 * wraps the input-gradient computation in {@code OperationWithInfo} for profiling.
	 */
	public static boolean enableDiagnosticGrad = SystemUtils.isEnabled("AR_DIAGNOSTIC_GRADIENT").orElse(false);

	/** When true, wraps each weight-gradient computation in {@code OperationWithInfo} for profiling. */
	public static boolean enableDiagnosticWeight = false;

	/** The differentiable forward operator whose gradients are computed during back-propagation. */
	private final Factor<PackedCollection> operator;

	/** One update strategy per weight tensor; must be the same length as {@link #weights}. */
	private final ParameterUpdate<PackedCollection>[] updates;

	/** The learnable weight producers whose values are updated after each backward pass. */
	private final Producer<PackedCollection>[] weights;

	/**
	 * The operands of the operator other than its input, each with the receptor its gradient is sent
	 * to; see {@link #addOperand(Producer, Receptor)}.
	 */
	private final Map<Producer<PackedCollection>, Receptor<PackedCollection>> operands = new LinkedHashMap<>();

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
	 * Adds an operand of the operator besides its input, such as the output of the auxiliary branch
	 * a composed layer combines with its input. One propagation differentiates the operator for all
	 * of its operands, so whatever else the operator reads (a weight, or a captured value) is
	 * differentiated once, however many operands there are.
	 *
	 * @param operand the operand, as the operator reads it
	 * @param next    receives the gradient of the operand
	 */
	public void addOperand(Producer<PackedCollection> operand, Receptor<PackedCollection> next) {
		operands.put(operand, next);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Computes the input gradient ({@code δOut/δIn}) and all weight gradients
	 * ({@code δOut/δWeight_i}), applies the weight updates, and pushes the input
	 * gradient to {@code next} (if non-null). The gradient of each other
	 * {@link #addOperand(Producer, Receptor) operand} is computed along with that of the input and
	 * pushed to the operand's own receptor just before it.</p>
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
	 * <p>The gradient of each {@link BackwardPass#capturesReadBy(Producer) captured value} the operator
	 * reads is added to its {@link CapturedGradientCell cell}, also before any weight is updated.</p>
	 *
	 * <p>A weight that is {@link #isFrozen(int) frozen} when the backward pass is built is
	 * skipped entirely: no gradient is formed for it and its update is never applied.</p>
	 *
	 * @throws IllegalArgumentException if any entry in the updates array for a weight that is not
	 *                                  frozen is {@code null}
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
		PackedCollection gradIn = new PackedCollection(shape(gradient));
		PackedCollection gradOut = next == null ? null : new PackedCollection(shape);

		int inSize = shape.getTotalSize();
		int outSize = shape(gradient).getTotalSize();

		OperationList op = new OperationList("Gradient Propagation");

		if (next != null) {
			Producer<PackedCollection> deltaOutDeltaIn = gradientOf(function.get(), input, gradient);

			if (enableDiagnosticGrad) {
				PackedCollection deltaOut = new PackedCollection(shape(outSize, inSize)).traverse(1);
				Producer<PackedCollection> delta = function.get().delta(input).reshape(outSize, inSize).traverse(1);

				op.add(OperationWithInfo.of(new OperationMetadata(getName() + " delta", getName() + " (\u03B4Out/\u03B4In)"), () -> {
					Evaluable<PackedCollection> d = delta.get();
					Evaluable<PackedCollection> grad = enableOptimizedDiagnostics ?
							(Evaluable) Process.optimized(deltaOutDeltaIn).get() : deltaOutDeltaIn.get();
					Evaluable<PackedCollection> inputGrad = gradient.get();

					return () -> {
						d.into(deltaOut).evaluate();
						inputGrad.into(gradIn).evaluate();
						grad.into(gradOut).evaluate();
						// deltaOut.print(r -> log(name + " delta:\n" + r));
					};
				}));
			} else {
				op.add(a(getName() + " (\u03B4Out/\u03B4In)", traverseEach(p(gradOut)), deltaOutDeltaIn));
			}
		}

		List<Supplier<Runnable>> operandPushes = new ArrayList<>();
		operands.forEach((operand, receptor) -> {
			// Like gradIn/gradOut this buffer has no owner yet; tracked by the tracker task "Give the
			// gradient buffers of DefaultGradientPropagation an owner that releases them"
			PackedCollection operandGradient = new PackedCollection(shape(operand));
			op.add(a(getName() + " (\u03B4Out/\u03B4Operand)", traverseEach(p(operandGradient)),
					gradientOf(function.get(), operand, gradient)));
			operandPushes.add(receptor.push(p(operandGradient)));
		});

		for (CapturedGradientCell capture : BackwardPass.capturesReadBy(function.get())) {
			op.add(capture.pushGradientOf(function.get(), gradient));
		}

		List<Supplier<Runnable>> weightUpdates = new ArrayList<>();

		for (int i = 0; i < weights.length; i++) {
			if (frozen[i]) continue;

			int weightSize = shape(weights[i]).getTotalSize();
			Producer<PackedCollection> weightFlat = reshape(shape(weightSize), weights[i]);

			Producer<PackedCollection> deltaOutDeltaWeight = weightGradient(gradient, input, i);

			if (readsEarlierWeight(deltaOutDeltaWeight, i)) {
				PackedCollection weightGradient = new PackedCollection(shape(weightSize));
				op.add(a(getName() + " (\u03b4Out/\u03b4Weights " + i + ")",
						traverseEach(p(weightGradient)), deltaOutDeltaWeight));
				deltaOutDeltaWeight = traverseEach(p(weightGradient));
			}

			weightUpdates.add(updates[i].apply(getName(), weightFlat, deltaOutDeltaWeight));
		}

		for (int i = 0; i < weightUpdates.size(); i++) {
			Supplier<Runnable> weightUpdateAssignment = weightUpdates.get(i);

			if (enableDiagnosticWeight) {
				op.add(OperationWithInfo.of(new OperationMetadata(getName() + " weights " + i, getName() + " (\u0394 weights)"),() -> {
					Runnable wua = weightUpdateAssignment.get();

					return () -> {
						wua.run();
					};
				}));
			} else {
				op.add(weightUpdateAssignment);
			}
		}

		operandPushes.forEach(op::add);
		if (next != null) op.add(next.push(p(gradOut)));
		return op;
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
	 * Forms the gradient of one value a computation reads: the computation's
	 * {@link ReduceAxis#OUT output-reduced} delta with respect to that value, weighted by the
	 * gradient of the computation and flattened to the value's total size. The gradients of inputs,
	 * other operands, weights and captured values are all formed here.
	 *
	 * @param function the computation
	 * @param target   the value to differentiate with respect to
	 * @param gradient the gradient of {@code function}
	 * @return the flattened gradient of {@code target}
	 */
	static Producer<PackedCollection> gradientOf(CollectionProducer function, Producer<PackedCollection> target,
												 Producer<PackedCollection> gradient) {
		int size = CollectionFeatures.getInstance().shape(target).getTotalSize();
		return function.delta(target, ReduceAxis.OUT, gradient).reshape(size).each();
	}

	/**
	 * Forms the {@link #gradientOf(CollectionProducer, Producer, Producer) gradient} of the weight
	 * at {@code index}.
	 *
	 * @param gradient the upstream gradient ({@code δLoss/δOut})
	 * @param input    the layer input
	 * @param index    the position of the weight in {@link #weights}
	 * @return the flattened {@code δOut/δWeight} of the weight at {@code index}
	 */
	private Producer<PackedCollection> weightGradient(Producer<PackedCollection> gradient,
													  Producer<PackedCollection> input, int index) {
		return gradientOf((CollectionProducer) operator.getResultant(input), weights[index], gradient);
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

			MemoryRegionList weight = MemoryRegionList.providers(Process.asProcess(weights[j]));
			if (!weight.isComplete() || weight.isEmpty() || reads.overlaps(weight)) return true;
		}

		return false;
	}

	/**
	 * Returns {@code true} if the weight at {@code index} is frozen: every region of memory its
	 * producer provides is either {@link MemoryData#isReadOnly() read-only}, as a weight mapped
	 * from a checkpoint is, and so can never be updated, or memory its {@link ParameterUpdate}
	 * is not {@link ParameterUpdate#isAppliedTo(MemoryData) applied to}, as the weights a
	 * {@link org.almostrealism.model.Model#freeze(java.util.Collection) model freezes} are. A
	 * weight whose memory cannot be found by walking its producer with
	 * {@link MemoryRegionList#providers(Process)} is trainable.
	 *
	 * @param index the position of the weight in {@link #weights}
	 * @return whether no gradient is formed for the weight and it is never updated
	 */
	public boolean isFrozen(int index) {
		MemoryRegionList regions = MemoryRegionList.providers(Process.asProcess(weights[index]));
		ParameterUpdate<PackedCollection> update = updates[index];
		return regions.isComplete() && !regions.isEmpty() &&
				regions.getRegions().stream().allMatch(region ->
						region.isReadOnly() || (update != null && !update.isAppliedTo(region)));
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
