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

import io.almostrealism.code.Computation;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;

import java.util.List;
import java.util.function.Supplier;

/**
 * Abstract base class for element-wise comparison operations on {@link PackedCollection}s
 * that perform conditional value selection based on comparison results.
 *
 * <p>This class extends {@link TransitiveDeltaExpressionComputation} to provide a foundation
 * for comparison operations that evaluate a relational operator (e.g., {@code <, >, <=, >=, ==})
 * between two input collections and select between alternative values based on the result.</p>
 *
 * <h2>Operation Pattern</h2>
 * <p>All comparison computations follow this general pattern:</p>
 * <pre>
 * result[i] = (left[i] O right[i]) ? positive[i] : negative[i]
 * </pre>
 * <p>where O is a relational operator implemented by subclasses (e.g., {@code <, >, <=, >=, ==}).</p>
 *
 * <h2>Four-Operand Structure</h2>
 * <p>Comparison computations take four producer inputs:</p>
 * <ul>
 *   <li><strong>left</strong> - Left-hand side of the comparison</li>
 *   <li><strong>right</strong> - Right-hand side of the comparison</li>
 *   <li><strong>positive</strong> - Value to use when comparison is true</li>
 *   <li><strong>negative</strong> - Value to use when comparison is false</li>
 * </ul>
 *
 * <h2>Gradient Propagation Strategy</h2>
 * <p>For automatic differentiation, this base class implements a transitive delta strategy where:</p>
 * <ul>
 *   <li><strong>Non-transitive arguments:</strong> left and right (indices 1-2)</li>
 *   <li><strong>Transitive arguments:</strong> positive and negative (indices 3-4)</li>
 * </ul>
 * <p>This means gradients flow through the selected value (positive or negative) but not
 * through the comparison operands themselves. This is appropriate because the comparison
 * result is typically a discrete decision, not differentiable with respect to small changes
 * in the comparison operands.</p>
 *
 * <h2>Subclass Implementation Pattern</h2>
 * <p>Subclasses override {@link #getExpression(TraversableExpression...)} to implement
 * specific comparison operators:</p>
 * <pre>{@code
 * // Example: Greater-than comparison
 * @Override
 * protected CollectionExpression getExpression(TraversableExpression... args) {
 *     return CollectionExpression.create(getShape(), index ->
 *         conditional(args[1].getValueAt(index).greaterThan(args[2].getValueAt(index)),
 *                     args[3].getValueAt(index), args[4].getValueAt(index)));
 * }
 * }</pre>
 *
 * <h2>Default Implementation</h2>
 * <p>This base class provides a default equality comparison implementation. While this makes
 * it a concrete class, it is typically subclassed for specific comparison operations:</p>
 * <ul>
 *   <li>{@link GreaterThanCollection} - Greater-than ({@code >}) and greater-or-equal ({@code >=})</li>
 *   <li>{@link LessThanCollection} - Less-than ({@code <}) and less-or-equal ({@code <=})</li>
 * </ul>
 *
 * <h2>Usage Examples</h2>
 *
 * <p><strong>Using the default equality comparison:</strong></p>
 * <pre>{@code
 * TraversalPolicy shape = shape(3);
 * CollectionProducer a = c(1.0, 2.0, 3.0);
 * CollectionProducer b = c(1.0, 0.0, 3.0);
 *
 * CollectionComparisonComputation<PackedCollection> equals =
 *     new CollectionComparisonComputation<>("equals", shape, a, b,
 *         c(1.0), c(0.0));  // true -> 1.0, false -> 0.0
 *
 * PackedCollection result = equals.get().evaluate();
 * // Result: [1.0, 0.0, 1.0]  (a[0]==b[0], a[2]==b[2])
 * }</pre>
 *
 * <p><strong>Subclassing for custom comparisons:</strong></p>
 * <pre>{@code
 * public class NotEqualCollection<T extends PackedCollection>
 *         extends CollectionComparisonComputation<T> {
 *
 *     @Override
 *     protected CollectionExpression getExpression(TraversableExpression... args) {
 *         return CollectionExpression.create(getShape(), index ->
 *             conditional(args[1].getValueAt(index).notEqual(args[2].getValueAt(index)),
 *                         args[3].getValueAt(index), args[4].getValueAt(index)));
 *     }
 * }
 * }</pre>
 *
 * <h2>Performance Characteristics</h2>
 * <ul>
 *   <li><strong>Complexity:</strong> O(n) where n is the number of elements</li>
 *   <li><strong>Memory:</strong> Output collection matching input shape</li>
 *   <li><strong>Parallelization:</strong> Fully parallelizable element-wise operation</li>
 *   <li><strong>Branching:</strong> Uses conditional expressions in generated code</li>
 * </ul>
 *
 * @see TransitiveDeltaExpressionComputation
 * @see GreaterThanCollection
 * @see LessThanCollection
 * @see org.almostrealism.collect.CollectionFeatures#equals
 *
 * @author Michael Murray
 */
public class CollectionComparisonComputation extends TransitiveDeltaExpressionComputation {
	/**
	 * Constructs a comparison computation with four operands: two comparison values
	 * and two conditional result values.
	 *
	 * @param name The operation identifier (e.g., "lessThan", "greaterThan", "equals")
	 * @param shape The {@link TraversalPolicy} defining the output shape and traversal pattern
	 * @param left The {@link Producer} providing the left-hand side comparison values
	 * @param right The {@link Producer} providing the right-hand side comparison values
	 * @param positive The {@link Producer} providing values to use when comparison is true
	 * @param negative The {@link Producer} providing values to use when comparison is false
	 */
	public CollectionComparisonComputation(String name, TraversalPolicy shape,
										   Producer<PackedCollection> left,
										   Producer<PackedCollection> right,
										   Producer<PackedCollection> positive,
										   Producer<PackedCollection> negative) {
		super(name, shape, left, right, positive, negative);
	}

	/**
	 * Determines which arguments should propagate gradients transitively during
	 * automatic differentiation.
	 *
	 * <p>For comparison operations, only the result values (positive and negative)
	 * propagate gradients transitively, not the comparison operands (left and right).
	 * This is because the comparison itself is a discrete decision that is not
	 * differentiable with respect to small changes in the operands.</p>
	 *
	 * <p>The argument indices are:</p>
	 * <ul>
	 *   <li>Index 1: left operand (non-transitive)</li>
	 *   <li>Index 2: right operand (non-transitive)</li>
	 *   <li>Index 3: positive value (transitive)</li>
	 *   <li>Index 4: negative value (transitive)</li>
	 * </ul>
	 *
	 * @param index The argument index to check (1-based indexing, excluding output at 0)
	 * @return {@code true} if the argument at the given index should propagate gradients
	 *         transitively (indices 3 and 4), {@code false} otherwise (indices 1 and 2)
	 */
	@Override
	protected boolean isTransitiveArgumentIndex(int index) {
		return index > 2;
	}

	/**
	 * Returns whether a large instance of this comparison is worth storing in a buffer, which is a
	 * narrower question than whether it is {@link #isConstant() constant} (see
	 * {@link CollectionProducer#isMaterializableConstant()}).
	 *
	 * <p>A comparison is constant when all of its inputs are. It only chooses between two of them
	 * by comparing two others, so evaluating it costs little more than evaluating the inputs, and
	 * the inputs decide the answer:</p>
	 * <ul>
	 *   <li>When some input is itself worth storing, such as a table of sines, so is the
	 *       comparison, and the two methods agree.</li>
	 *   <li>When every input is constant but none is worth storing (each is an arithmetic
	 *       sequence, a uniform fill, or a projection of either), this returns {@code false} while
	 *       {@link #isConstant()} returns {@code true}. The result still never changes, but it is
	 *       cheap to recompute: a {@code [n, n]} grid comparing the positions of a sequence with
	 *       each other stays an expression of the index instead of becoming a buffer of
	 *       {@code n * n} values.</li>
	 * </ul>
	 *
	 * @return {@code true} if this comparison is constant and reads an input worth storing
	 */
	@Override
	public boolean isMaterializableConstant() {
		return super.isMaterializableConstant() && getInputs().stream().skip(1)
				.anyMatch(in -> !(in instanceof CollectionProducer)
						|| ((CollectionProducer) in).isMaterializableConstant());
	}

	/**
	 * Repeats each element of a compared operand that has one element for each output element
	 * over the target, so that every element of the {@link #deltaMatrix Jacobian} is chosen by
	 * the comparison of its own output element. Without this, the operands of the regenerated
	 * comparison have the shape of the output while the derivatives of the branches have that
	 * shape followed by the target's, which for an output of more than one dimension cannot
	 * be combined element-wise. An operand of a single element compares the same value
	 * everywhere and is left as it is.
	 *
	 * @param operand     a compared operand
	 * @param targetShape the shape of the target of the derivative
	 * @return the operand repeated over the target, in the shape of the Jacobian
	 */
	@Override
	protected CollectionProducer deltaOperand(CollectionProducer operand, TraversalPolicy targetShape) {
		long size = operand.getShape().getTotalSizeLong();
		if (size == 1 || size != getShape().getTotalSizeLong()) return operand;

		return operand.reshape(shape(Math.toIntExact(size)))
				.repeat(1, targetShape.getTotalSize())
				.reshape(getShape().append(targetShape));
	}

	/**
	 * Generates the expression that applies element-wise comparison with conditional
	 * value selection.
	 *
	 * <p>This default implementation performs an equality comparison ({@code ==}).
	 * Subclasses override this method to implement other comparison operators
	 * ({@code <, >, <=, >=, !=}).</p>
	 *
	 * @param args Array of {@link TraversableExpression}s where:
	 *             <ul>
	 *               <li>args[1] - left operand (compared value)</li>
	 *               <li>args[2] - right operand (comparison value)</li>
	 *               <li>args[3] - value to use when comparison is true (positive)</li>
	 *               <li>args[4] - value to use when comparison is false (negative)</li>
	 *             </ul>
	 * @return A {@link CollectionExpression} that computes element-wise
	 *         (left == right ? positive : negative)
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		return CollectionExpression.create(getShape(), index ->
			conditional(args[1].getValueAt(conditionIndex(index, 1)).eq(args[2].getValueAt(conditionIndex(index, 2))),
						args[3].getValueAt(index), args[4].getValueAt(index)));
	}

	/**
	 * Projects an output element {@code index} onto the comparison operand at the given
	 * input position, so that an operand narrower than the output item is broadcast across
	 * the item rather than read element-for-element.
	 *
	 * <p>A selection reads its two comparison operands ({@code args[1]} and {@code args[2]})
	 * at the same index as the true and false branches ({@code args[3]} and {@code args[4]}),
	 * which set the output item size. When a condition is one value per item &mdash; a per-row
	 * scalar, such as a variable-count {@code (-1, 1)} input &mdash; but the branches are a vector
	 * per item, reading the condition at the output element index walks across neighbouring rows
	 * (stride equal to the item size) instead of holding one condition value for the whole item.
	 * This method maps an output element index to the position of the condition value that governs
	 * the item the element belongs to: for a per-row scalar it reduces to {@code index / itemSize}.</p>
	 *
	 * <p>When the operand is as wide as the output item (the ordinary element-wise case, including
	 * scalar operands over a scalar output) the index is returned unchanged, so element-wise,
	 * same-size, and non-batched selections are unaffected.</p>
	 *
	 * <p>The projection applies only to an operand with a variable count &mdash; a batched input
	 * whose rows are indexed by the kernel without being wrapped to the operand's size. Fixedness is
	 * read from the operand producer's own count contract,
	 * {@link Countable#isFixedCount(Object)}, which is also what decides whether the operand's
	 * kernel argument is wrapped to its size when it is read. The fixed flag of the operand's
	 * {@link TraversalPolicy} is not a substitute: a producer whose shape describes one fixed-size
	 * item but whose count varies with the kernel (a host-function producer created with a variable
	 * count) has a fixed shape and a variable count, and it supplies one item per row exactly as a
	 * variable-shape input does. A fixed-shape computation is different: its expression is embedded
	 * in this one and maps the index it is given onto its own inputs, so it is read element-wise
	 * (see {@link #isBatchedOperand(Supplier)}). An operand with a
	 * fixed count is read at the output element index exactly as any other element-wise operand is,
	 * so a smaller fixed-count operand keeps the framework's ordinary (repeating) element-wise
	 * semantics. Neither is every variable count a batch of rows: an intrinsically variable
	 * computation such as the kernel-index sequence {@code integers()} computes a value at every
	 * kernel position and is read element-wise too (see {@link #isBatchedOperand(Supplier)}).</p>
	 *
	 * <p>Only a per-row scalar &mdash; a single operand value governing a whole output item &mdash;
	 * is projected. That is the one broadcast this computation can perform unambiguously from the
	 * operand's total width alone. A wider narrower operand (more than one value per item but fewer
	 * than the output item) has no consistent flat projection: its values could correspond to an
	 * outer or an inner axis of the output item, and dividing total widths cannot tell those apart
	 * (operand item {@code (1, 3)} and output item {@code (2, 3)} both have an operand width of 3
	 * over an output width of 6, yet an outer-axis broadcast reads {@code 0,0,1,1,2,2} while the
	 * axis-aware inner broadcast reads {@code 0,1,2,0,1,2}). Rather than guess, such an operand is
	 * rejected; axis-aware broadcasting of multi-element operands is left to the operand alignment
	 * that precedes the computation.</p>
	 *
	 * @param index         the output element index
	 * @param inputPosition the input position of the comparison operand (1 for the left operand,
	 *                      2 for the right operand), matching the {@code args} index
	 * @return the index at which to read the comparison operand
	 * @throws IllegalArgumentException if the operand item is narrower than the output item but is
	 *                                  not a single per-row value
	 */
	protected Expression<?> conditionIndex(Expression<?> index, int inputPosition) {
		Supplier<?> operand = getInputs().get(inputPosition);
		long outputSize = getShape().getSizeLong();
		long operandSize = shape(operand).getSizeLong();

		// Only an operand whose variable count is a batch of rows is projected per row
		// (see the count-contract note in this method's javadoc).
		if (!isBatchedOperand(operand) || operandSize >= outputSize) {
			return index;
		}

		if (operandSize != 1) {
			throw new IllegalArgumentException(
					"Comparison operand item size " + operandSize +
							" is not broadcast-compatible with output item size " + outputSize +
							" (a narrower comparison operand must be a single per-row value)");
		}

		// Per-row scalar: every output element of an item reads the one condition value for it.
		return index.toInt().divide(outputSize);
	}

	/**
	 * Returns whether the given comparison operand supplies a batch of rows &mdash; one item per
	 * row of a variable-count kernel &mdash; and is therefore eligible for the per-row projection of
	 * {@link #conditionIndex(Expression, int)}.
	 *
	 * <p>An operand with a fixed count is not batched. An operand with a variable count is batched
	 * when every source of that variable count (see
	 * {@link Countable#isCountFrom(Object, java.util.function.Predicate)}) supplies rows: a producer
	 * with a variable shape, such as a variable-count pass-through input, or a producer that is not a
	 * {@link Computation}, such as a host-function producer created with a variable count, whose
	 * memory holds one item per row. A computation that is itself a source of variable count, such
	 * as the kernel-index sequence {@code integers()}, is intrinsically variable: it computes a value
	 * at every kernel position, so it is read element-wise like any other element-wise operand.</p>
	 *
	 * <p>A {@link Computation} operand with a fixed shape is never batched, whatever its count. Its
	 * expression is embedded in this computation and already maps each output element index onto
	 * the rows of its own variable-count inputs; the component {@code x(v)} of a batch of vectors
	 * {@code v}, for example, has the fixed shape {@code (1)} and a variable count, and projecting
	 * the index before it is read would apply the per-row division twice.</p>
	 *
	 * @param operand the comparison operand
	 * @return {@code true} if the operand's variable count is a batch of rows
	 */
	protected boolean isBatchedOperand(Supplier<?> operand) {
		if (operand instanceof Computation && shape(operand).isFixedCount()) return false;

		return !Countable.isFixedCount(operand) && Countable.isCountFrom(operand, source ->
				!(source instanceof Computation) ||
						(source instanceof Supplier && !shape((Supplier<?>) source).isFixedCount()));
	}

	/**
	 * Generates a new comparison computation of the same kind over optimized versions of this
	 * computation's inputs, keeping this computation's shape. That shape is not recomputed by
	 * aligning the children's traversal axes, because the alignment can choose a different output
	 * traversal axis than the one this computation has. Operands derived from the inputs (their
	 * derivatives, tangents or diagonal scalars) are handled by {@link #generateDerived(List)}.
	 *
	 * @param children List of child {@link Process} instances where:
	 *                 <ul>
	 *                   <li>children.get(1) - left operand producer</li>
	 *                   <li>children.get(2) - right operand producer</li>
	 *                   <li>children.get(3) - positive value producer</li>
	 *                   <li>children.get(4) - negative value producer</li>
	 *                 </ul>
	 * @return A new {@link CollectionProducerParallelProcess} for parallel execution
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return generate(getShape(),
				(Producer<PackedCollection>) children.get(1), (Producer<PackedCollection>) children.get(2),
				(Producer<PackedCollection>) children.get(3), (Producer<PackedCollection>) children.get(4));
	}

	/**
	 * Generates a new comparison computation of the same kind over operands derived from this
	 * computation's inputs. The transitive delta supplies derivatives of the branch values, which
	 * also carry the target's dimensions, and diagonal scalar extraction supplies the scalar of
	 * each input; in both cases the output shape is derived from the operands by aligning their
	 * traversal axes, as the comparison factories in
	 * {@link org.almostrealism.collect.ComparisonFeatures} do.
	 *
	 * @param operands the operands, where index 0 is the destination placeholder followed by the
	 *                 left, right, positive and negative operands
	 * @return the new comparison computation
	 */
	@Override
	protected CollectionProducerParallelProcess generateDerived(List<Process<?, ?>> operands) {
		return (CollectionProducerParallelProcess) compute((shape, args) ->
						generate(shape, args.get(0), args.get(1), args.get(2), args.get(3)),
				null,
				(Producer<PackedCollection>) operands.get(1), (Producer<PackedCollection>) operands.get(2),
				(Producer<PackedCollection>) operands.get(3), (Producer<PackedCollection>) operands.get(4));
	}

	/**
	 * Creates a comparison computation of the same kind as this one, with the given output
	 * shape and operands. This default implementation creates an equality comparison with
	 * the same name as this computation; subclasses override it to construct their own
	 * comparison type.
	 *
	 * @param shape    the output shape of the new computation
	 * @param left     the left-hand side comparison values
	 * @param right    the right-hand side comparison values
	 * @param positive the values to use where the comparison is true
	 * @param negative the values to use where the comparison is false
	 * @return the new comparison computation
	 */
	protected CollectionProducerParallelProcess generate(TraversalPolicy shape,
														 Producer<PackedCollection> left,
														 Producer<PackedCollection> right,
														 Producer<PackedCollection> positive,
														 Producer<PackedCollection> negative) {
		return new CollectionComparisonComputation(getName(), shape, left, right, positive, negative);
	}
}
