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

import io.almostrealism.code.CollectionUtils;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.IndexProjectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerComputation;
import org.almostrealism.collect.PackedCollection;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * {@link IndexProjectionProducerComputation} is a specialized {@link TraversableExpressionComputation} 
 * that performs index transformation operations on multi-dimensional collections. This computation 
 * applies a custom index projection function to transform how collection elements are accessed,
 * enabling operations like subsetting, permuting, and other advanced indexing transformations.
 * 
 * <p>The core functionality involves:</p>
 * <ul>
 *   <li>Taking an input collection with a defined {@link TraversalPolicy} shape</li>
 *   <li>Applying an index projection function to transform access indices</li>
 *   <li>Producing a new collection where elements are accessed via the projected indices</li>
 *   <li>Supporting automatic differentiation through delta computation</li>
 * </ul>
 * 
 * <h2>Index Projection Concept</h2>
 * 
 * <p>An index projection is a mathematical transformation that maps one set of indices to another.
 * For example, if you have a 4-element collection [a, b, c, d] and want to create a subset [a, c, d],
 * the index projection function would map:</p>
 * <ul>
 *   <li>Output index 0 -> Input index 0 (element a)</li>
 *   <li>Output index 1 -> Input index 2 (element c)</li>
 *   <li>Output index 2 -> Input index 3 (element d)</li>
 * </ul>
 * 
 * <h2>Usage Examples</h2>
 * 
 * <p><strong>Basic Subset Example:</strong></p>
 * <pre>{@code
 * // Create a simple subset computation that extracts elements at indices 0, 2, 3
 * TraversalPolicy inputShape = shape(4);   // 4-element input
 * TraversalPolicy outputShape = shape(3);  // 3-element output
 * 
 * UnaryOperator<Expression<?>> projection = idx -> {
 *     // Map output indices to input indices: [0->0, 1->2, 2->3]
 *     return conditional(idx.eq(e(0)), e(0),
 *            conditional(idx.eq(e(1)), e(2), e(3)));
 * };
 * 
 * IndexProjectionProducerComputation<?> subset = 
 *     new IndexProjectionProducerComputation<>("subset", outputShape, 
 *                                              projection, inputProducer);
 * 
 * // Result: produces [input[0], input[2], input[3]]
 * }</pre>
 * 
 * <p><strong>2D Matrix Row Selection Example:</strong></p>
 * <pre>{@code
 * // Extract specific rows from a 4x3 matrix
 * TraversalPolicy inputShape = shape(4, 3);   // 4 rows, 3 columns
 * TraversalPolicy outputShape = shape(2, 3);  // 2 rows, 3 columns
 * 
 * UnaryOperator<Expression<?>> rowProjection = idx -> {
 *     Expression[] pos = outputShape.position(idx);  // [row, col]
 *     Expression newRow = conditional(pos[0].eq(e(0)), e(1), e(3)); // rows 1 and 3
 *     return inputShape.index(newRow, pos[1]);
 * };
 * 
 * IndexProjectionProducerComputation<?> rowSelection = 
 *     new IndexProjectionProducerComputation<>("selectRows", outputShape, 
 *                                              rowProjection, matrixProducer);
 * 
 * // Result: produces a 2x3 matrix with rows 1 and 3 from the original
 * }</pre>
 * 
 * <p><strong>Permutation Example:</strong></p>
 * <pre>{@code
 * // Reverse the order of elements in a collection
 * TraversalPolicy shape = shape(5);  // 5-element collection
 * 
 * UnaryOperator<Expression<?>> reverseProjection = idx -> 
 *     e(4).subtract(idx);  // maps [0,1,2,3,4] to [4,3,2,1,0]
 * 
 * IndexProjectionProducerComputation<?> reversed = 
 *     new IndexProjectionProducerComputation<>("reverse", shape, 
 *                                              reverseProjection, inputProducer);
 * 
 * // Result: produces [input[4], input[3], input[2], input[1], input[0]]
 * }</pre>
 * 
 * <h2>Advanced Features</h2>
 * 
 * <p>This computation supports several advanced features:</p>
 * <ul>
 *   <li><strong>Delta Computation:</strong> Automatic differentiation for gradient-based optimization</li>
 *   <li><strong>Memory Optimization:</strong> Configurable isolation strategies for large computations</li>
 *   <li><strong>Constant Optimization:</strong> Special handling for constant index projections</li>
 *   <li><strong>Nested Projections:</strong> Support for chaining multiple index transformations</li>
 * </ul>
 * 
 * <h2>Related Classes</h2>
 * 
 * <p>This class serves as the foundation for several specialized computations:</p>
 * <ul>
 *   <li>{@link DynamicIndexProjectionProducerComputation} - For runtime-dynamic projections</li>
 *   <li>{@link org.almostrealism.collect.computations.PackedCollectionSubset} - Collection subsetting</li>
 *   <li>{@link org.almostrealism.collect.computations.CollectionPermute} - Element permutation</li>
 *   <li>{@link org.almostrealism.collect.computations.PackedCollectionEnumerate} - Element enumeration</li>
 * </ul>
 * 
 * @see TraversableExpressionComputation
 * @see TraversalPolicy
 * @see TraversableExpression
 * @see PackedCollection
 * @see DynamicIndexProjectionProducerComputation
 * @see io.almostrealism.collect.IndexProjectionExpression
 *
 * @author Michael Murray
 * @since 0.68
 */
public class IndexProjectionProducerComputation
		extends TraversableExpressionComputation {
	/**
	 * Enables delegated isolation optimization for improved memory efficiency.
	 * When true, allows this computation to delegate isolation operations to optimize
	 * memory usage in complex computation graphs.
	 */
	public static boolean enableDelegatedIsolate = true;
	
	/**
	 * Enables delegated isolation specifically for constant computations.
	 * When true, constant index projections can use optimized isolation strategies.
	 */
	public static boolean enableConstantDelegatedIsolate = true;
	
	/**
	 * Enables input isolation optimization for nested index projections.
	 * When true, allows optimization of computations that contain other 
	 * {@link IndexProjectionProducerComputation} instances as inputs.
	 */
	public static boolean enableInputIsolate = false;

	/**
	 * The name of the symbolic output index a projection is applied to when it is
	 * {@link #projectionSignature() described}.
	 */
	protected static final String PROJECTION_INDEX = "projectionIndex";

	/**
	 * The index projection function that transforms output indices to input indices.
	 * This function defines how elements from the input collection are mapped to 
	 * positions in the output collection.
	 */
	private final UnaryOperator<Expression<?>> indexProjection;

	/**
	 * The {@link #projectionSignature() description of the projection}, computed the first
	 * time the {@link #signature() signature} is requested.
	 */
	private String projectionSignature;

	/**
	 * Creates a new index projection computation with the specified parameters.
	 * This is the primary constructor for most use cases.
	 * 
	 * @param name A descriptive name for this computation, used for debugging and optimization
	 * @param shape The {@link TraversalPolicy} defining the output collection's dimensions
	 * @param indexProjection The function that maps output indices to input indices
	 * @param collection The input {@link Producer} providing the source collection
	 * 
	 * @throws IllegalArgumentException if shape or indexProjection is null
	 * 
	 * @see #IndexProjectionProducerComputation(String, TraversalPolicy, UnaryOperator, Producer, Producer...)
	 */
	public IndexProjectionProducerComputation(String name, TraversalPolicy shape,
											  UnaryOperator<Expression<?>> indexProjection,
											  Producer<?> collection) {
		this(name, shape, indexProjection, collection, new Producer[0]);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A projection only chooses which element of its collection to read, so when the collection
	 * is a constant that is trivial to inline everywhere (an arithmetic sequence or a uniform
	 * fill), so is the projection: a large repeat of a sequence stays an expression of the index
	 * instead of becoming a buffer the size of the repeat. A projection that reads further inputs
	 * to choose the element is judged by the general rule. The projection is still
	 * {@link #isConstant() constant} when this returns {@code false} for that reason: its values
	 * never change, but recomputing them is as cheap as reading them.</p>
	 */
	@Override
	public boolean isMaterializableConstant() {
		if (!super.isMaterializableConstant()) return false;
		if (getInputs().size() > 2) return true;

		Producer<PackedCollection> in = getInputs().get(1);
		return !(in instanceof CollectionProducer) || ((CollectionProducer) in).isMaterializableConstant();
	}

	/**
	 * Creates a new index projection computation with additional input producers.
	 * This constructor allows for more complex computations that depend on multiple inputs
	 * beyond the primary collection being projected.
	 * 
	 * <p>Example usage with additional inputs:</p>
	 * <pre>{@code
	 * // Create a projection that depends on both the collection and a separate index array
	 * IndexProjectionProducerComputation<?> computation = 
	 *     new IndexProjectionProducerComputation<>("dynamicSubset", outputShape, 
	 *                                              projection, sourceCollection, 
	 *                                              indexArray, offsetProducer);
	 * }</pre>
	 * 
	 * @param name A descriptive name for this computation
	 * @param shape The {@link TraversalPolicy} defining the output collection's dimensions
	 * @param indexProjection The function that maps output indices to input indices
	 * @param collection The primary input {@link Producer} providing the source collection
	 * @param inputs Additional input {@link Producer}s that the projection function may reference
	 * 
	 * @throws IllegalArgumentException if shape or indexProjection is null
	 * @throws IllegalArgumentException if collection is null
	 */
	protected IndexProjectionProducerComputation(String name, TraversalPolicy shape,
												 UnaryOperator<Expression<?>> indexProjection,
												 Producer<?> collection,
												 Producer<?>... inputs) {
		super(name, shape, CollectionUtils.include(new Producer[0], (Producer<PackedCollection>) collection, (Producer<PackedCollection>[]) inputs));
		this.indexProjection = indexProjection;
	}

	/**
	 * Creates the underlying {@link CollectionExpression} that implements the index projection.
	 * This method is called by the framework to generate the actual computation expression.
	 * 
	 * @param args The {@link TraversableExpression} arguments for this computation
	 * @return A new {@link io.almostrealism.collect.IndexProjectionExpression} that performs the projection
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		return new IndexProjectionExpression(getShape(),
				idx -> projectIndex(args[1], idx), args[1]);
	}

	/**
	 * Projects an index using the input expression context.
	 * This method can be overridden by subclasses to provide custom projection logic
	 * that depends on the input expression.
	 * 
	 * @param input The input {@link TraversableExpression} being projected
	 * @param index The index {@link Expression} to project
	 * @return The projected index expression
	 */
	protected Expression<?> projectIndex(TraversableExpression<?> input, Expression<?> index) {
		return projectIndex(index);
	}

	/**
	 * Applies the index projection function to transform an index.
	 * This is the core method that performs the actual index transformation.
	 * 
	 * @param index The index {@link Expression} to project
	 * @return The projected index expression
	 */
	protected Expression<?> projectIndex(Expression<?> index) {
		return indexProjection.apply(index);
	}

	/**
	 * Returns the signature of this computation, which includes a
	 * {@link #projectionSignature() description of the projection}. The name, shape and
	 * inputs alone do not identify an index projection: two projections of the same input
	 * that map indices differently (a reversal and the identity, or two permutations with
	 * the same output shape) would otherwise share one compiled kernel, and the second
	 * would silently produce the values of the first.
	 *
	 * @return the signature, or {@code null} when the inputs or the projection cannot be
	 *         described, in which case the kernel is never shared
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) return null;

		if (projectionSignature == null) {
			projectionSignature = projectionSignature();
		}

		return projectionSignature == null ? null :
				signature + "{projection=" + projectionSignature + "}";
	}

	/**
	 * Describes the index mapping of this projection, for its {@link #signature()}. Two
	 * projections of the same input that map indices differently must never return the
	 * same description. The default renders the {@link #projectIndex(Expression) projected
	 * index} of a symbolic output index, which is exactly the mapping the kernel uses; a
	 * subclass whose projection reads kernel arguments, and so cannot be applied before
	 * they exist, describes its parameters instead.
	 *
	 * @return a description of the projection, or {@code null} if it cannot be described
	 */
	protected String projectionSignature() {
		Expression<?> projected = projectIndex(new DefaultIndex(PROJECTION_INDEX));
		return projected == null ? null : projected.signature();
	}

	/**
	 * Creates a computation that generates the index mapping matrix.
	 * This method produces a matrix where each element indicates whether the corresponding
	 * input index contributes to the corresponding output index.
	 * 
	 * <p>The resulting matrix has dimensions [outputSize x inputSize] where:
	 * <ul>
	 *   <li>outputSize = number of elements in the output collection</li>
	 *   <li>inputSize = number of elements in the input collection</li>
	 *   <li>matrix[i][j] = 1 if output[i] uses input[j], 0 otherwise</li>
	 * </ul>
	 * 
	 * <p>This is primarily used for automatic differentiation and optimization analysis.</p>
	 * 
	 * @return A {@link CollectionProducerComputation} that produces the index mapping matrix
	 */
	public CollectionProducerComputation getIndex() {
		int outSize = getShape().getTotalSize();
		int inSize = shape(getInputs().get(1)).getTotalSize();
		TraversalPolicy shape = shape(outSize, inSize);

		// TODO  This should use DiagonalCollectionExpression
		return compute(null, CollectionExpression.create(shape.traverse(), idx -> {
						Expression[] pos = shape.position(idx);
						return conditional(pos[0].eq(projectIndex(pos[1])), e(1), e(0));
					}))
				.addDependentLifecycle(this);
	}

	/**
	 * Forces isolation of this computation, bypassing permission checks.
	 * This is used internally when isolation is required regardless of the current
	 * isolation policy settings.
	 *
	 * @return An isolated version of this computation
	 */
	private Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolateForce() {
		return Process.isolationPermitted(this) ? super.isolate() : this;
	}

	/**
	 * Isolates the input computation if it's also an {@link IndexProjectionProducerComputation}.
	 * This optimization can improve performance for nested index projections by
	 * creating a more efficient computation graph.
	 *
	 * @return An optimized version of this computation with isolated inputs
	 */
	private Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolateInput() {
		IndexProjectionProducerComputation c;

		if (getInputs().get(1) instanceof IndexProjectionProducerComputation) {
			c = (IndexProjectionProducerComputation) ((IndexProjectionProducerComputation) getInputs().get(1)).isolateInput();
		} else {
			c = (IndexProjectionProducerComputation)
					generateReplacement((List) getInputs().stream().map(Process::isolated).collect(Collectors.toList()));
		}

		return c;
	}

	/**
	 * Creates an isolated version of this computation for memory optimization.
	 * This method implements sophisticated isolation strategies to minimize memory usage
	 * while maintaining computational correctness.
	 *
	 * <p>The isolation strategy depends on several factors:</p>
	 * <ul>
	 *   <li>Whether explicit isolation is enabled globally</li>
	 *   <li>The memory length of the computation</li>
	 *   <li>Whether delegated isolation is enabled</li>
	 *   <li>Whether the computation is constant</li>
	 *   <li>Whether inputs are also index projection computations</li>
	 * </ul>
	 *
	 * @return An isolated version of this computation optimized for memory usage
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolate() {
		if (Process.isExplicitIsolation() || getMemLength() > ScopeSettings.maxStatements)
			return super.isolate();

		if (enableDelegatedIsolate || (enableConstantDelegatedIsolate && isConstant())) {
			IndexProjectionProducerComputation c;

			if (enableInputIsolate && getInputs().get(1) instanceof IndexProjectionProducerComputation) {
				c = (IndexProjectionProducerComputation) ((IndexProjectionProducerComputation) getInputs().get(1)).isolateInput();
			} else {
				c = (IndexProjectionProducerComputation)
						generateReplacement((List) getInputs().stream().map(Process::isolated).collect(Collectors.toList()));
			}

			return c.isolateForce();
		}

		return super.isolate();
	}

	/**
	 * Generates a new instance of this computation with different child processes.
	 * This method is used by the optimization framework to create modified versions
	 * of this computation during graph optimization.
	 *
	 * @param children The new child {@link Process} instances to use
	 * @return A new {@link IndexProjectionProducerComputation} with the specified children
	 */
	@Override
	public IndexProjectionProducerComputation generate(List<Process<?, ?>> children) {
		return new IndexProjectionProducerComputation(getName(), getShape(), indexProjection,
				(Producer<?>) children.get(1),
				children.stream().skip(2).toArray(Producer[]::new));
	}

	/**
	 * Computes the derivative of this computation with respect to a target variable.
	 * This method implements automatic differentiation for index projection operations,
	 * which is essential for gradient-based optimization and machine learning applications.
	 *
	 * <p>The delta computation works by:</p>
	 * <ol>
	 *   <li>Checking if the input can match the target variable</li>
	 *   <li>Computing the derivative of the input collection</li>
	 *   <li>Applying the same index projection to the derivative</li>
	 *   <li>Adjusting dimensions to account for the derivative structure</li>
	 * </ol>
	 *
	 * <p>If the input cannot contribute to the target (no dependency), this method
	 * returns a zero collection of appropriate dimensions.</p>
	 *
	 * @param target The {@link Producer} representing the variable with respect to which
	 *               the derivative is computed
	 * @return A {@link CollectionProducer} representing the derivative of this computation
	 *
	 * @see Producer#cannotMatch

	 */
	@Override
	protected CollectionProducer deltaDependent(Producer<?> target, ReduceAxis axis, Producer<PackedCollection> weight) {
		if (axis != ReduceAxis.NONE) {
			CollectionProducer reduced = deltaProjected(target, axis, weight);
			return reduced == null ? super.deltaDependent(target, axis, weight) : reduced;
		}

		Producer<PackedCollection> in = getInputs().get(1);

		if (in.cannotMatch(target)) {
			TraversalPolicy shape = getShape();
			TraversalPolicy targetShape = shape(target);
			return zeros(shape.append(targetShape));
		}

		CollectionProducer delta = null;

		if (in instanceof CollectionProducer) {
			delta = ((CollectionProducer) in).delta(target);
		} else if (in.refersTo(target)) {
			TraversalPolicy shape = shape(in);
			TraversalPolicy targetShape = shape(target);
			delta = identity(shape(shape.getTotalSize(), targetShape.getTotalSize()))
							.reshape(shape.append(targetShape));
		}

		if (delta != null) {
			TraversalPolicy outShape = getShape();
			TraversalPolicy inShape = shape(getInputs().get(1));
			TraversalPolicy targetShape = shape(target);

			int outSize = outShape.getTotalSize();
			int inSize = inShape.getTotalSize();
			int targetSize = targetShape.getTotalSize();

			TraversalPolicy deltaShape = shape(inSize, targetSize);
			TraversalPolicy overallShape = shape(outSize, targetSize);

			TraversalPolicy shape = outShape.append(targetShape);
			int traversalAxis = shape.getTraversalAxis();

			UnaryOperator<Expression<?>> project = idx -> {
				Expression[] pos = overallShape.position(idx);
				return deltaShape.index(projectIndex(pos[0]), pos[1]);
			};

			return traverse(traversalAxis,
					new IndexProjectionProducerComputation("projectDelta", shape.traverseEach(), project, delta));
		}

		return super.deltaDependent(target, axis, weight);
	}

	/**
	 * Returns a reduced delta of this projection that is never larger than its operands,
	 * or {@code null} when this projection has none and the Jacobian must be contracted.
	 *
	 * <p>Each output element is one input element, {@code out[j] = in[p(j)]}, so the
	 * derivative passes straight through the projection:</p>
	 * <ul>
	 *   <li>{@link ReduceAxis#IN}: the tangent of the output is the same projection of the
	 *       input's tangent, which holds for every index projection.</li>
	 *   <li>{@link ReduceAxis#OUT}: the weight is carried back to the input by the transpose
	 *       of the projection ({@link #transposeProjection}), which for a permutation is its
	 *       inverse and for a subset places the weight at the subset's position among zeros,
	 *       and the input's own reduced delta takes it from there.</li>
	 * </ul>
	 *
	 * <p>The inputs after the projected collection only choose which position is read
	 * (a {@link DynamicIndexProjectionProducerComputation} reads its index from them), and
	 * a position is an integer, constant almost everywhere, so they contribute no
	 * derivative even when they depend on {@code target}. The Jacobian of a projection
	 * agrees: it differentiates only the collection.</p>
	 *
	 * @param target the producer with respect to which to differentiate
	 * @param axis   {@link ReduceAxis#OUT} or {@link ReduceAxis#IN}
	 * @param weight the weight of each entry along that axis, or null for ones
	 * @return the reduced delta, or {@code null} when this projection cannot produce it
	 */
	protected CollectionProducer deltaProjected(Producer<?> target, ReduceAxis axis,
												Producer<PackedCollection> weight) {
		Producer<PackedCollection> in = getInputs().get(1);
		if (in.cannotMatch(target)) return null;

		TraversalPolicy inShape = shape(in);

		if (axis == ReduceAxis.IN) {
			CollectionProducer tangent = c(in).delta(target, ReduceAxis.IN, weight).reshape(inShape);
			return projectionOf(tangent);
		}

		CollectionProducer back = transposeProjection(weight == null
				? constant(getShape(), 1.0) : c(weight).reshape(getShape()));
		if (back == null) return null;

		return c(in).delta(target, ReduceAxis.OUT, back.reshape(inShape));
	}

	/**
	 * Returns this projection applied to {@code input} in place of its own input: a copy
	 * of this computation, built by {@link #generate(List)}, that reads {@code input}.
	 *
	 * @param input a producer with the shape of this projection's input
	 * @return the projection of {@code input}
	 */
	protected CollectionProducer projectionOf(Producer<PackedCollection> input) {
		List<Process<?, ?>> children = new ArrayList<>(getChildren());
		children.set(1, (Process<?, ?>) input);
		return generate(children);
	}

	/**
	 * Returns the transpose of this projection applied to {@code values}, which have the
	 * shape of this projection's output: the collection, in the shape of its input, whose
	 * element {@code i} is the sum of the values of every output that reads input element
	 * {@code i}. For a projection that reads each input element once (a permutation) this is
	 * the inverse; for one that reads some elements once and skips the rest (a subset) it is
	 * the values at the positions they were read from, with zero everywhere else. Only a
	 * projection that knows its transpose returns it; any other returns {@code null}, and
	 * its {@link ReduceAxis#OUT} delta contracts the Jacobian.
	 *
	 * @param values a producer with the shape of this projection's output
	 * @return the transpose of this projection applied to {@code values}, or {@code null}
	 *         when this projection has no transpose it can express
	 */
	protected CollectionProducer transposeProjection(Producer<PackedCollection> values) {
		return null;
	}
}
