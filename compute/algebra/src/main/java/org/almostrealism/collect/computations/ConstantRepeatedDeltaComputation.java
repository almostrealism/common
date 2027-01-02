/*
 * Copyright 2024 Michael Murray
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

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.CollectionVariable;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A specialized repeated computation that computes derivatives (deltas) for operations
 * with constant iteration counts in automatic differentiation scenarios.
 *
 * <p>This class extends {@link ConstantRepeatedProducerComputation} to implement delta
 * computation for repeated operations. It applies the chain rule across multiple iterations,
 * computing the gradient of a repeated computation with respect to a target producer.</p>
 *
 * <h2>Core Functionality</h2>
 * <p>The computation evaluates derivatives by:</p>
 * <ol>
 *   <li>Performing the base repeated computation over a fixed number of iterations</li>
 *   <li>At each iteration, computing the delta of the expression with respect to the target</li>
 *   <li>Accessing the target's gradient values for gradient composition</li>
 *   <li>Accumulating results across all iterations</li>
 * </ol>
 *
 * <h2>Shape Management</h2>
 * <p>The output shape is constructed by appending the target shape to the delta shape:</p>
 * <pre>
 * output_shape = delta_shape.append(target_shape)
 * </pre>
 * <p>This allows for proper gradient accumulation in multi-dimensional computations
 * where gradients need to be computed with respect to tensors of various shapes.</p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // The delta of a fixed-iteration computation with respect to one of its inputs
 * ConstantRepeatedProducerComputation computation = ...;
 * ConstantRepeatedDeltaComputation delta =
 *     new ConstantRepeatedDeltaComputation(computation, targetProducer);
 *
 * // Evaluate to get the gradient
 * PackedCollection gradient = delta.get().evaluate(inputs...);
 * }</pre>
 *
 * <h2>Integration with Automatic Differentiation</h2>
 * <p>This class is typically created by {@link ConstantRepeatedProducerComputation#delta(Producer)}
 * when computing derivatives of repeated operations. It ensures proper gradient flow through
 * iterative computations by maintaining the relationship between iteration indices and
 * gradient values.</p>
 *
 * @see ConstantRepeatedProducerComputation
 * @see TraversableDeltaComputation
 * @see org.almostrealism.collect.CollectionProducer#delta(Producer)
 *
 * @author Michael Murray
 */
public class ConstantRepeatedDeltaComputation extends ConstantRepeatedProducerComputation implements TraversableExpression<Double> {
	/** The shape of the target producer with respect to which the derivative is computed. */
	private final TraversalPolicy targetShape;

	/** The computation being differentiated, whose iteration step this delta differentiates. */
	private final ConstantRepeatedProducerComputation source;

	/** The target producer with respect to which the derivative is being computed. */
	private final Producer<?> target;

	/** The collection variable representing the target during scope preparation. */
	private CollectionVariable<?> targetVariable;

	/** Optional fallback expression for value retrieval when direct computation is not available. */
	private TraversableExpression<Double> fallback;

	/**
	 * Constructs the delta of the given fixed-iteration computation with respect to the target,
	 * over the same inputs, iteration count and memory length.
	 *
	 * @param source The computation to differentiate
	 * @param target The producer with respect to which the derivative is computed
	 */
	public ConstantRepeatedDeltaComputation(ConstantRepeatedProducerComputation source, Producer<?> target) {
		this(source, CollectionFeatures.getInstance().shape(target), target,
				source.getInputs().stream().skip(1).toArray(Producer[]::new));
	}

	/**
	 * Constructs the delta of the given computation over the given inputs. The output shape is
	 * the shape of the source followed by the shape of the target, allowing gradients to
	 * accumulate across the target's dimensions.
	 *
	 * @param source The computation to differentiate
	 * @param targetShape The shape of the target with respect to which delta is computed
	 * @param target The producer with respect to which the derivative is computed
	 * @param inputs The input producers of the source computation
	 */
	@SafeVarargs
	private ConstantRepeatedDeltaComputation(ConstantRepeatedProducerComputation source,
											 TraversalPolicy targetShape, Producer<?> target,
											 Producer<PackedCollection>... inputs) {
		super(null, source.getShape().append(targetShape), source.getMemLength(), source.count, inputs);
		this.targetShape = targetShape;
		this.source = source;
		this.target = target;
	}

	/**
	 * Sets a fallback traversable delta computation for value retrieval.
	 * The fallback is used when {@link #getValueAt(Expression)} is called,
	 * delegating to the fallback's implementation. This is useful for integrating
	 * with other delta computation strategies.
	 *
	 * <p>The fallback is added as a dependent lifecycle to ensure proper
	 * resource management and cleanup coordination.</p>
	 *
	 * @param fallback The fallback delta computation to use for value access
	 * @see #getValueAt(Expression)
	 */
	protected void setFallback(TraversableDeltaComputation fallback) {
		addDependentLifecycle(fallback);
		this.fallback = fallback;
	}



	/**
	 * Returns {@code null}: each gradient element is written by its iteration of the loop, so
	 * the output is not initialized before it.
	 *
	 * @param args  the traversable arguments
	 * @param index the position within the output block
	 * @return {@code null}
	 */
	@Override
	protected Expression<?> getInitialValue(TraversableExpression[] args, Expression index) {
		return null;
	}

	/**
	 * Prepares the scope for kernel compilation by setting up the target variable.
	 * This method obtains the {@link CollectionVariable} for the target producer,
	 * which will be used during expression evaluation to compute deltas.
	 *
	 * @param manager The scope input manager for handling argument preparation
	 * @param context The kernel structure context providing compilation information
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		super.prepareScope(manager, context);
		targetVariable = (CollectionVariable<?>) manager.argumentForInput().apply((Supplier) target);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also counts the argument obtained for the target, which is not an input of this
	 * computation.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		return (int) Math.min(Integer.MAX_VALUE, (long) super.getScopeArgumentCount(cap) + 1);
	}

	/**
	 * Resets the computation arguments and clears the target variable.
	 * This method should be called when argument values change to ensure
	 * subsequent evaluations use updated arguments.
	 */
	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		super.resetArguments(visited);
		targetVariable = null;
	}

	/**
	 * Generates the delta expression for the computation at the specified indices.
	 * This method takes the iteration step of the source computation, computes its delta
	 * with respect to the target variable, and retrieves the gradient value at the current
	 * position.
	 *
	 * <p>The delta computation follows this pattern:</p>
	 * <pre>
	 * result = source.step(args, localIndex).delta(target).getValueAt(kernelIndex * deltaSize + localIndex)
	 * </pre>
	 *
	 * @param args The traversable expressions representing input arguments
	 * @param globalIndex The global index in the overall computation space
	 * @param localIndex The local index within the current iteration
	 * @return An {@link Expression} representing the delta value at the specified position
	 */
	@Override
	protected Expression<?> getExpression(TraversableExpression[] args, Expression globalIndex, Expression localIndex) {
		CollectionExpression delta = source.getExpression(args, null, localIndex)
				.delta(targetVariable);

		// Each kernel instance owns one gradient batch of the delta's size, so the
		// position within the batch is addressed from the kernel index explicitly
		return delta.getValueAt(new KernelIndex()
				.multiply(delta.getShape().getSize())
				.add(localIndex.toInt()));
	}

	/**
	 * Retrieves the value at the specified multi-dimensional position.
	 * Converts the position coordinates to a linear index and delegates
	 * to {@link #getValueAt(Expression)}.
	 *
	 * @param pos Variable number of position coordinates
	 * @return An {@link Expression} representing the value at the specified position
	 * @see #getValueAt(Expression)
	 */
	@Override
	public Expression<Double> getValue(Expression... pos) {
		return getValueAt(getShape().index(pos));
	}

	/**
	 * Retrieves the value at the specified linear index.
	 * Delegates to the fallback delta computation if available, otherwise returns null.
	 *
	 * @param index The linear index position
	 * @return An {@link Expression} representing the value at the index,
	 *         or null if no fallback is set
	 * @see #setFallback(TraversableDeltaComputation)
	 */
	@Override
	public Expression<Double> getValueAt(Expression index) {
		return fallback == null ? null : fallback.getValueAt(index);
	}

	/**
	 * Computes the destination expression for writing delta results: each iteration writes
	 * its own element of the executing kernel's gradient block, at position
	 * {@code localIndex + offset} within that block.
	 *
	 * <p>The block itself is located by the parent implementation, which already offsets the
	 * output by {@code kernelIndex * out.length()}. No further offset derived from the kernel
	 * index may be added here: doing so counts the block offset twice, so every kernel but the
	 * first writes outside its block and the last ones write past the end of the output
	 * buffer, corrupting whatever memory follows it.</p>
	 *
	 * @param globalIndex The global index in the overall computation space
	 * @param localIndex The iteration index
	 * @param offset The offset within the memory block
	 * @return An {@link Expression} representing the destination memory location
	 */
	@Override
	protected Expression<?> getDestination(Expression<?> globalIndex, Expression<?> localIndex, Expression<?> offset) {
		return super.getDestination(globalIndex, localIndex, localIndex.add(offset));
	}

	/**
	 * Generates a new instance of this delta computation with updated child processes.
	 * This method creates a new computation with the same configuration but different
	 * input sources, which is essential for parallel processing and computation graph optimization.
	 *
	 * @param children The list of child processes to use as inputs for the new instance
	 * @return A new {@link ConstantRepeatedDeltaComputation} with the same configuration
	 *         but updated inputs from the child processes
	 */
	@Override
	public ConstantRepeatedDeltaComputation generate(List<Process<?, ?>> children) {
		return new ConstantRepeatedDeltaComputation(source, targetShape, target,
				children.stream().skip(1).toArray(Producer[]::new));
	}

	/**
	 * Extends the {@link RepeatedProducerComputation#signature() class-identified} signature with
	 * the signatures of the {@link #source} being differentiated and the {@link #target} it is
	 * differentiated with respect to, both of which determine this delta's loop body through
	 * {@link #getExpression(TraversableExpression[], Expression, Expression)} yet are invisible to
	 * the inherited signature: the source's own behaviour is not an input of this computation, and
	 * the target is obtained during scope preparation rather than passed as an input. Only the
	 * target <em>shape</em> reaches the inherited signature, through the appended output shape, so
	 * without these two components the gradients of two different sources — or of one source with
	 * respect to two same-shape targets — would share a signature and collide in the
	 * signature-keyed instruction cache.
	 *
	 * @return the signature including the source and target, or {@code null} when the base
	 *         signature or either component's signature is unavailable
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) return null;

		String sourceSignature = Signature.of(source);
		String targetSignature = getTargetSignature(target);
		if (sourceSignature == null || targetSignature == null) return null;

		return signature + "{source:" + sourceSignature + ",target:" + targetSignature + "}";
	}
}
