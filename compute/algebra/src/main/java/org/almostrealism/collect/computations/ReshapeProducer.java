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
import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.Computation;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.IndexSet;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Expression;
import io.almostrealism.sequence.Index;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Provider;
import io.almostrealism.scope.Variable;
import io.almostrealism.uml.Signature;
import io.almostrealism.util.DescribableParent;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerComputation;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.io.Describable;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A producer that reshapes collections by modifying their dimensional structure or traversal patterns.
 * This class provides two primary modes of operation: traversal axis modification and explicit shape transformation.
 * 
 * <h3>Purpose</h3>
 * The {@code ReshapeProducer} enables changing how collections are structured and accessed without copying
 * the underlying data. It supports both logical reshaping (changing dimensions while preserving total size)
 * and traversal modifications (changing iteration patterns over the same data).
 * 
 * <h3>Operation Modes</h3>
 * <ul>
 *   <li><strong>Traversal Axis Mode:</strong> Changes which dimension is used as the primary traversal axis</li>
 *   <li><strong>Shape Transformation Mode:</strong> Explicitly changes the dimensional structure of the collection</li>
 * </ul>
 * 
 * <h3>Usage Examples</h3>
 * 
 * <h4>Basic Shape Transformation</h4>
 * <pre>{@code
 * // Reshape a 1D vector into a 2D matrix
 * CollectionProducer vector = c(1, 2, 3, 4, 5, 6);
 * TraversalPolicy matrixShape = shape(2, 3);
 * ReshapeProducer matrix = new ReshapeProducer(matrixShape, vector);
 * // Result: 2x3 matrix with same data arranged as [[1,2,3], [4,5,6]]
 * }</pre>
 *
 * <h4>Traversal Axis Modification</h4>
 * <pre>{@code
 * // Change traversal axis for different iteration patterns
 * CollectionProducer matrix = c(shape(3, 4)); // 12 elements
 * ReshapeProducer rowTraversal = new ReshapeProducer(0, matrix);
 * ReshapeProducer colTraversal = new ReshapeProducer(1, matrix);
 * // Same data, different traversal patterns
 * }</pre>
 * 
 * <h4>Integration with Collection Operations</h4>
 * <pre>{@code
 * // Using via CollectionFeatures helper methods
 * CollectionProducer data = c(shape(2, 2, 3)); // 12 elements
 * 
 * // Reshape to flatten the data
 * Producer<?> flattened = reshape(shape(12), data);
 * 
 * // Change traversal axis
 * Producer<?> reordered = traverse(1, data);
 * 
 * // Element-wise traversal
 * Producer<?> elements = traverseEach(data);
 * }</pre>
 * 
 * <h3>Important Considerations</h3>
 * <ul>
 *   <li><strong>Size Preservation:</strong> Shape transformations must preserve total element count</li>
 *   <li><strong>Performance:</strong> Operations are typically zero-copy, changing only metadata</li>
 *   <li><strong>Composability:</strong> Can be chained with other collection operations</li>
 *   <li><strong>Type Safety:</strong> Maintains type information through generic parameters</li>
 * </ul>
 * 
 * @see org.almostrealism.collect.CollectionFeatures#reshape(io.almostrealism.collect.TraversalPolicy, io.almostrealism.relation.Producer)
 * @see org.almostrealism.collect.CollectionFeatures#traverse(int, io.almostrealism.relation.Producer)
 * @see org.almostrealism.collect.CollectionFeatures#traverseEach(io.almostrealism.relation.Producer)
 * @see io.almostrealism.collect.TraversalPolicy
 * @see io.almostrealism.collect.Shape
 *
 * @author Michael Murray
 */
public class ReshapeProducer
		implements CollectionProducerParallelProcess,
					TraversableExpression<Double>, ScopeLifecycle,
					Signature, DescribableParent<Process<?, ?>>,
					CollectionFeatures {
	/** 
	 * Controls whether traversal-based reshape operations should isolate their delegate producers.
	 * When enabled, allows for better optimization and isolation of computational processes.
	 * Default is {@code true}.
	 */
	public static boolean enableTraversalDelegateIsolation = true;
	
	/** 
	 * Controls whether shape-based reshape operations should isolate their delegate producers.
	 * When enabled, allows for better optimization and isolation of computational processes.
	 * Default is {@code true}.
	 */
	public static boolean enableShapeDelegateIsolation = true;

	/** When true, validates that traversal shapes are compatible during reshape operations. */
	public static boolean enableTraversalShapeValidation = false;

	/** Metadata describing this reshape operation for debugging and introspection. */
	private OperationMetadata metadata;
	
	/** The target shape for explicit shape transformations, null for traversal axis operations. */
	private TraversalPolicy shape;
	
	/** The traversal axis for axis-based reshaping, used when shape is null. */
	private int traversalAxis;
	
	/** The underlying producer whose output will be reshaped. */
	private final Producer<PackedCollection> producer;

	/**
	 * The {@link #getOwnOrder() ordering of the explicit shape},
	 * {@link TraversalOrdering#bind(ArgumentProvider) bound} to the arguments of the kernel whose
	 * scope was last prepared, or {@code null} if it has not been bound.
	 */
	private TraversalOrdering boundOrder;

	/**
	 * The output variable of the reshaped producer, when that producer is a {@link Computation}
	 * that is not itself traversable, as obtained by the last
	 * {@link #prepareScope(ArgumentProvider, KernelStructureContext) preparation} when that
	 * preparation qualified (see {@link #getComputedProducerOutput(KernelStructureContext)});
	 * otherwise {@code null}. See {@link #getValueAt(Expression)}.
	 */
	private TraversableExpression<Double> producerOutput;

	/**
	 * Creates a ReshapeProducer that modifies the traversal axis of the input producer.
	 * This constructor is used when you want to change how the collection is traversed
	 * without changing its overall dimensional structure.
	 * 
	 * <p>The traversal axis determines which dimension is used as the primary iteration
	 * axis during collection operations. Changing this can affect performance and
	 * the order in which elements are processed.</p>
	 * 
	 * @param traversalAxis the new traversal axis (0-based index into the dimensions)
	 * @param producer the source producer to reshape
	 * 
	 * @throws UnsupportedOperationException if the producer doesn't implement Shape
	 * @throws IndexOutOfBoundsException if traversalAxis is invalid for the producer's shape
	 *
	 * <h4>Example Usage:</h4>
	 * <pre>{@code
	 * // Create a 3x4 matrix with default traversal axis 0
	 * CollectionProducer matrix = c(shape(3, 4)); // 12 elements
	 *
	 * // Change to traverse along columns (axis 1) instead of rows
	 * ReshapeProducer columnTraversal = new ReshapeProducer(1, matrix);
	 *
	 * // This affects how operations like enumeration work on the data
	 * }</pre>
	 */
	public ReshapeProducer(int traversalAxis, Producer<PackedCollection> producer) {
		this.traversalAxis = traversalAxis;
		this.producer = producer;
		init();
	}

	/**
	 * Creates a ReshapeProducer that transforms the input to have an explicit new shape.
	 * This constructor is used for explicit dimensional restructuring while preserving
	 * the total number of elements.
	 * 
	 * <p>The total size of the new shape must exactly match the total size of the
	 * input producer. This ensures no data is lost or duplicated during the reshape operation.</p>
	 * 
	 * @param shape the new traversal policy defining the target dimensions
	 * @param producer the source producer to reshape
	 * 
	 * @throws IllegalArgumentException if the total sizes don't match
	 * 
	 * <h4>Example Usage:</h4>
	 * <pre>{@code
	 * // Reshape a 1D vector into a 2D matrix
	 * CollectionProducer vector = c(1, 2, 3, 4, 5, 6); // size: 6
	 * TraversalPolicy matrixShape = shape(2, 3); // 2x3 = 6 elements
	 * ReshapeProducer matrix = new ReshapeProducer(matrixShape, vector);
	 *
	 * // Flatten a multi-dimensional array
	 * CollectionProducer tensor = c(shape(2, 2, 2)); // 8 elements
	 * TraversalPolicy flatShape = shape(8);
	 * ReshapeProducer flattened = new ReshapeProducer(flatShape, tensor);
	 * }</pre>
	 */
	public ReshapeProducer(TraversalPolicy shape, Producer<? extends PackedCollection> producer) {
		this.shape = shape;
		this.producer = (Producer<PackedCollection>) producer;

		shape(producer).requireReshape(shape);

		init();
	}

	/**
	 * Initializes the reshape operation metadata and performs validation.
	 * This method sets up operation metadata for debugging and optimization purposes,
	 * and warns about potentially inefficient operations like reshaping constants.
	 * 
	 * <p>The metadata helps with operation tracking, debugging, and optimization
	 * in complex computational graphs.</p>
	 */
	protected void init() {
		if (producer instanceof CollectionConstantComputation) {
			warn("Reshaping of constant");
		}

		if (producer instanceof OperationInfo) {
			OperationMetadata child = ((OperationInfo) producer).getMetadata();

			if (child == null) {
				return;
			} else {
				metadata = new OperationMetadata("reshape(" + child.getDisplayName() + ")",
						extendDescription(child.getShortDescription(), false));
			}

			metadata = new OperationMetadata(metadata, List.of(child));
		} else {
			metadata = new OperationMetadata("reshape", "reshape");
		}
	}

	/**
	 * Extends an operation description with reshape-specific information.
	 * This method adds information about the target shape or traversal axis
	 * to help identify and debug reshape operations.
	 * 
	 * @param description the base description to extend
	 * @param brief whether to use a brief format (excludes traversal axis details)
	 * @return the extended description with reshape information
	 */
	protected String extendDescription(String description, boolean brief) {
		if (shape != null) {
			return description + "{->" + getShape() + "}";
		} else if (!brief) {
			return description + "{->" + traversalAxis + "}";
		} else {
			return description;
		}
	}

	/**
	 * Returns the operation metadata for this reshape producer.
	 * This metadata contains information about the operation for debugging,
	 * optimization, and introspection purposes.
	 * 
	 * @return the operation metadata, or null if not initialized
	 */
	@Override
	public OperationMetadata getMetadata() { return metadata; }

	/**
	 * Returns the traversal policy representing the shape of this reshaped collection.
	 * The returned shape depends on the mode of operation:
	 * <ul>
	 *   <li>For explicit shape mode: returns the explicitly set shape, carrying the
	 *       {@link io.almostrealism.collect.TraversalOrdering} of the producer's shape when the
	 *       explicit shape has none, since the elements are still read through it</li>
	 *   <li>For traversal axis mode: returns the input shape with modified traversal axis</li>
	 * </ul>
	 * 
	 * @return the traversal policy defining the dimensions and traversal pattern
	 * @throws UnsupportedOperationException if using traversal axis mode but producer doesn't implement Shape
	 * 
	 * <h4>Example:</h4>
	 * <pre>{@code
	 * // Explicit shape mode
	 * ReshapeProducer<PackedCollection> matrix =
	 *     new ReshapeProducer<>(shape(2, 3), vectorProducer);
	 * TraversalPolicy matrixShape = matrix.getShape(); // Returns shape(2, 3)
	 * 
	 * // Traversal axis mode
	 * ReshapeProducer<PackedCollection> reordered =
	 *     new ReshapeProducer<>(1, matrixProducer);
	 * TraversalPolicy reorderedShape = reordered.getShape(); // Input shape with axis 1 traversal
	 * }</pre>
	 */
	@Override
	public TraversalPolicy getShape() {
		if (shape == null) {
			if (!(producer instanceof Shape)) {
				throw new UnsupportedOperationException();
			}

			TraversalPolicy inputShape = ((Shape) producer).getShape();
			return inputShape.traverse(traversalAxis);
		} else if (shape.getOrder() == null && getProducerOrder() != null) {
			// A reshape preserves the flat logical index, so the elements of the
			// reshaped producer are still found through the producer's ordering
			return shape.withOrder(getProducerOrder());
		} else {
			return shape;
		}
	}

	/**
	 * Returns the ordering of the explicit shape of this reshape when it is not the ordering of
	 * the reshaped producer's shape. Such an ordering maps each logical index of the reshape to
	 * a physical position of the memory of the reshaped producer, so that the same memory is read
	 * in a different order (as the transpose of a sparse matrix reads the entries of the matrix);
	 * it is not composed with the producer's own ordering.
	 *
	 * @return the ordering of the explicit shape, or {@code null} if the explicit shape has none,
	 *         carries the producer's ordering, or this reshape has no explicit shape
	 */
	protected TraversalOrdering getOwnOrder() {
		if (shape == null || shape.getOrder() == null) return null;
		return isProducerOrder(shape.getOrder()) ? null : shape.getOrder();
	}

	/**
	 * Returns whether the given ordering is the ordering of the reshaped producer's shape. The
	 * comparison is by {@link Object#equals(Object) equality}, as in
	 * {@link io.almostrealism.collect.ShapeRelations#readsSameMembers(TraversalPolicy)}: the
	 * ordering of a view is composed again each time a view of the same region is created, so an
	 * equal ordering built separately describes the same layout and must not be applied a second
	 * time as an ordering of this reshape's own.
	 *
	 * @param order the ordering to compare, which may be {@code null}
	 * @return {@code true} if the ordering is non-null and equal to the producer's ordering
	 */
	protected boolean isProducerOrder(TraversalOrdering order) {
		return order != null && order.equals(getProducerOrder());
	}

	/**
	 * Returns the ordering carried by the shape of the reshaped producer.
	 *
	 * @return the ordering of the reshaped producer's shape, or {@code null} if the producer
	 *         has none or does not describe its shape
	 */
	protected TraversalOrdering getProducerOrder() {
		return producer instanceof Shape ? ((Shape<?>) producer).getShape().getOrder() : null;
	}

	/**
	 * Returns the ordering through which generated code reads the elements of this reshape.
	 * When the {@link #getShape() shape} carries the ordering of the reshaped producer, the
	 * elements are read through that producer, so the producer's
	 * {@link Shape#getOrdering() ordering} is returned, including any binding of it to the
	 * kernel's arguments. An {@link #getOwnOrder() ordering of the explicit shape itself} is
	 * returned as bound by {@link #prepareScope(ArgumentProvider, KernelStructureContext)}.
	 *
	 * @return the ordering applied to reads of this reshape, or {@code null} if it has none
	 */
	@Override
	public TraversalOrdering getOrdering() {
		TraversalOrdering own = getOwnOrder();
		if (own != null) {
			return boundOrder == null ? own : boundOrder;
		}

		TraversalOrdering order = getShape().getOrder();
		if (isProducerOrder(order)) {
			return ((Shape<?>) producer).getOrdering();
		}

		return order;
	}

	/**
	 * Returns whether this reshape operation represents a constant value.
	 * The result depends on whether the underlying producer is constant.
	 * 
	 * @return true if the underlying producer is constant, false otherwise
	 */
	@Override
	public boolean isConstant() {
		return producer.isConstant();
	}

	@Override
	public boolean isProvider() { return producer.isProvider(); }

	/**
	 * Returns whether this reshape operation represents a zero value,
	 * which is the case exactly when the underlying producer does.
	 * 
	 * @return true if the reshaped collection represents zero values
	 */
	@Override
	public boolean isZero() {
		return Algebraic.isZero(producer);
	}

	@Override
	public boolean isIdentity(int width) {
		return Algebraic.isIdentity(width, producer);
	}

	@Override
	public boolean isDiagonal(int width) {
		return Algebraic.isDiagonal(width, producer);
	}

	@Override
	public boolean isRowMonomial() {
		return Algebraic.isRowMonomial(producer);
	}

	@Override
	public Optional<Computable> getDiagonalScalar(int width) {
		return Algebraic.getDiagonalScalar(width, producer);
	}

	@Override
	public long getParallelism() {
		if (producer instanceof ParallelProcess) {
			return ((ParallelProcess) producer).getParallelism();
		}

		return 1;
	}

	@Override
	public long getOutputSize() {
		if (producer instanceof Process) {
			return ((Process) producer).getOutputSize();
		}

		return 0;
	}

	@Override
	public long getCountLong() { return getShape().getCountLong(); }

	@Override
	public boolean isFixedCount() {
		return Countable.isFixedCount(producer);
	}

	/**
	 * Returns the underlying computation producer, unwrapping nested ReshapeProducers.
	 * This method helps optimize chains of reshape operations by accessing the
	 * root computation directly.
	 * 
	 * @return the underlying producer, or the nested computation if this wraps another ReshapeProducer
	 * 
	 * <h4>Example:</h4>
	 * <pre>{@code
	 * // Chain of reshape operations
	 * ReshapeProducer first = new ReshapeProducer(shape(2, 3), baseProducer);
	 * ReshapeProducer second = new ReshapeProducer(1, first);
	 *
	 * Producer<PackedCollection> root = second.getComputation();
	 * // Returns baseProducer, skipping the intermediate reshape
	 * }</pre>
	 */
	public Producer<PackedCollection> getComputation() {
		if (producer instanceof ReshapeProducer) {
			return ((ReshapeProducer) producer).getComputation();
		} else {
			return producer;
		}
	}

	@Override
	public Collection<Process<?, ?>> getChildren() {
		return producer instanceof Process ? List.of((Process) producer) : Collections.emptyList();
	}

	/**
	 * Returns the match root of the reshaped producer, since a reshape presents the
	 * same values under a different shape.
	 *
	 * @return the match root of the wrapped producer
	 */
	@Override
	public Producer<?> getMatchRoot() {
		return producer.getMatchRoot();
	}

	@Override
	public ReshapeProducer generate(List<Process<?, ?>> children) {
		if (children.size() != 1) return this;

		return shape == null ?
				new ReshapeProducer(traversalAxis, (Producer<PackedCollection>) children.get(0)) :
				new ReshapeProducer(shape, (Producer<PackedCollection>) children.get(0));
	}

	@Override
	public long getExpansionWidth() {
		return producer instanceof Process ? ((Process<?, ?>) producer).getExpansionWidth() : 1;
	}

	@Override
	public ParallelProcess<Process<?, ?>, Evaluable<? extends PackedCollection>> optimize(ProcessContext ctx) {
		if (producer instanceof Process) {
			return CollectionProducerParallelProcess.super.optimize(ctx);
		}

		return this;
	}

	/**
	 * Isolates this reshape, delegating to the wrapped producer when it is a {@link Process}.
	 *
	 * <p>Delegation is gated by {@link Process#isolationPermitted(java.util.function.Supplier)},
	 * the same rule every optimizer isolation path honours. A delegate the gate refuses &mdash; a
	 * {@link Process#isConstantLeaf() constant leaf} such as a zeros &mdash; is left inline rather
	 * than asked to isolate itself, which for a {@link CollectionZerosComputation} would throw.</p>
	 *
	 * @return the isolated form, or this reshape when its delegate is not isolated
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolate() {
		if (shape == null) {
			if (enableTraversalDelegateIsolation && producer instanceof Process
					&& Process.isolationPermitted(producer)) {
				Process<?, ?> isolated = ((Process<?, ?>) this.producer).isolate();

				if (isolated != producer) {
					return generateReplacement(List.of(isolated));
				}
			}

			return isIsolationPermitted() ?
					new CollectionProducerComputation.IsolatedProcess(this) :
					this;
		} else {
			if (enableShapeDelegateIsolation && producer instanceof Process
					&& Process.isolationPermitted(producer)) {
				Process<?, ?> isolated = ((Process<?, ?>) this.producer).isolate();

				if (isolated != producer) {
					return generateReplacement(List.of(isolated));
				}
			}

			return this;
		}
	}


	/**
	 * Prepares the reshaped producer, and binds any {@link #getOwnOrder() ordering of the
	 * explicit shape} to the arguments supplied by the given manager, so that the collections
	 * it reads in order to map an index are delivered to the kernel.
	 *
	 * <p>When the reshaped producer is a single-work-item {@link Computation} that is not
	 * traversable, and the kernel being prepared is also a single work item, its output
	 * variable is retained, so that {@link #getValueAt(Expression)} can read the
	 * computation's result within that kernel (see
	 * {@link #getComputedProducerOutput(KernelStructureContext)}).</p>
	 *
	 * <p>As a consequence, {@link #isTraversable()} depends on preparation state: the same
	 * reshape reports not traversable before preparation and after
	 * {@link #resetArguments(Set)}, and traversable while prepared. This applies to every
	 * such reshape, not only to the bodies of compiled loops, so the
	 * computation's scope becomes a requirement of each kernel that reads the reshape rather
	 * than an argument evaluated once on the host. A reshape shared by two kernels reads the
	 * output variable of whichever kernel prepared it last, as {@link #boundOrder} does.
	 * Recognising such a reshape when arguments are converted to required scopes, so that
	 * traversability no longer depends on preparation, is tracked as a follow-up.</p>
	 *
	 * @param manager the provider of the kernel's arguments
	 * @param context the kernel structure context for the compilation
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		if (producer instanceof ScopeLifecycle) {
			((ScopeLifecycle) producer).prepareScope(manager, context);
		}

		TraversalOrdering own = getOwnOrder();
		boundOrder = own == null ? null : own.bind(manager);
		producerOutput = own == null ? getComputedProducerOutput(context) : null;
	}

	/**
	 * Returns the output variable of the reshaped producer when it is a {@link Computation}
	 * whose values cannot be expressed inline, so that a reader must refer to the memory the
	 * computation's own scope writes. The producer must already be prepared for the kernel.
	 *
	 * <p>Reading the output variable makes the computation's scope a requirement of the
	 * kernel, executed by every work item of that kernel at that work item's own index.
	 * That computes the whole result only when both the kernel and the computation consist
	 * of a single work item; otherwise each work item would compute, and race to write, a
	 * different part of the result than the one it reads. In every other case the reshape
	 * remains an argument whose producer is evaluated in a kernel of its own.</p>
	 *
	 * @param context the kernel structure context of the kernel being prepared
	 * @return the producer's output variable, or {@code null} if the producer is traversable,
	 *         is not a computation, has no traversable output variable, or either the kernel
	 *         or the producer is not known to consist of a single work item
	 */
	protected TraversableExpression<Double> getComputedProducerOutput(KernelStructureContext context) {
		if (producer instanceof TraversableExpression &&
				((TraversableExpression<?>) producer).isTraversable()) {
			return null;
		}

		if (!(producer instanceof Computation)) return null;
		if (context == null || context.getKernelMaximum().orElse(0) != 1
				|| !Countable.isFixedCount(producer)
				|| Countable.countLong(producer) != 1) {
			return null;
		}

		Variable<?, ?> output = ((Computation<?>) producer).getOutputVariable();
		return output instanceof TraversableExpression ? (TraversableExpression<Double>) output : null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Binding an {@link #getOwnOrder() ordering of the explicit shape} obtains the
	 * {@link TraversalOrdering#getArgumentCount() arguments that ordering reads}. A reshaped
	 * producer that is a {@link Process} is a {@link #getChildren() child} of this reshape, so
	 * the arguments preparing it obtains are counted at its own position of the process tree;
	 * any other reshaped producer is prepared outside of that tree, so what preparing it obtains,
	 * as {@link ScopeLifecycle#getPreparedArgumentBound(Stream, int)} counts it, is reported
	 * here.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		TraversalOrdering own = getOwnOrder();
		int count = own == null ? 0 : own.getArgumentCount();
		if (producer instanceof Process || count > cap) return count;

		return (int) Math.min(Integer.MAX_VALUE, (long) count +
				ScopeLifecycle.getPreparedArgumentBound(Stream.of(producer), cap - count));
	}

	@Override
	public void resetArguments() {
		ScopeLifecycle.resetArguments(this);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also discards the ordering bound by
	 * {@link #prepareScope(ArgumentProvider, KernelStructureContext)}.</p>
	 */
	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		boundOrder = null;
		producerOutput = null;
		ScopeLifecycle.resetArguments(Stream.of(producer), visited);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A reshape reads the element at the same flat index of the reshaped producer (see
	 * {@link #getValueAt(Expression)}), so membership is the producer's, including that of any
	 * {@link io.almostrealism.collect.TraversalOrdering} the producer's shape carries. A producer
	 * that cannot answer membership itself is treated as defining every non-negative index. A
	 * reshape with an {@link #getOwnOrder() ordering of its own} has the membership of that
	 * ordering.</p>
	 */
	@Override
	public Expression<Boolean> containsIndex(Expression<Integer> index) {
		if (getOwnOrder() != null) return getOrdering().containsIndex(index);

		return producer instanceof IndexSet ?
				((IndexSet) producer).containsIndex(index) :
				TraversableExpression.super.containsIndex(index);
	}

	@Override
	public Expression<Double> getValue(Expression... pos) {
		return getValueAt(getShape().index(pos));
	}

	/**
	 * Returns the element of the reshaped producer at the same flat index.
	 *
	 * <p>A reshape with an {@link #getOwnOrder() ordering of its own} reads the producer's
	 * memory in a different order, which the logical elements of the producer cannot express.
	 * It is therefore {@link #isTraversable() not traversable}: a kernel reads it from memory
	 * through {@link #getOrdering() its ordering}, and asking it for an expression is an
	 * error. This is a postponed limitation rather than a necessity; {@link #isTraversable()}
	 * describes what making such a reshape traversable requires.</p>
	 *
	 * <p>When the reshaped producer is a {@link Computation} that cannot be expressed inline,
	 * and {@link #getComputedProducerOutput(KernelStructureContext)} found both it and the
	 * kernel to be a single work item, the element is read from the computation's output
	 * variable in the kernel prepared by
	 * {@link #prepareScope(ArgumentProvider, KernelStructureContext)}. That reference makes the
	 * computation's scope a requirement of the kernel which reads it, exactly as when the
	 * computation is read without a reshape, so its result is computed wherever the kernel
	 * reads it, including on every iteration of a compiled loop. Without it, the reshape would
	 * be an argument evaluated on the host before the kernel is dispatched, once for the
	 * whole kernel.</p>
	 *
	 * @param index the flat index
	 * @return the element of the reshaped producer at the same flat index, or {@code null} only
	 *         when this reshape has no ordering of its own and the reshaped producer is neither
	 *         a {@link TraversableExpression} nor a {@link Computation} prepared as described above
	 * @throws UnsupportedOperationException if this reshape has an ordering of its own
	 */
	@Override
	public Expression<Double> getValueAt(Expression index) {
		if (getOwnOrder() != null) {
			throw new UnsupportedOperationException("A reshape with an ordering of its own " +
					"is not traversable and must be read from memory through its ordering");
		}

		if (producerOutput != null) return producerOutput.getValueAt(index);
		return producer instanceof TraversableExpression ? ((TraversableExpression) producer).getValueAt(index) : null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The offset is the reshaped producer's, since a reshape reads the same flat index. A
	 * reshape with an {@link #getOwnOrder() ordering of its own} reads a different element of
	 * the producer at each index, so it reports no offset. Reporting the offset the ordering
	 * implies is postponed along with traversability of such a reshape; see
	 * {@link #isTraversable()}.</p>
	 */
	@Override
	public Expression uniqueNonZeroOffset(Index globalIndex, Index localIndex, Expression<?> targetIndex) {
		if (getOwnOrder() != null) return null;

		return producer instanceof TraversableExpression ?
				((TraversableExpression) producer).uniqueNonZeroOffset(globalIndex, localIndex, targetIndex) :
				null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A reshape is traversable when the reshaped producer is, unless it has an
	 * {@link #getOwnOrder() ordering of its own}, whose elements are read from memory. Once
	 * prepared for a single-work-item kernel, a reshape of a single-work-item
	 * {@link Computation} is also traversable, since {@link #getValueAt(Expression)} reads the
	 * computation's output variable.</p>
	 *
	 * <p>That exception is a limitation of this class, not of the operation, and it is
	 * deliberately postponed. A reshape with an ordering of its own <em>should</em> be
	 * traversable: {@link #getValueAt(Expression)} could map the index through the ordering and
	 * read the reshaped producer at the resulting position, and
	 * {@link #uniqueNonZeroOffset(Index, Index, Expression)} could report the offset the
	 * ordering implies. Doing so needs a way to read a {@link TraversableExpression} at a
	 * position of its memory rather than at a logical index (the two differ whenever the
	 * reshaped producer carries an ordering itself, as a sparse matrix does), which
	 * {@link TraversableExpression} does not offer today. Until it does, such a reshape is read
	 * from memory through {@link #getOrdering() its ordering}, which is correct for every
	 * producer but prevents the producer's expression from being inlined into a consumer.</p>
	 */
	@Override
	public boolean isTraversable() {
		if (getOwnOrder() != null) return false;
		if (producerOutput != null) return true;
		if (producer instanceof TraversableExpression) return ((TraversableExpression) producer).isTraversable();
		return false;
	}

	/**
	 * A reshape only reinterprets the layout of its producer's values, so its delta is that
	 * of the underlying producer: the Jacobian and a delta that keeps the output axis are
	 * presented in this reshape's shape, and the weight of the output axis is presented in
	 * the underlying producer's shape. A target that this reshape cannot depend on, or is,
	 * is left to the general implementation.
	 */
	@Override
	public CollectionProducer delta(Producer<?> target, ReduceAxis axis, Producer<PackedCollection> weight) {
		if (!(producer instanceof CollectionProducer) || cannotMatch(target) || refersTo(target)) {
			return CollectionProducerParallelProcess.super.delta(target, axis, weight);
		}

		CollectionProducer underlying = (CollectionProducer) producer;

		if (axis == ReduceAxis.NONE) {
			CollectionProducer jacobian = underlying.delta(target);
			if (shape == null) {
				return traverse(traversalAxis, jacobian);
			}

			return (CollectionProducer) reshape(shape.append(shape(target)), jacobian);
		} else if (axis == ReduceAxis.OUT) {
			return underlying.delta(target, axis,
					weight == null ? null : reshape(underlying.getShape(), weight));
		}

		return underlying.delta(target, axis, weight).reshape(getShape());
	}

	/**
	 * A reshape only reinterprets the shape of the underlying producer, so it is a
	 * reduction exactly when that producer is.
	 */
	@Override
	public boolean isReduction() {
		return CollectionProducer.isReduction(producer);
	}

	/**
	 * Creates a new ReshapeProducer with a different traversal axis.
	 * This method provides a fluent interface for changing traversal patterns
	 * while optimizing for cases where the change can be applied directly to
	 * the underlying producer.
	 * 
	 * <p>A reshape with an {@link #getOwnOrder() ordering of its own} keeps that ordering on the
	 * new traversal of its shape, since the reshaped producer reads its memory in another
	 * order.</p>
	 *
	 * @param axis the new traversal axis to use
	 * @return a new ReshapeProducer with the specified traversal axis
	 * 
	 * <h4>Usage:</h4>
	 * <pre>{@code
	 * ReshapeProducer matrix = new ReshapeProducer(shape(3, 4), baseProducer);
	 *
	 * // Change to traverse along axis 1 (columns)
	 * CollectionProducer columnTraversal = matrix.traverse(1);
	 * }</pre>
	 */
	@Override
	public CollectionProducer traverse(int axis) {
		if (getOwnOrder() != null) {
			// Shape equality ignores ordering, so the reshaped producer cannot stand in for this view
			return new ReshapeProducer(getShape().traverse(axis), producer);
		}

		if (shape == null || shape(producer).traverse(0).equals(getShape().traverse(0))) {
			if (producer instanceof CollectionProducerComputation) {
				return ((CollectionProducerComputation) producer).traverse(axis);
			}
			return new ReshapeProducer(axis, producer);
		} else {
			return new ReshapeProducer(axis, this);
		}
	}

	/**
	 * Creates a new ReshapeProducer with an explicit target shape.
	 * This method provides a fluent interface for chaining reshape operations
	 * while optimizing by applying the reshape directly to the underlying producer
	 * when possible.
	 * 
	 * <p>A reshape with an {@link #getOwnOrder() ordering of its own} applies that ordering to a
	 * new shape that has none: the ordering maps each flat index to a position of the reshaped
	 * producer's memory, and a reshape preserves flat indices. A new shape with an ordering of
	 * its own addresses the same memory directly.</p>
	 *
	 * @param shape the new traversal policy defining the target dimensions
	 * @return a new ReshapeProducer with the specified shape
	 * @throws IllegalArgumentException if the new shape has incompatible total size
	 * 
	 * <h4>Usage:</h4>
	 * <pre>{@code
	 * ReshapeProducer intermediate = new ReshapeProducer(1, baseProducer);
	 *
	 * // Further reshape to a specific 2D layout
	 * CollectionProducer finalShape =
	 *     intermediate.reshape(shape(2, 6));
	 * }</pre>
	 */
	@Override
	public CollectionProducer reshape(TraversalPolicy shape) {
		TraversalOrdering own = getOwnOrder();
		if (own != null) {
			// An ordering maps flat indices, which a reshape preserves, to the producer's memory
			return new ReshapeProducer(shape.getOrder() == null ? shape.withOrder(own) : shape, producer);
		}

		if (producer instanceof CollectionProducerComputation) {
			return ((CollectionProducerComputation) producer).reshape(shape);
		}
		return new ReshapeProducer(shape, producer);
	}

	/**
	 * Returns an evaluable that evaluates the underlying producer and re-views its result
	 * with the configured shape, or along the configured traversal axis.
	 *
	 * <p>The reshape only changes the handle, never the contents, so for a kernel-backed
	 * producer it is attached as a {@link HardwareEvaluable#setResultProcessor result
	 * processor}: when this producer is an argument of a dependent kernel, the underlying
	 * dispatch stays chained on the device and the reshaped handle is delivered with its
	 * completion, instead of the kernel being completed on the host before every such
	 * dispatch.</p>
	 *
	 * @return the evaluable for this reshape
	 */
	@Override
	public Evaluable<PackedCollection> get() {
		Evaluable<PackedCollection> ev = producer.get();

		if (ev instanceof Provider) {
			return p((Provider) ev, v -> apply((PackedCollection) v));
		}

		HardwareEvaluable<PackedCollection> hev = new HardwareEvaluable<>(producer::get, null, null, false);
		hev.setResultProcessor(this::apply);
		return hev;
	}

	@Override
	public void destroy() { Destroyable.destroy(producer); }

	@Override
	public String signature() {
		String signature = Signature.of(getComputation());
		if (signature == null) return null;

		return signature + "|" + getShape().toStringDetail();
	}

	/**
	 * Returns a detailed description of this reshape operation including shape information.
	 * This method provides comprehensive debugging information about the reshape operation,
	 * including the target shape and its detailed traversal policy.
	 * 
	 * @return a detailed description string combining operation description and shape details
	 */
	@Override
	public String describe() {
		return description() + " | " + getShape().toStringDetail();
	}

	/**
	 * Returns a concise description of this reshape operation.
	 * The description format varies based on the type of underlying producer
	 * and includes information about the target shape or traversal axis.
	 * 
	 * @return a concise description of the reshape operation
	 */
	@Override
	public String description() {
		if (producer instanceof CollectionProviderProducer) {
			return "p" + getShape().toString();
		} else if (producer instanceof DescribableParent) {
			return extendDescription(((DescribableParent) producer).description(), true);
		} else {
			return extendDescription(Describable.describe(producer), true);
		}
	}

	/**
	 * Applies the reshape transformation to a concrete Shape instance.
	 * This method performs the actual reshaping logic, choosing between
	 * traversal axis modification and explicit shape transformation based
	 * on the operation mode.
	 * 
	 * @param in the input collection to transform
	 * @return the reshaped result
	 */
	private PackedCollection apply(PackedCollection in) {
		if (shape == null) {
			if (enableTraversalShapeValidation && producer instanceof Shape &&
					getShape().isFixedCount() &&
					getShape().getTotalSizeLong() != in.getShape().getTotalSizeLong()) {
				throw new IllegalArgumentException();
			}

			return in.reshape(in.getShape().traverse(traversalAxis));
		} else {
			return in.reshape(shape);
		}
	}
}
