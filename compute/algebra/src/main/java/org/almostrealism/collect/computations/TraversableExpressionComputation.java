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

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.scope.ExpressionCache;
import io.almostrealism.sequence.Index;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.HardwareFeatures;

import java.util.List;

/**
 * A {@link TraversableExpressionComputation} provides a framework for computations that operate on
 * multi-dimensional collections using traversable expressions. This abstract class serves as a base
 * for computations that process data by applying mathematical expressions across collection elements
 * in a structured, multi-dimensional manner.
 * 
 * <p>The computation works by:
 * <ul>
 *   <li>Accepting input collections with defined {@link TraversalPolicy} shapes</li>
 *   <li>Transforming inputs into {@link TraversableExpression} objects that represent the data traversal</li>
 *   <li>Applying an expression function to generate {@link CollectionExpression} results</li>
 *   <li>Supporting automatic differentiation of its expression</li>
 * </ul>
 * 
 * <h3>Usage Examples</h3>
 * 
 * <p><strong>Basic Pair Sum Example:</strong>
 * <pre>{@code
 * // Create a computation that sums pairs of elements from a 2D collection
 * TraversalPolicy inputShape = shape(3, 2);  // 3 rows, 2 columns
 * TraversalPolicy outputShape = shape(3, 1); // 3 rows, 1 column (sums)
 * 
 * DefaultTraversableExpressionComputation<PackedCollection> pairSum =
 *     new DefaultTraversableExpressionComputation<>(
 *         "pairSum", 
 *         outputShape,
 *         (args) -> DefaultCollectionExpression.create(outputShape,
 *             idx -> Sum.of(
 *                 args[1].getValueAt(new IntegerConstant(0)),
 *                 args[1].getValueAt(new IntegerConstant(1)))),
 *         inputProducer);
 * 
 * PackedCollection result = pairSum.get().evaluate();
 * }</pre>
 * 
 * <p><strong>Element-wise Mathematical Operations:</strong>
 * <pre>{@code
 * // Square each element in a collection
 * DefaultTraversableExpressionComputation<PackedCollection> square =
 *     new DefaultTraversableExpressionComputation<>(
 *         "square", 
 *         inputShape,
 *         (args) -> DefaultCollectionExpression.create(inputShape,
 *             idx -> Product.of(
 *                 args[1].getValueAt(IntegerConstant.ZERO),
 *                 args[1].getValueAt(IntegerConstant.ZERO))),
 *         inputProducer);
 * }</pre>
 * 
 * <h3>Key Features</h3>
 * <ul>
 *   <li><strong>Multi-dimensional Support:</strong> Handles collections with arbitrary dimensions</li>
 *   <li><strong>Traversal Control:</strong> Uses {@link TraversalPolicy} to define data access patterns</li>
 *   <li><strong>Expression-based:</strong> Leverages mathematical expressions for computation logic</li>
 *   <li><strong>Differentiation Support:</strong> Differentiates its own expression when the chain rule does not apply</li>
 *   <li><strong>GPU Acceleration:</strong> Compiles to hardware-accelerated kernels when possible</li>
 * </ul>
 * 
 * <p>Implementations must provide the {@link #getExpression(TraversableExpression...)} method
 * which defines how to transform input traversable expressions into a collection expression
 * that represents the desired computation.
 * 
 * @see DefaultTraversableExpressionComputation
 * @see TraversalPolicy
 * @see TraversableExpression
 * @see CollectionExpression
 *
 * @author Michael Murray
 */
public abstract class TraversableExpressionComputation
		extends CollectionProducerComputationAdapter implements HardwareFeatures {

	/**
	 * Whether every input of this computation is constant, once {@link #isConstant()} has
	 * determined it, or {@code null} before then. Setting the inputs clears it.
	 *
	 * <p>The answer depends on the whole graph beneath this computation, and it can be kept here
	 * because that graph does not change: a computation is given its inputs when it is
	 * constructed, before anything can read it, and whether a leaf is constant is decided by its
	 * type and the value it was built with. A computation that changed the inputs of a node
	 * beneath an existing reader would have to clear this answer in that reader as well.</p>
	 */
	private volatile Boolean constantInputs;

	/**
	 * Constructs a new TraversableExpressionComputation.
	 *
	 * @param name The name of this computation, used for debugging and identification.
	 *             If null, a warning will be logged.
	 * @param shape The {@link TraversalPolicy} defining the output shape and traversal pattern.
	 *              This determines how the output collection is structured and accessed.
	 * @param args Variable number of input suppliers that provide evaluable collections.
	 *             These represent the inputs to the computation and will be transformed
	 *             into traversable expressions.
	 */
	@SafeVarargs
	public TraversableExpressionComputation(String name, TraversalPolicy shape,
											Producer<PackedCollection>... args) {
		super(name, shape, validateArgs(args));

		if (name == null) {
			warn("Name is null for " + getClass().getSimpleName());
		}
	}

	/**
	 * Defines the mathematical expression to be applied to the input traversable expressions.
	 * This is the core method that subclasses must implement to define their specific computation logic.
	 * 
	 * <p>The method receives an array of {@link TraversableExpression} objects representing the inputs
	 * that have been processed according to the computation's traversal policy. It should return
	 * a {@link CollectionExpression} that represents the mathematical operation to be performed.
	 * 
	 * <p><strong>Example Implementation:</strong>
	 * <pre>{@code
	 * @Override
	 * protected CollectionExpression getExpression(TraversableExpression... args) {
	 *     // For a sum operation: add the first two elements from each input
	 *     return DefaultCollectionExpression.create(getShape(),
	 *         idx -> Sum.of(
	 *             args[1].getValueAt(new IntegerConstant(0)),
	 *             args[1].getValueAt(new IntegerConstant(1))));
	 * }
	 * }</pre>
	 * 
	 * @param args Array of {@link TraversableExpression} objects representing the inputs.
	 *             The first element (args[0]) is typically the destination, while subsequent
	 *             elements (args[1], args[2], ...) are the actual input data expressions.
	 * @return A {@link CollectionExpression} representing the mathematical operation to be performed
	 */
	protected abstract CollectionExpression getExpression(TraversableExpression... args);

	/**
	 * Determines whether the output is relative to the traversal axis.
	 * Returns true if the output depends on the current position in the traversal,
	 * false if it produces fixed-count output regardless of position.
	 * 
	 * @return true if output is relative to traversal position, false for fixed count output
	 */
	@Override
	protected boolean isOutputRelative() { return !isFixedCount(); }

	/**
	 * Checks if this computation produces constant values.
	 * A computation is considered constant if all its inputs (excluding the first destination input)
	 * are constant. This information is used for optimization purposes.
	 *
	 * <p>Like {@link #isFixedCount()}, whether an input is constant is decided by what it is built
	 * from, so it is determined on the first call and remembered until the inputs are set again.
	 * It is asked while graphs are constructed and optimized, and an answer that walked the graph
	 * below this computation every time would follow every path through it.</p>
	 *
	 * @return true if all input computations are constant, false otherwise
	 */
	@Override
	public boolean isConstant() {
		Boolean constant = constantInputs;

		if (constant == null) {
			constant = getInputs().stream().skip(1)
					.allMatch(c -> c instanceof Computable && c.isConstant());
			constantInputs = constant;
		}

		return constant;
	}

	/** {@inheritDoc} Forgets whether the previous inputs were all constant. */
	@Override
	protected void setInputs(List<Producer<PackedCollection>> inputs) {
		super.setInputs(inputs);
		constantInputs = null;
	}

	/**
	 * Element-count threshold above which a {@link #isMaterializableConstant() materializable
	 * constant} expression is isolated into its own kernel by
	 * {@link #isIsolationTarget(ProcessContext)}. Constants at or below it stay inline.
	 *
	 * <p>Relocating this boundary off this core base class into a hardware or configuration
	 * setting read once would be a cleaner home for it than a constant here; that is left as a
	 * future improvement.</p>
	 */
	public static final long isolationConstantSizeThreshold = 1L << 15;

	/**
	 * Determines whether this computation should be isolated into its own kernel.
	 *
	 * <p>Beyond the compute-requirement rule inherited from the supertype, a large
	 * {@link #isMaterializableConstant() materializable constant} expression is an isolation
	 * target (when {@link #isIsolationPermitted() isolation is permitted}). A constant has no runtime inputs,
	 * so the optimizer can evaluate it once into a buffer and every consumer reads that buffer.
	 * Without isolation a consumer that reads the expression by a runtime index — an indexed
	 * gather {@code c(shape, collection, index)} — inlines the whole closed-form computation once
	 * per gathered element, and the generated source grows past what the native compiler can
	 * build. The {@link #isolationConstantSizeThreshold threshold} keeps small constants inline.</p>
	 *
	 * @param context the current process context
	 * @return {@code true} if this computation should be isolated
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		if (super.isIsolationTarget(context)) return true;

		return isMaterializableConstant() && isIsolationPermitted()
				&& getShape().getTotalSizeLong() > isolationConstantSizeThreshold;
	}

	/**
	 * Indicates whether this computation is a {@link #isConstant() constant} whose value is worth
	 * evaluating once into a buffer when it is large, so that consumers read the buffer instead of
	 * inlining the closed-form expression per element.
	 *
	 * <p>Subclasses whose expression is already trivial to inline everywhere (a uniform fill such as
	 * zeros or a single repeated value) override this to return {@code false}, because a buffer of
	 * that value is never cheaper to read than the value itself. A bare arithmetic sequence opts
	 * out as well, so that its integer values are never rounded by a buffer's precision. A
	 * computation that is {@link #isZero() zero} (for example a repeat of a zeros) is never
	 * materializable, because isolating it would isolate the zeros it is built on.</p>
	 *
	 * <p>Known limitation: a large composite built on an arithmetic sequence (for example
	 * {@code integers(0, n).multiply(2)}) is still materializable, so when its buffer is single
	 * precision the values past {@code 2^24} are rounded. Narrowing this rule to every leaf input
	 * would also stop real-valued tables derived from {@code integers()} from isolating, which
	 * is what the rule exists for; telling the two apart is a separate design decision.</p>
	 *
	 * @return {@code true} if a large instance should be isolated by
	 *         {@link #isIsolationTarget(ProcessContext)}
	 */
	protected boolean isMaterializableConstant() {
		return isConstant() && !isZero();
	}

	/**
	 * Indicates whether this computation supports the chain rule for automatic differentiation.
	 * TraversableExpressionComputation implementations generally support chain rule
	 * for computing derivatives through the computation graph.
	 * 
	 * @return true, indicating chain rule support is available
	 */
	@Override
	protected boolean isChainRuleSupported() { return true; }

	/**
	 * Differentiates the expression of this computation, as a {@link TraversableDeltaComputation},
	 * when the Jacobian is not obtained from those of its inputs.
	 *
	 * @param target The {@link Producer} with respect to which the derivative should be computed
	 * @return A {@link CollectionProducer} representing the computed derivative
	 * @see TraversableDeltaComputation
	 */
	@Override
	protected CollectionProducer deltaMatrix(Producer<?> target) {
		return TraversableDeltaComputation.create(
				"\u03B4" + getName(), getShape(), shape(target),
				this::getExpression, signature(), target,
				getInputs().stream().skip(1).toArray(Producer[]::new));
	}

	/**
	 * Applies the single-factor chain rule {@code d/dx[g(f(x))] = g'(f(x)) * f'(x)} at the
	 * {@link CollectionProducer} level, the shared construction used by the element-wise unary
	 * functions (sine, cosine, hyperbolic tangent, exponential, logarithm) to differentiate
	 * {@code g(f(x))} with respect to {@code target}.
	 *
	 * <p>The inner factor {@code f'(x)} is {@code input.delta(target)}, reshaped so each output
	 * element indexes a row of the Jacobian and traversed over those rows. The outer factor
	 * {@code g'(f(x))} is the supplied {@code cofactor}, flattened to a one-dimensional vector of
	 * row scale factors, and the two are combined with
	 * {@link org.almostrealism.algebra.MatrixFeatures#expandAndMultiply(CollectionProducer, CollectionProducer)}.
	 * The result is reshaped to this computation's output shape appended with the shape of
	 * {@code target}.</p>
	 *
	 * @param target   the {@link Producer} with respect to which the derivative is computed
	 * @param input    the inner function {@code f(x)} whose delta supplies {@code f'(x)}
	 * @param cofactor the outer derivative {@code g'(f(x))} evaluated at the input, used as the
	 *                 per-row scale factor
	 * @return a {@link CollectionProducer} computing the chain-rule derivative
	 */
	protected CollectionProducer chainRuleDelta(Producer<?> target, CollectionProducer input,
												CollectionProducer cofactor) {
		TraversalPolicy shape = getShape().append(shape(target));

		CollectionProducer d = input.delta(target);
		d = d.reshape(getShape().getTotalSize(), -1).traverse(0);

		return expandAndMultiply(cofactor.flatten(), d).reshape(shape);
	}

	/**
	 * Gets the value at the specified position in the output collection.
	 * This method converts multi-dimensional position coordinates to a linear index
	 * and then retrieves the value at that index.
	 * 
	 * @param pos Variable number of {@link Expression} objects representing coordinates
	 *            in the multi-dimensional output space
	 * @return An {@link Expression} representing the value at the specified position
	 */
	@Override
	public Expression<Double> getValue(Expression... pos) { return getValueAt(getShape().index(pos)); }

	/**
	 * Gets the value at the specified linear index in the output collection.
	 * This method creates traversable expressions for the inputs and then uses
	 * the computation's expression function to determine the value at the given index.
	 *
	 * <p>While a kernel is compiled, the value is built once for each index and returned again
	 * when it is asked for again, by a computation that reads this one several times or by
	 * several computations that share it (see
	 * {@link ExpressionCache#getValueAt(TraversableExpression, Expression, java.util.function.Supplier)}).</p>
	 *
	 * @param index An {@link Expression} representing the linear index into the output collection
	 * @return An {@link Expression} representing the value at the specified index
	 */
	@Override
	public Expression getValueAt(Expression index) {
		return ExpressionCache.valueAt(this, index,
				() -> getExpression(getTraversableArguments(index)).getValueAt(index));
	}

	/**
	 * Checks whether the computation's output contains data at the specified index.
	 * This method is used to determine if a particular index position is valid
	 * and contains meaningful data within the computation's output space.
	 * 
	 * @param index An {@link Expression} representing the index to check
	 * @return An {@link Expression} of {@link Boolean} indicating whether the index contains data
	 */
	@Override
	public Expression<Boolean> containsIndex(Expression<Integer> index) {
		return getExpression(getTraversableArguments(index)).containsIndex(index);
	}

	/**
	 * Computes a unique non-zero offset for memory access optimization.
	 * This method is used by the kernel compilation system to optimize memory access patterns
	 * by determining unique offsets that avoid memory conflicts.
	 * 
	 * @param globalIndex The global index context for the computation
	 * @param localIndex The local index context within the current work group
	 * @param targetIndex The target index for which to compute the offset
	 * @return An {@link Expression} representing the unique non-zero offset
	 */
	@Override
	public Expression uniqueNonZeroOffset(Index globalIndex, Index localIndex, Expression<?> targetIndex) {
		return getExpression(getTraversableArguments(targetIndex))
				.uniqueNonZeroOffset(globalIndex, localIndex, targetIndex);
	}
}
