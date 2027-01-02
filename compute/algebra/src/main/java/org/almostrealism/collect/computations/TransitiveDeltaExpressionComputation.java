/*
 * Copyright 2025 Michael Murray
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
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Abstract base class for computations that support transitive delta (derivative) propagation
 * through their arguments in automatic differentiation scenarios.
 *
 * <p>This class extends {@link TraversableExpressionComputation} to provide specialized behavior
 * for computations where gradient information needs to flow through multiple input arguments.
 * It implements transitive differentiation by automatically propagating delta computations
 * to selected input arguments based on the {@link #isTransitiveArgumentIndex(int)} predicate.</p>
 *
 * <h2>Transitive Differentiation</h2>
 * <p>When computing the derivative of a computation with respect to a target, transitive delta
 * computations apply the chain rule across all transitive argument indices. For each transitive
 * argument, the delta is computed and the overall result is the composition of these deltas.</p>
 *
 * <p>For example, if a computation {@code f(x, y, z)} has transitive arguments {@code x} and {@code y},
 * then {@code delta(f, target)} computes:</p>
 * <pre>
 * df/dtarget = f(dx/dtarget, dy/dtarget, z)
 * </pre>
 *
 * <h2>Key Features</h2>
 * <ul>
 *   <li><strong>Automatic Chain Rule:</strong> Automatically applies chain rule to transitive arguments</li>
 *   <li><strong>Algebraic Properties:</strong> Preserves algebraic properties (zero, diagonal, identity) from inputs</li>
 *   <li><strong>Kernel Optimization:</strong> Supports atomic kernel generation via {@link #enableAtomicKernel}</li>
 *   <li><strong>Diagonal Scalar Extraction:</strong> Can extract scalar values from diagonal matrix operations</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <p>Subclasses typically override {@link #isTransitiveArgumentIndex(int)} to specify which
 * arguments should have transitive delta propagation:</p>
 * <pre>{@code
 * public class MyDeltaComputation extends TransitiveDeltaExpressionComputation<PackedCollection> {
 *     @Override
 *     protected boolean isTransitiveArgumentIndex(int index) {
 *         return index == 1 || index == 2; // Apply delta to first two arguments
 *     }
 *
 *     @Override
 *     protected CollectionExpression getExpression(TraversableExpression... args) {
 *         // Define computation expression
 *         return ...;
 *     }
 * }
 * }</pre>
 *
 * @see TraversableExpressionComputation
 * @see org.almostrealism.collect.CollectionProducer#delta(Producer)
 * @see #delta(Producer)
 * @see #isTransitiveArgumentIndex(int)
 *
 * @author Michael Murray
 */
public abstract class TransitiveDeltaExpressionComputation
												extends TraversableExpressionComputation {
	/**
	 * Global flag enabling atomic kernel generation for transitive delta computations.
	 * When enabled, computations with fixed counts can generate single atomic kernels
	 * instead of relative output kernels, potentially improving performance through
	 * better optimization opportunities.
	 *
	 * @see #isOutputRelative()
	 */
	public static final boolean enableAtomicKernel = true;

	/**
	 * Whether every input of this computation is zero, once {@link #isZero()} has determined it,
	 * or {@code null} before then. Setting the inputs clears it. Like
	 * {@link TraversableExpressionComputation#isConstant()}, the answer can be kept because the
	 * graph beneath a computation is fixed when it is constructed.
	 */
	private volatile Boolean zeroInputs;

	/**
	 * Whether every input of this computation is diagonal for each width {@link #isDiagonal(int)}
	 * has been asked about, or {@code null} before then. Setting the inputs clears it.
	 */
	private volatile Map<Integer, Boolean> diagonalInputs;

	/**
	 * Constructs a new transitive delta expression computation with the specified parameters.
	 *
	 * @param name The name of this computation, used for debugging and code generation
	 * @param shape The {@link TraversalPolicy} defining the output shape and traversal pattern
	 * @param arguments Variable number of input {@link Producer} arguments providing the data collections
	 */
	protected TransitiveDeltaExpressionComputation(String name, TraversalPolicy shape,
												   Producer<PackedCollection>... arguments) {
		super(name, shape, arguments);
	}

	/**
	 * Determines whether this computation uses relative output positioning.
	 * Relative output is disabled when atomic kernel generation is enabled AND
	 * the computation has a fixed count, allowing for more optimized single-kernel execution.
	 *
	 * @return {@code false} if atomic kernels are enabled and count is fixed,
	 *         {@code true} otherwise for relative output positioning
	 * @see #enableAtomicKernel
	 * @see CollectionProducerComputationAdapter#isOutputRelative()
	 */
	@Override
	public boolean isOutputRelative() {
		return !enableAtomicKernel || !isFixedCount();
	}

	/**
	 * Checks whether this computation always produces zero values.
	 * A transitive delta computation is zero if either the base implementation
	 * determines it's zero, or if all child arguments (excluding the destination)
	 * are algebraically zero. The inputs are asked once, until they are set again.
	 *
	 * @return {@code true} if this computation produces only zero values, {@code false} otherwise
	 * @see Algebraic#isZero()
	 */
	@Override
	public boolean isZero() {
		if (super.isZero()) return true;

		Boolean zero = zeroInputs;

		if (zero == null) {
			zero = getInputs().stream().skip(1).allMatch(Algebraic::isZero);
			zeroInputs = zero;
		}

		return zero;
	}

	/** {@inheritDoc} Forgets the algebraic properties of the previous inputs. */
	@Override
	protected void setInputs(List<Producer<PackedCollection>> inputs) {
		super.setInputs(inputs);
		zeroInputs = null;
		diagonalInputs = null;
	}

	/**
	 * Checks whether this computation represents a diagonal matrix operation of the specified width.
	 * A transitive delta computation is diagonal if it represents an identity matrix or if all
	 * child arguments (excluding the destination) are diagonal. The inputs are asked once for each
	 * width, until they are set again.
	 *
	 * @param width The width of the target diagonal matrix
	 * @return {@code true} if this computation represents a diagonal matrix, {@code false} otherwise
	 * @see Algebraic#isDiagonal(int)
	 */
	@Override
	public boolean isDiagonal(int width) {
		if (isIdentity(width)) return true;

		Map<Integer, Boolean> known = diagonalInputs;
		if (known == null) diagonalInputs = known = new ConcurrentHashMap<>();

		Boolean diagonal = known.get(width);

		if (diagonal == null) {
			diagonal = getInputs().stream().skip(1).allMatch(p -> Algebraic.isDiagonal(width, p));
			known.put(width, diagonal);
		}

		return diagonal;
	}

	/**
	 * Attempts to extract a scalar computation that represents the diagonal elements of this
	 * computation when viewed as a diagonal matrix operation.
	 *
	 * <p>This method extracts diagonal scalars from all child arguments and combines them
	 * using the same computation structure. If all children successfully produce diagonal scalars,
	 * a new computation is generated that operates on those scalars. Otherwise, delegates to
	 * the parent implementation.</p>
	 *
	 * @param width The width of the target diagonal matrix
	 * @return An {@link Optional} containing the scalar computation if extraction is successful,
	 *         or empty if the computation is not diagonal or scalar extraction fails
	 * @see Algebraic#getDiagonalScalar(int)
	 */
	@Override
	public Optional<Computable> getDiagonalScalar(int width) {
		List<Process<?, ?>> scalars = isDiagonal(width) ? getInputs().stream().skip(1)
				.map(p -> Algebraic.getDiagonalScalar(width, p))
				.filter(Optional::isPresent)
				.map(Optional::get)
				.filter(c -> c instanceof Process)
				.map(c -> (Process<?, ?>) c)
				.collect(Collectors.toList()) : Collections.emptyList();
		if (scalars.size() != getChildren().size() - 1) {
			return super.getDiagonalScalar(width);
		}

		List<Process<?, ?>> operands = new ArrayList<>();
		operands.add(null);
		operands.addAll(scalars);
		return Optional.of(generateDerived(operands));
	}

	/**
	 * Determines whether the argument at the specified index should have transitive
	 * delta propagation applied during automatic differentiation.
	 *
	 * <p>By default, all arguments except the destination (index 0) are considered
	 * transitive, meaning gradients will be computed and propagated through them.
	 * Subclasses can override this method to customize which arguments participate
	 * in transitive differentiation.</p>
	 *
	 * <p>For example, some operations may have constant parameters that should not
	 * have gradients computed, and can return {@code false} for those indices.</p>
	 *
	 * @param index The argument index to check (0 is the destination, 1+ are inputs)
	 * @return {@code true} if gradients should be computed for this argument,
	 *         {@code false} otherwise
	 * @see #delta(Producer)
	 */
	protected boolean isTransitiveArgumentIndex(int index) {
		return index > 0;
	}

	/**
	 * Computes the derivative (delta) of this computation with respect to the specified target
	 * using transitive delta propagation through the arguments.
	 *
	 * <p>This method implements automatic differentiation by applying the chain rule across
	 * all transitive arguments. For each argument marked as transitive by
	 * {@link #isTransitiveArgumentIndex(int)}, the delta is computed with respect to the target,
	 * and the overall result is the composition of these deltas.</p>
	 *
	 * <h3>Computation Process</h3>
	 * <ol>
	 *   <li>Is reached when no identity, elementwise or chain rule case applies
	 *       (see {@link #deltaDependent})</li>
	 *   <li>Validates that all operands are {@link CollectionProducer}s with fixed counts</li>
	 *   <li>For each operand:
	 *     <ul>
	 *       <li>If the operand is at a transitive index, computes {@code operand.delta(target)}</li>
	 *       <li>Otherwise, uses the operand unchanged</li>
	 *     </ul>
	 *   </li>
	 *   <li>Generates a new computation with the delta operands</li>
	 *   <li>Reshapes the result to append the target shape dimensions</li>
	 * </ol>
	 *
	 * <h3>Example</h3>
	 * <p>For a computation {@code f(x, y)} where both arguments are transitive:</p>
	 * <pre>
	 * df/dw = f(dx/dw, dy/dw)
	 * </pre>
	 *
	 * <p>The result shape is {@code [original_shape..., target_shape...]}, enabling
	 * proper gradient accumulation in backpropagation.</p>
	 *
	 * @param target The {@link Producer} with respect to which the derivative should be computed
	 * @return A {@link CollectionProducer} that computes the derivative of this computation
	 *         with respect to the target, reshaped to include the target dimensions
	 * @throws IllegalStateException if transitive delta is not supported for variable count operands
	 * @see #isTransitiveArgumentIndex(int)
	 * @see #deltaDependent
	 * @see org.almostrealism.collect.CollectionProducer#reshape(TraversalPolicy)
	 */
	@Override
	protected CollectionProducer deltaMatrix(Producer<?> target) {
		TraversalPolicy targetShape = shape(target);

		List<CollectionProducer> operands = List.of(
				getChildren().stream().skip(1)
						.filter(p -> p instanceof CollectionProducer)
						.toArray(CollectionProducer[]::new));

		boolean supported = true;

		if (operands.size() != getChildren().size() - 1) {
			supported = false;
		} else if (operands.stream().anyMatch(o -> !o.isFixedCount())) {
			warn("Transitive delta not implemented for variable count operands");
			supported = false;
		}

		if (!supported) {
			return super.deltaMatrix(target);
		}

		List<Process<?, ?>> deltas = new ArrayList<>();
		deltas.add(null);
		boolean zero = true;

		for (int i = 0; i < operands.size(); i++) {
			if (isTransitiveArgumentIndex(i + 1)) {
				CollectionProducer delta = operands.get(i).delta(target);
				zero = zero && Algebraic.isZero(delta);
				deltas.add((Process) delta);
			} else {
				deltas.add((Process) deltaOperand(operands.get(i), targetShape));
			}
		}

		// Linear in the transitive arguments, so their zero deltas give a zero Jacobian
		if (zero) return zeros(getShape().append(targetShape));

		return generateDerived(deltas).reshape(getShape().append(targetShape));
	}

	/**
	 * Returns the form in which an argument that is not {@link #isTransitiveArgumentIndex
	 * transitive} takes part in the {@link #deltaMatrix Jacobian}, whose other operands are the
	 * derivatives of the transitive arguments and carry the target's dimensions after those of
	 * the output. This default leaves the argument unchanged; a computation whose arguments are
	 * read element by element alongside the transitive ones overrides it to repeat each element
	 * over the target, so the element of the Jacobian at output position {@code i} reads the
	 * argument at {@code i}.
	 *
	 * @param operand     the argument
	 * @param targetShape the shape of the target of the derivative
	 * @return the argument as an operand of the Jacobian
	 */
	protected CollectionProducer deltaOperand(CollectionProducer operand, TraversalPolicy targetShape) {
		return operand;
	}

	/**
	 * This computation is linear in its transitive arguments, so its
	 * {@link ReduceAxis#IN input-reduced} delta (the Jacobian-vector product) is this
	 * computation applied to the input-reduced deltas of those arguments, with every other
	 * argument unchanged. The output-reduced delta depends on how each argument is laid
	 * out in the output, which subclasses that know it provide; otherwise the general
	 * implementation is used.
	 */
	@Override
	protected CollectionProducer deltaDependent(Producer<?> target, ReduceAxis axis, Producer<PackedCollection> weight) {
		if (axis != ReduceAxis.IN) {
			return super.deltaDependent(target, axis, weight);
		}

		List<Process<?, ?>> tangents = new ArrayList<>();
		tangents.add(null);

		List<Producer<PackedCollection>> inputs = getInputs();
		for (int i = 1; i < inputs.size(); i++) {
			Producer<PackedCollection> child = inputs.get(i);

			if (!isTransitiveArgumentIndex(i)) {
				tangents.add((Process<?, ?>) child);
			} else if (child instanceof CollectionProducer && ((CollectionProducer) child).isFixedCount()) {
				tangents.add((Process) ((CollectionProducer) child).delta(target, axis, weight));
			} else {
				return super.deltaDependent(target, axis, weight);
			}
		}

		return generateDerived(tangents);
	}

	/**
	 * Generates a computation of the same kind as this one over operands that are derived from
	 * this computation's inputs (their derivatives, tangents or diagonal scalars) rather than
	 * optimized replacements for them. Such operands generally have different shapes than the
	 * inputs, so the output shape of the result is determined by the operands rather than taken
	 * from this computation.
	 *
	 * <p>{@link #generate(List)} is the method the optimizer uses to rebuild this computation
	 * from optimized inputs. This default implementation delegates to it, which is correct for
	 * any computation whose {@link #generate(List)} derives its shape from the children it is
	 * given. A subclass whose {@link #generate(List)} preserves its own shape overrides this
	 * method to derive the shape from the operands instead.</p>
	 *
	 * @param operands the operands, where index 0 is the destination placeholder
	 * @return the new computation
	 */
	protected CollectionProducerParallelProcess generateDerived(List<Process<?, ?>> operands) {
		return generate(operands);
	}
}
