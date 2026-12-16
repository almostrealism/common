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

package org.almostrealism.algebra.computations;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.OrderingSegments;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.RepeatedProducerComputation;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * The product of a matrix whose {@link TraversalOrdering} {@link TraversalOrdering#segments(int)
 * enumerates its rows}, such as a sparse matrix read through a
 * {@link org.almostrealism.collect.CompressedRowTraversalOrdering}, with a vector or a matrix:
 * for each output element, the sum over the stored entries of one row of the entry times the
 * input element it selects.
 *
 * <h2>Mathematical Operation</h2>
 * <p>For a matrix of shape {@code (count, n)} and an input of shape {@code (n)} or
 * {@code (n, width)}:</p>
 * <pre>
 * output[i, w] = sum(q = start(i) .. start(i) + length(i) - 1) matrix[position(q)] * input[offset(q), w]
 * </pre>
 * <p>where {@code start}, {@code length}, {@code offset} and {@code position} are the
 * {@link OrderingSegments enumeration} of the rows of the matrix, and {@code matrix[p]} is the
 * entry at physical position {@code p}. For a compressed-sparse-row matrix the position of each
 * member is the member itself; for the transpose of one, whose rows are the columns of the
 * original matrix, each member is read where the original matrix stores it. This is the same
 * value as the dense product of the matrix read through its ordering, but visits each stored
 * entry once and never forms a logical
 * index of the matrix, so it applies to matrices whose logical size exceeds the range of an
 * {@code int}.</p>
 *
 * <h2>Generated Code Structure</h2>
 * <p>One kernel thread computes one output element, writing it exactly once, with no atomics.
 * The loop bound is read from device memory, so each thread runs as many iterations as its row
 * has entries:</p>
 * <pre>
 * out[g] = 0.0;
 * for (int k = 0; k &lt; length(i);) {
 *     out[g] = out[g] + matrix[position(start(i) + k)] * input[offset(start(i) + k) * width + w];
 *     k = k + 1;
 * }
 * </pre>
 * <p>where {@code i = g / width} and {@code w = g % width}.</p>
 *
 * <p>On a backend that assigns several lanes to each work item (see
 * {@link io.almostrealism.kernel.KernelStructureContext#getLaneCount()}), such as the SIMD group of
 * a Metal kernel, the members of each row are instead distributed across the {@code L} lanes of its
 * work item, so that a long row is read by the whole group, each step reading adjacent entries:</p>
 * <pre>
 * int n = length(i);
 * double acc = 0.0;
 * for (int s = 0; s * L + lane &lt; n;) {
 *     acc = acc + matrix[position(start(i) + s * L + lane)] * input[offset(start(i) + s * L + lane) * width + w];
 *     s = s + 1;
 * }
 * double sum = simd_sum(acc);
 * if (lane == 0) out[g] = sum;
 * </pre>
 * <p>See {@link #getSummedTermCount(Expression)} and
 * {@link org.almostrealism.collect.computations.CollectionProducerComputationBase#getLaneAccumulation}.
 * The ordering is
 * {@link TraversalOrdering#bind(ArgumentProvider) bound} to the arguments of the kernel when its
 * scope is prepared, so any collection it reads (for a compressed-sparse-row ordering, the row
 * offsets and columns) is delivered to the kernel.</p>
 *
 * <p>Because the iteration count is not known when the computation is built, the value of an
 * element cannot be unrolled into the expression of a consumer. This computation is therefore
 * not a {@link TraversableExpression}: its consumers read its output rather than its expression,
 * whether or not the optimizer isolates it.</p>
 *
 * @see LoopedWeightedSumComputation
 * @see org.almostrealism.algebra.MatrixFeatures#matmul(Producer, Producer)
 *
 * @author Michael Murray
 */
public class SegmentedWeightedSumComputation extends RepeatedProducerComputation {
	/** Position of the matrix among the traversable arguments. */
	private static final int MATRIX = 1;

	/** Position of the gathered input among the traversable arguments. */
	private static final int INPUT = 2;

	/** The number of input columns, each reduced independently into an output column. */
	private final int width;

	/**
	 * The shape through which the matrix is read, carrying its ordering. It is the shape of the
	 * matrix operand, except for the {@link #deltaDependent Jacobian-vector product} with respect
	 * to the matrix, whose operand is the tangent of the stored entries alone and is read through
	 * the shape of the matrix it perturbs.
	 */
	private final TraversalPolicy matrixShape;

	/** The enumeration of the rows, bound to the arguments of the kernel being compiled. */
	private OrderingSegments segments;

	/**
	 * Creates the product of the given matrix with the given input.
	 *
	 * @param name   the computation name
	 * @param width  the number of input columns, 1 for a vector; the output has shape
	 *               {@code (rows, width)}, as the dense product does
	 * @param matrix the matrix, of shape {@code (rows, n)}, whose ordering enumerates segments of
	 *               length {@code n}
	 * @param input  the input, {@code width} values for each of the {@code n} columns of the matrix
	 * @throws IllegalArgumentException if the matrix is not two-dimensional, its ordering does not
	 *         enumerate its rows, or {@code width} is not positive
	 */
	public SegmentedWeightedSumComputation(String name, int width,
										   Producer<PackedCollection> matrix,
										   Producer<PackedCollection> input) {
		this(name, CollectionFeatures.getInstance().shape(matrix), width, matrix, input);
	}

	/**
	 * Creates the product of a matrix of the given shape with the given input.
	 *
	 * @param name        the computation name
	 * @param matrixShape the shape of the matrix, carrying its ordering
	 * @param width       the number of input columns
	 * @param matrix      the matrix
	 * @param input       the input
	 */
	private SegmentedWeightedSumComputation(String name, TraversalPolicy matrixShape, int width,
											Producer<PackedCollection> matrix,
											Producer<PackedCollection> input) {
		super(name, outputShape(matrixShape, width), 1, matrix, input);
		this.width = width;
		this.matrixShape = matrixShape;
	}

	/**
	 * Returns the output shape for a matrix of the given shape and the given width, rejecting a
	 * matrix whose rows cannot be enumerated and a non-positive width before either reaches the
	 * index arithmetic of the kernel.
	 *
	 * @param matrixShape the shape of the matrix, carrying its ordering
	 * @param width       the number of input columns
	 * @return {@code (rows, width)}, which for a vector input ({@code width} 1) is
	 *         {@code (rows, 1)}, the shape of the dense product
	 * @throws IllegalArgumentException if the matrix is not two-dimensional, its ordering does not
	 *         enumerate its rows, or {@code width} is not positive
	 */
	private static TraversalPolicy outputShape(TraversalPolicy matrixShape, int width) {
		if (matrixShape.getDimensions() != 2 || width <= 0) {
			throw new IllegalArgumentException("Cannot multiply " + matrixShape + " by " + width + " columns");
		}

		TraversalOrdering order = matrixShape.getOrder();
		if (order == null || order.segments(matrixShape.length(1)).isEmpty()) {
			throw new IllegalArgumentException("The ordering of " + matrixShape + " does not enumerate its rows");
		}

		return new TraversalPolicy(matrixShape.length(0), width).traverseEach();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also binds the ordering of the matrix to the arguments of the kernel, and obtains the
	 * enumeration of its rows from the bound {@link #getMatrixOrdering() ordering of the
	 * matrix}.</p>
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		super.prepareScope(manager, context);
		segments = getMatrixOrdering().bind(manager).segments(matrixShape.length(1)).orElseThrow();
	}

	/**
	 * Returns the ordering whose segments enumerate the rows of the matrix. When the operand is
	 * the matrix itself, that is the {@link Shape#getOrdering() ordering through which the matrix
	 * is read}, so that the position of each member is where it is stored in memory even when the
	 * matrix's entries are themselves stored through an ordering. The tangent of the entries is
	 * indexed by the members of the matrix's own ordering.
	 *
	 * <p>The {@link #inputGradient transpose} reads the same operand through the ordering of the
	 * transpose rather than the operand's own ordering. Its members address the entries of the
	 * operand where the operand's shape stores them, so the ordering of the transpose is read
	 * {@link Shape#getOrdering(TraversalOrdering) as the operand reads it}, as a reshape with an
	 * ordering of its own is. For a provided collection, directly or through a delegate, that is
	 * the collection's memory. The resolution is {@link Shape#readOrdering(TraversalOrdering)},
	 * which {@link SegmentedScatterAddComputation} shares.</p>
	 *
	 * @return the ordering of the matrix, which both binding and argument counting use
	 */
	protected TraversalOrdering getMatrixOrdering() {
		Producer<?> matrix = getInputs().get(MATRIX);
		TraversalOrdering order = matrixShape.getOrder();
		return matrix instanceof Shape ? ((Shape<?>) matrix).readOrdering(order) : order;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also counts the {@link TraversalOrdering#getArgumentCount() arguments} binding the
	 * {@link #getMatrixOrdering() ordering of the matrix} obtains.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		return (int) Math.min(Integer.MAX_VALUE, (long) super.getScopeArgumentCount(cap) + getMatrixOrdering().getArgumentCount());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also discards the enumeration bound by
	 * {@link #prepareScope(ArgumentProvider, KernelStructureContext)}.</p>
	 */
	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		super.resetArguments(visited);
		segments = null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also includes the {@link #matrixShape shape through which the matrix is read} and the
	 * {@link TraversalOrdering#signature() signature} of the {@link #getMatrixOrdering() ordering
	 * of the matrix}, the same ordering that is compiled into the kernel and whose arguments are
	 * bound in {@link #prepareScope(ArgumentProvider, KernelStructureContext)}. That ordering need
	 * not belong to any input: the {@link #deltaDependent Jacobian-vector product} with respect to
	 * the matrix reads a dense tangent through it, and when the matrix's entries are stored
	 * through an inherited ordering it is the composition of both. An ordering without a
	 * signature, such as one that reads its row offsets from a collection, leaves this
	 * computation without one, so its kernel is never reused for a matrix of another
	 * structure.</p>
	 *
	 * @return the signature, or null if the kernel must not be reused
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		String ordering = getMatrixOrdering().signature();
		if (signature == null || ordering == null) return null;
		return signature + "|matrix=" + matrixShape.signature() + "|order=" + ordering;
	}

	/**
	 * Returns zero: every output element starts the reduction empty.
	 *
	 * @param args  the traversable arguments
	 * @param index the position within the output block
	 * @return the constant {@code 0.0}
	 */
	@Override
	protected Expression<?> getInitialValue(TraversableExpression[] args, Expression index) {
		return new DoubleConstant(0.0);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>This product emits nothing verbatim into a consumer: its iteration count is read from
	 * device memory, so it is not a {@link TraversableExpression} and its consumers read its
	 * output from memory rather than inlining its expression (see the class documentation). Its
	 * width is therefore the default {@code 1}, whatever the size of the matrix. A matmul over a
	 * matrix whose ordering enumerates its rows (a sparse matrix) routes through this computation
	 * and so inherits this width.</p>
	 */
	@Override
	public long getExpansionWidth() {
		return 1;
	}

	/**
	 * Continues while the loop index is within the row of the current kernel thread, whose
	 * length is read from device memory.
	 *
	 * @param args  the traversable arguments
	 * @param index the position within the row
	 * @return {@code index < length(i)}
	 */
	@Override
	protected Expression<Boolean> getCondition(TraversableExpression[] args, Expression index) {
		return index.lessThan(segments.length(rowOf(new KernelIndex())));
	}

	/**
	 * Returns the row reduced by the kernel thread computing the given output element.
	 *
	 * @param outputIndex the flat index of the output element
	 * @return the row, {@code outputIndex / width}
	 */
	private Expression<?> rowOf(Expression<?> outputIndex) {
		return outputIndex.divide(width);
	}

	/**
	 * Returns the accumulated value after one more member of the row handled by the current
	 * kernel thread. The entry is read at the physical position of the member, not through the
	 * logical index of the ordering.
	 *
	 * <p>An operand whose shape carries an ordering (the sparse matrix itself) is read from its
	 * memory at that position. An operand without one (the tangent of the stored entries, with one
	 * element per entry) is indexed by physical position, so the position is its own logical
	 * index and it is read as any other argument is: from memory when it is stored, and from its
	 * expression when it is a computation, such as a constant tangent, whose values are never
	 * written to memory.</p>
	 *
	 * @param args        the traversable arguments, where {@code args[0]} is the output
	 * @param globalIndex the index of the output element
	 * @param localIndex  the position of the member within its row
	 * @return the output element plus {@code matrix[position(q)] * input[offset(q), w]}
	 */
	@Override
	protected Expression<?> getExpression(TraversableExpression[] args, Expression globalIndex, Expression localIndex) {
		Expression<?> currentValue = getCurrentOutputValue(getOutputVariable(), globalIndex);
		return currentValue.add(getTerm(args, globalIndex, localIndex));
	}

	/**
	 * Returns the number of stored entries in the row of the given output element, read from
	 * device memory, so that a kernel that {@link RepeatedProducerComputation#getSummedTermCount
	 * distributes the terms of a sum} across the lanes of a work item can bound each lane's loop.
	 *
	 * @param index the index of the output element
	 * @return {@code length(i)}, for {@code i = index / width}
	 */
	@Override
	protected Expression<?> getSummedTermCount(Expression<?> index) {
		return segments.length(rowOf(index));
	}

	/**
	 * Returns the term the member at the given position of the row contributes to the output
	 * element, the same term each iteration of the loop adds.
	 *
	 * @param index  the index of the output element
	 * @param member the position of the member within its row
	 * @return {@code matrix[position(q)] * input[offset(q), w]}
	 */
	@Override
	protected Expression<?> getSummedTerm(Expression<?> index, Expression<?> member) {
		return getTerm(getTraversableArguments(index), index, member);
	}

	/**
	 * Returns the term one member of the row handled by the current kernel thread contributes to
	 * the output element: the entry, read at the physical position of the member, times the input
	 * element its column selects. See {@link #getExpression(TraversableExpression[], Expression, Expression)}
	 * for how each operand is read.
	 *
	 * @param args        the traversable arguments, where {@code args[0]} is the output
	 * @param globalIndex the index of the output element
	 * @param localIndex  the position of the member within its row
	 * @return {@code matrix[position(q)] * input[offset(q), w]}
	 */
	private Expression<?> getTerm(TraversableExpression[] args, Expression<?> globalIndex, Expression<?> localIndex) {
		Expression<?> member = segments.start(rowOf(globalIndex)).add(localIndex);
		Expression<?> column = segments.offset(member);
		Expression<?> gathered = args[INPUT].getValueAt(column.multiply(width).add(globalIndex.imod(width)));
		Expression<?> position = segments.position(member);
		Expression<?> entry = shape(getInputs().get(MATRIX)).getOrder() == null ? args[MATRIX].getValueAt(position)
				: getArgumentForInput(getInputs().get(MATRIX)).reference(position);
		Expression<Boolean> stored = segments.contains(member);
		if (!stored.booleanValue().orElse(false)) entry = Conditional.of(stored, entry, new DoubleConstant(0.0));
		return entry.multiply(gathered);
	}

	/**
	 * Always returns true, advising the optimizer to compile this computation as a kernel of its
	 * own: the iteration count is read from device memory, so a consumer cannot unroll the loop
	 * into its own expression. The advice is not needed for correctness: the ordering is bound in
	 * {@link #prepareScope(ArgumentProvider, KernelStructureContext)} of whichever scope compiles
	 * this computation, so it gives the same result when it is not isolated.
	 *
	 * @param context the process context
	 * @return always true
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		return true;
	}

	/**
	 * Creates the product of new operands with the same width, in the order matrix, input, reading
	 * the matrix through the same shape as this product.
	 *
	 * @param children the output followed by the two operands
	 * @return the new computation
	 */
	@Override
	public SegmentedWeightedSumComputation generate(List<Process<?, ?>> children) {
		return new SegmentedWeightedSumComputation(getName(), matrixShape, width,
				(Producer<PackedCollection>) children.get(MATRIX),
				(Producer<PackedCollection>) children.get(INPUT));
	}

	/**
	 * Differentiates this product, which is bilinear in the matrix and the input, without forming
	 * its Jacobian: each reduced delta is a computation over the stored entries alone, as the
	 * product itself is, and so applies to a matrix whose logical size exceeds the range of an
	 * {@code int}.
	 * <ul>
	 *   <li>{@link ReduceAxis#OUT}, input: the gradient {@code Aᵀ·g} of the upstream gradient
	 *       {@code g}, which is the product of the {@link CollectionProducer#transpose()
	 *       transpose} of the matrix, read over the same memory, with {@code g}. It has the shape
	 *       of the input and is passed on to the input's own delta.</li>
	 *   <li>{@link ReduceAxis#OUT}, matrix: the gradient of each stored entry {@code k},
	 *       {@code Σ_w g[row(k), w] · input[column(k), w]}, which is the
	 *       {@link SegmentedOuterProductComputation outer product} of {@code g} and the input
	 *       restricted to the stored entries. It has one element per stored entry, in their
	 *       physical order, rather than the logical shape of the matrix: a sparse matrix is
	 *       parameterised by its entries alone (see {@link ReduceAxis} on targets that store
	 *       fewer members than their logical size).</li>
	 *   <li>{@link ReduceAxis#IN}, input: the product of the matrix with the input's own
	 *       input-reduced delta of the tangent.</li>
	 *   <li>{@link ReduceAxis#IN}, matrix: the product with the input of a matrix whose stored
	 *       entries are the tangent, which therefore has one element per stored entry.</li>
	 * </ul>
	 * <p>The full Jacobian ({@link ReduceAxis#NONE}) of a sparse product has no reduced form and is
	 * passed to the general implementation, which refuses it with an
	 * {@link UnsupportedOperationException} because this computation is not a
	 * {@link TraversableExpression}. Any case the rules above do not cover is likewise passed to
	 * the general implementation: a matrix that depends on the target without being it, a target both operands depend on, an ordering that
	 * cannot form the transpose or the row of each entry, and a tangent of another size.</p>
	 */
	@Override
	protected CollectionProducer deltaDependent(Producer<?> target, ReduceAxis axis, Producer<PackedCollection> weight) {
		Producer<PackedCollection> matrix = getInputs().get(MATRIX);
		Producer<PackedCollection> input = getInputs().get(INPUT);
		if (axis == ReduceAxis.NONE) return super.deltaDependent(target, axis, weight);

		if (matrix.cannotMatch(target)) {
			CollectionProducer delta = axis == ReduceAxis.OUT ? inputGradient(target, weight) : inputTangent(target, weight);
			if (delta != null) return delta;
		} else if (matrix.refersTo(target) && input.cannotMatch(target)) {
			CollectionProducer delta = axis == ReduceAxis.OUT ? entryGradient(weight) : entryTangent(weight);
			if (delta != null) return delta;
		}

		return super.deltaDependent(target, axis, weight);
	}

	/**
	 * Returns the gradient with respect to the target of the input, {@code Aᵀ·g} passed on to the
	 * input's own output-reduced delta. The transpose is the product of the same matrix operand
	 * read through the ordering that {@link TraversalOrdering#transpose(int, int) the ordering of
	 * the matrix describes for its transpose}, which is the view
	 * {@link CollectionProducer#transpose()} forms over the same memory. The gradient is therefore
	 * itself a product over the stored entries and reflects any later change to their values.
	 *
	 * <p>The transpose is formed from {@link #matrixShape}, not from the shape of the operand:
	 * the operand of the {@link #entryTangent Jacobian-vector product with respect to the matrix}
	 * is the tangent of the stored entries alone, which has one element per entry and no
	 * ordering of its own, and is read through the shape of the matrix it perturbs.</p>
	 *
	 * @param target the producer with respect to which to differentiate
	 * @param weight the upstream gradient, in the shape of this product, or null for ones
	 * @return the gradient, or null if the ordering of the matrix cannot describe a transpose
	 *         whose rows it enumerates
	 */
	private CollectionProducer inputGradient(Producer<?> target, Producer<PackedCollection> weight) {
		int rows = matrixShape.length(0);
		int cols = matrixShape.length(1);
		Optional<TraversalOrdering> transposeOrder = matrixShape.getOrder().transpose(rows, cols);
		if (transposeOrder.isEmpty() || transposeOrder.get().segments(rows).isEmpty()) return null;

		TraversalPolicy transposeShape = new TraversalPolicy(transposeOrder.get(), cols, rows);
		CollectionProducer gradient = new SegmentedWeightedSumComputation(getName() + "Transpose",
				transposeShape, width, getInputs().get(MATRIX), upstream(weight));
		return c(getInputs().get(INPUT)).delta(target, ReduceAxis.OUT,
				gradient.reshape(shape(getInputs().get(INPUT))));
	}

	/**
	 * Returns the Jacobian-vector product with respect to the target of the input: the product of
	 * the matrix with the input's own input-reduced delta of the tangent.
	 *
	 * @param target  the producer with respect to which to differentiate
	 * @param tangent the tangent, in the shape of the target, or null for a tangent of ones, which
	 *                the input's own delta forms
	 * @return the product
	 */
	private CollectionProducer inputTangent(Producer<?> target, Producer<PackedCollection> tangent) {
		Producer<PackedCollection> input = getInputs().get(INPUT);
		return new SegmentedWeightedSumComputation(getName(), matrixShape, width, getInputs().get(MATRIX),
				c(input).delta(target, ReduceAxis.IN, tangent).reshape(shape(input)));
	}

	/**
	 * Returns the gradient of each stored entry of the matrix, the outer product of the upstream
	 * gradient and the input restricted to the stored entries.
	 *
	 * @param weight the upstream gradient, in the shape of this product, or null for ones
	 * @return the gradient, one element per stored entry, or null if the ordering cannot form the
	 *         row of each entry
	 */
	private CollectionProducer entryGradient(Producer<PackedCollection> weight) {
		if (matrixShape.getOrder().memberSegments(matrixShape.length(1)).isEmpty()) return null;
		return new SegmentedOuterProductComputation(getName() + "EntryGradient", matrixShape, width,
				upstream(weight), getInputs().get(INPUT));
	}

	/**
	 * Returns the Jacobian-vector product with respect to the matrix: the product with the input
	 * of the matrix whose stored entries are the tangent. A matrix that stores no entries is
	 * represented by a single unused element, as its entry gradient is, so its tangent has one
	 * element, which the product never reads.
	 *
	 * @param tangent the tangent of each stored entry, in their physical order, or null for a
	 *                tangent of ones
	 * @return the product, or null if the number of stored entries is unknown or the tangent does
	 *         not have one element per stored entry (one element for a matrix storing none)
	 */
	private CollectionProducer entryTangent(Producer<PackedCollection> tangent) {
		OptionalInt entries = matrixShape.getOrder().getLength();
		if (entries.isEmpty()) return null;

		int size = Math.max(1, entries.getAsInt());
		Producer<PackedCollection> t = tangent == null ? constant(shape(size), 1.0) : tangent;
		if (shape(t).getTotalSizeLong() != size) return null;

		return new SegmentedWeightedSumComputation(getName(), matrixShape, width, t, getInputs().get(INPUT));
	}

	/**
	 * Returns the upstream gradient in the shape of this product.
	 *
	 * @param weight the upstream gradient, or null to weight every output by one
	 * @return the upstream gradient
	 */
	private CollectionProducer upstream(Producer<PackedCollection> weight) {
		return weight == null ? constant(getShape(), 1.0) : c(weight).reshape(getShape());
	}
}
