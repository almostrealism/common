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

import io.almostrealism.code.ComputationBase;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.DefaultCollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcessContext;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * A computation that concatenates multiple {@link PackedCollection}s along a specified axis.
 *
 * <p>This class provides an efficient implementation of concatenation with Producer-level
 * differentiation. Unlike the default implementation using {@code add(pad(...), pad(...))},
 * this class directly computes concatenation and provides isolated gradient computation,
 * preventing exponential expression tree growth during backpropagation.</p>
 *
 * <h2>Mathematical Operation</h2>
 * <p>For inputs A (shape [..., n, ...]) and B (shape [..., m, ...]) along axis d:</p>
 * <pre>
 * output[..., i, ...] = A[..., i, ...]     if i &lt; n
 *                     = B[..., i-n, ...]   if i &gt;= n
 * </pre>
 *
 * <h2>Chain Rule Implementation</h2>
 * <p>The gradient of concatenation with respect to each input is a subset operation:</p>
 * <ul>
 *   <li>d(concat)/dA = subset of output gradient for positions 0 to n-1</li>
 *   <li>d(concat)/dB = subset of output gradient for positions n to n+m-1</li>
 * </ul>
 *
 * <p>This class implements delta() at the Producer level, creating isolated computation
 * boundaries for each input's gradient, which prevents the expression tree explosion
 * that occurs with the add+pad implementation.</p>
 *
 * @see PackedCollectionSubset
 * @see PackedCollectionPad
 * @see TraversableExpressionComputation
 *
 * @author Michael Murray
 */
public class CollectionConcatenateComputation extends TransitiveDeltaExpressionComputation
		implements CollectionFeatures {

	/**
	 * The fewest inputs a concatenation has when it is isolated because of how often it is read
	 * (see {@link #isIsolationTarget(ProcessContext)}). Fewer inputs add at most two conditionals
	 * to each read, which costs less than a buffer holding the whole concatenation.
	 */
	public static final int isolationInputCount = 4;

	/**
	 * The fewest copies of a concatenation a consumer embeds when the concatenation is isolated
	 * because of how often it is read (see {@link #isIsolationTarget(ProcessContext)}), which
	 * leaves it inline in an element-wise consumer, whose expression repeats it a few times.
	 */
	public static final int isolationCopyCount = 8;

	/**
	 * The number of input reads, over every copy of this concatenation that a consumer would
	 * embed, from which the concatenation is computed by a kernel of its own (see
	 * {@link #isIsolationTarget(ProcessContext)}).
	 */
	public static final int isolationReadCount = 128;

	/** The axis along which inputs are concatenated (0-indexed). */
	private final int axis;
	/** Shapes of each input collection. */
	private final TraversalPolicy[] inputShapes;
	/** Cumulative start offsets of each input along the concatenation axis. */
	private final int[] offsets;

	/**
	 * Whether this concatenation is one group of the inputs of a larger concatenation that a
	 * single kernel could not read (see {@link #grouped(ProcessContext, int)}). A group is computed by a kernel of its
	 * own, so that the larger concatenation reads it as one argument.
	 */
	private final boolean group;

	/**
	 * Constructs a concatenation computation along the specified axis.
	 *
	 * @param shape The output shape after concatenation
	 * @param axis The axis along which to concatenate (0-indexed)
	 * @param inputs The input producers to concatenate
	 */
	@SafeVarargs
	public CollectionConcatenateComputation(TraversalPolicy shape, int axis,
											Producer<PackedCollection>... inputs) {
		this(shape, axis, false, inputs);
	}

	/**
	 * Constructs a concatenation computation along the specified axis, which may be one
	 * {@link #group} of the inputs of a larger concatenation.
	 *
	 * @param shape  the output shape after concatenation
	 * @param axis   the axis along which to concatenate (0-indexed)
	 * @param group  whether this concatenation is computed by a kernel of its own because it is
	 *               one group of the inputs of a larger concatenation
	 * @param inputs the input producers to concatenate
	 */
	@SafeVarargs
	protected CollectionConcatenateComputation(TraversalPolicy shape, int axis, boolean group,
											   Producer<PackedCollection>... inputs) {
		super("concat", shape, inputs);
		this.axis = axis;
		this.group = group;

		this.inputShapes = Stream.of(inputs)
				.map(this::shape)
				.toArray(TraversalPolicy[]::new);

		this.offsets = new int[inputShapes.length];
		int offset = 0;
		for (int i = 0; i < inputShapes.length; i++) {
			offsets[i] = offset;
			offset += inputShapes[i].length(axis);
		}

		init();
	}

	/**
	 * Returns the axis along which concatenation is performed.
	 *
	 * @return The concatenation axis
	 */
	public int getAxis() {
		return axis;
	}

	/**
	 * Returns the shapes of all input collections.
	 *
	 * @return Array of input shapes
	 */
	public TraversalPolicy[] getInputShapes() {
		return inputShapes;
	}

	/**
	 * Returns whether this concatenation is one group of the inputs of a larger concatenation
	 * that a single kernel could not read, and is therefore computed by a kernel of its own.
	 *
	 * @return {@code true} if this concatenation is such a group
	 */
	public boolean isGroup() {
		return group;
	}

	/**
	 * Returns {@code true} when this concatenation is a {@link #isGroup() group} of the inputs
	 * of a larger concatenation, so that the larger one reads it as a single argument, or when
	 * a consumer would embed too many copies of it; otherwise defers to the supertype.
	 *
	 * <p>The expression for one element of a concatenation is a chain of conditionals that reads
	 * every input. A consumer that repeats the expression, as a reduction unrolled over the
	 * elements it combines does, embeds the whole chain once for each repetition
	 * ({@link ParallelProcessContext#getExpansionWidth()}), and the time to compile the consumer
	 * grows with the product of the two. A concatenation of at least {@link #isolationInputCount}
	 * inputs is therefore isolated when at least {@link #isolationCopyCount} copies would be
	 * embedded and that product reaches {@link #isolationReadCount}.</p>
	 *
	 * <p>That holds only for a consumer that reads at least as many elements as the
	 * concatenation has. One that reads fewer, such as the product with the few experts gathered
	 * from the stack of every expert of a mixture, would materialize inputs it never reads.</p>
	 *
	 * @param context the context of the consumer
	 * @return {@code true} if this computation should be isolated
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		if (group || super.isIsolationTarget(context)) return true;
		if (context == null || inputShapes.length < isolationInputCount) return false;
		if (!isIsolationPermitted() || getOutputSize() > MemoryProvider.MAX_RESERVATION) return false;

		ParallelProcessContext consumer = ParallelProcessContext.of(context);
		long copies = consumer.getExpansionWidth();
		if (copies < isolationCopyCount || copies < ceilingQuotient(isolationReadCount, inputShapes.length)) {
			return false;
		}

		return consumer.getCountLong() >= ceilingQuotient(getShape().getTotalSizeLong(), copies);
	}

	/**
	 * Returns the smallest whole number that, multiplied by {@code divisor}, is at least
	 * {@code dividend}, so that {@code x >= ceilingQuotient(n, d)} holds exactly when
	 * {@code x * d >= n}, without forming a product that could overflow.
	 *
	 * @param dividend a value that is not negative
	 * @param divisor  a positive value
	 * @return the quotient rounded up
	 */
	private static long ceilingQuotient(long dividend, long divisor) {
		return dividend / divisor + (dividend % divisor == 0 ? 0 : 1);
	}

	/**
	 * Optimizes this concatenation for the context it compiles for. A single kernel computing
	 * the concatenation takes every input as an argument, apart from the small inputs that are
	 * folded into one aggregate argument (see {@link MemoryDataArgumentMap#isAggregationTarget(Supplier)}).
	 * A concatenation of more large inputs than the
	 * {@link ProcessContext#getArgumentLimit(Process) argument limit} of that context allows,
	 * such as the experts of a mixture joined along a new leading axis, cannot be compiled as one
	 * kernel, so it is replaced by its {@link #grouped(ProcessContext, int) grouped} form, which
	 * is optimized in its place. The limit is known only here, once the graph is optimized for a
	 * context, which is why the grouping is not decided when the concatenation is built.
	 *
	 * @param ctx the context of the optimization
	 * @return the optimized concatenation, grouped if one kernel cannot read every input
	 */
	@Override
	public ComputationBase<PackedCollection, PackedCollection, Evaluable<? extends PackedCollection>> optimize(ProcessContext ctx) {
		OptionalInt limit = ctx.getArgumentLimit(this);
		if (limit.isPresent()) {
			CollectionConcatenateComputation grouped = grouped(ctx, limit.getAsInt());
			if (grouped != this) {
				grouped.setComputeRequirements(getComputeRequirements());
				return grouped.optimize(ctx);
			}
		}

		return super.optimize(ctx);
	}

	/**
	 * Creates the concatenation of the given inputs along the given axis, which exactly cover
	 * the output along that axis, {@link #grouped(ProcessContext, int) grouped} for a context
	 * whose kernels declare at most {@code limit} arguments.
	 *
	 * @param shape  the output shape
	 * @param axis   the axis along which to concatenate
	 * @param limit  the most arguments a kernel of the context the concatenation compiles for
	 *               may declare
	 * @param inputs the inputs, in order
	 * @return the concatenation
	 */
	@SafeVarargs
	public static CollectionConcatenateComputation create(TraversalPolicy shape, int axis, int limit,
														  Producer<PackedCollection>... inputs) {
		CollectionConcatenateComputation concat = new CollectionConcatenateComputation(shape, axis, inputs);
		return concat.grouped(ProcessContext.base(concat), limit);
	}

	/**
	 * Returns this concatenation in a form that a context whose kernels declare at most
	 * {@code limit} arguments can compile: this concatenation itself when one kernel can read
	 * every input, and otherwise the concatenation of consecutive {@link #isGroup() groups} of the
	 * inputs, each computed by a kernel of its own, with groups that are still too many grouped
	 * again in the same way. The arguments each input takes are counted by
	 * {@link MemoryDataArgumentMap#getArgumentCount(ProcessContext, Supplier, int)}. An input
	 * whose own arguments exceed the limit is left as it is, since no grouping makes it readable
	 * by one kernel.
	 *
	 * @param ctx   the context of the optimization deciding the kernel boundaries
	 * @param limit the most arguments a kernel may declare
	 * @return this concatenation, or its grouped form
	 */
	public CollectionConcatenateComputation grouped(ProcessContext ctx, int limit) {
		CollectionConcatenateComputation concat = this;
		List<Integer> arguments = concat.getArgumentCounts(ctx, limit);

		while (!MemoryDataArgumentMap.fitsArgumentLimit(arguments, limit)) {
			List<int[]> ranges = groupRanges(arguments, limit);
			if (ranges.size() == arguments.size()) break;

			List<Producer<PackedCollection>> groups = new ArrayList<>();
			List<Integer> groupArguments = new ArrayList<>();
			for (int[] range : ranges) {
				groups.add(concat.group(range[0], range[1], true));
				groupArguments.add(range[1] - range[0] == 1 ? arguments.get(range[0]) : 1);
			}

			concat = copyConfigurationTo(new CollectionConcatenateComputation(getShape(), axis,
					groups.toArray(new Producer[0])));
			arguments = groupArguments;
		}

		return concat;
	}

	/**
	 * Returns the inputs of this concatenation divided, in order, into consecutive groups that a
	 * kernel declaring at most {@code limit} arguments reads each, as concatenations along the
	 * same axis that are not computed by kernels of their own (a lone input is returned as it
	 * is). Unlike {@link #grouped(ProcessContext, int)}, the groups are divided only once, so
	 * that a consumer that reads a small part of each group, such as a row gather, can embed
	 * each group in a kernel of its own reading only that part.
	 *
	 * @param ctx   the context of the optimization deciding the kernel boundaries
	 * @param limit the most arguments a kernel reading one group may declare
	 * @return the groups, in order, which together cover the output along the axis
	 */
	public List<Producer<PackedCollection>> groups(ProcessContext ctx, int limit) {
		List<Producer<PackedCollection>> groups = new ArrayList<>();
		for (int[] range : groupRanges(getArgumentCounts(ctx, limit), limit)) {
			groups.add(group(range[0], range[1], false));
		}
		return groups;
	}

	/**
	 * Returns the standalone arguments a kernel reading each input of this concatenation
	 * declares for it (see {@link MemoryDataArgumentMap#getArgumentCount(ProcessContext, Supplier, int)}).
	 *
	 * @param ctx   the context of the optimization deciding the kernel boundaries
	 * @param limit the count past which the exact number does not matter
	 * @return the arguments of each input, in order
	 */
	public List<Integer> getArgumentCounts(ProcessContext ctx, int limit) {
		List<Integer> arguments = new ArrayList<>();
		for (int i = 0; i < inputShapes.length; i++) {
			arguments.add(MemoryDataArgumentMap.getArgumentCount(ctx, getInputs().get(i + 1), limit));
		}
		return arguments;
	}

	/**
	 * Divides inputs taking the given numbers of arguments, in order, into the longest
	 * consecutive runs that one kernel declaring at most {@code limit} arguments reads.
	 *
	 * @param arguments the arguments each input takes
	 * @param limit     the most arguments a kernel may declare
	 * @return the start and end (exclusive) position of each run
	 */
	private static List<int[]> groupRanges(List<Integer> arguments, int limit) {
		List<int[]> ranges = new ArrayList<>();
		int start = 0;
		for (int i = 1; i <= arguments.size(); i++) {
			if (i < arguments.size() && MemoryDataArgumentMap.fitsArgumentLimit(arguments.subList(start, i + 1), limit)) continue;

			ranges.add(new int[] { start, i });
			start = i;
		}
		return ranges;
	}

	/**
	 * Returns consecutive inputs of this concatenation as one group of it: the input itself when
	 * there is only one, otherwise their concatenation along the same axis.
	 *
	 * @param start    the position of the first input of the group
	 * @param end      the position after the last input of the group
	 * @param isolated whether the group is a {@link #isGroup() group} computed by a kernel of its own
	 * @return the group
	 */
	private Producer<PackedCollection> group(int start, int end, boolean isolated) {
		Producer<PackedCollection> first = (Producer<PackedCollection>) getInputs().get(start + 1);
		if (end - start == 1) return first;

		long[] dims = new long[getShape().getDimensions()];
		for (int d = 0; d < dims.length; d++) {
			dims[d] = d == axis
					? offsets[end - 1] + inputShapes[end - 1].length(axis) - offsets[start]
					: getShape().length(d);
		}

		Producer<PackedCollection>[] members = getInputs().subList(start + 1, end + 1).toArray(new Producer[0]);
		return new CollectionConcatenateComputation(new TraversalPolicy(dims), axis, isolated, members);
	}

	/**
	 * Generates the expression that computes the concatenation.
	 *
	 * <p>For each output position, this determines which input to read from
	 * based on the position along the concatenation axis, then reads the
	 * appropriate value from that input.</p>
	 *
	 * @param args Array of TraversableExpressions where args[1..n] are the inputs
	 * @return A CollectionExpression that computes the concatenated output
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		TraversalPolicy outputShape = getShape();

		return DefaultCollectionExpression.create(outputShape, idx -> {
			// Separate batch and local index
			long blockSize = outputShape.getTotalSizeLong();
			Expression<?> batchIdx = idx.divide(blockSize);
			Expression<?> localIdx = idx.imod(blockSize);

			// Get position along each dimension
			Expression<?>[] pos = outputShape.position(localIdx);

			// Build nested conditionals to select the right input
			Expression<?> result = e(0.0);

			for (int i = inputShapes.length - 1; i >= 0; i--) {
				TraversalPolicy inputShape = inputShapes[i];
				int inputOffset = offsets[i];

				// Compute position in this input
				Expression<?>[] inputPos = new Expression[pos.length];
				for (int d = 0; d < pos.length; d++) {
					if (d == axis) {
						inputPos[d] = pos[d].subtract(inputOffset);
					} else {
						inputPos[d] = pos[d];
					}
				}

				// Compute input index
				Expression<?> inputIdx = inputShape.index(inputPos)
						.add(batchIdx.multiply(inputShape.getTotalSizeLong()));

				// Get value from this input (args[i+1] because args[0] is destination)
				Expression<?> value = args[i + 1].getValueAt(inputIdx);

				if (i == inputShapes.length - 1) {
					// Last input - no condition needed
					result = value;
				} else {
					// Check if position is in range for this input
					int nextOffset = offsets[i + 1];
					result = Conditional.of(pos[axis].lessThan(nextOffset), value, result);
				}
			}

			return result;
		});
	}

	/**
	 * Returns whether this concatenation is a diagonal matrix of the given width.
	 *
	 * <p>The element-wise rule inherited from {@link TransitiveDeltaExpressionComputation}
	 * (diagonal when every input is diagonal) does not hold for a concatenation: joining
	 * scalar cells into a {@code [n, n]} grid places each cell at its own position, so the
	 * result is an arbitrary matrix even though every cell, being a single value, is
	 * trivially diagonal. A concatenation is therefore diagonal only when it is a single
	 * value or an identity.</p>
	 *
	 * @param width the width of the target diagonal matrix
	 * @return {@code true} if this concatenation is a single value or an identity matrix
	 */
	@Override
	public boolean isDiagonal(int width) {
		return getShape().getTotalSizeLong() == 1 || isIdentity(width);
	}

	/**
	 * Returns the uniform diagonal scalar of this concatenation, which exists only when the
	 * concatenation is a single value. Combining the diagonal scalars of the inputs, as the
	 * element-wise rule inherited from {@link TransitiveDeltaExpressionComputation} does,
	 * would concatenate them into a collection the size of the whole matrix rather than
	 * produce one scalar (see {@link #isDiagonal(int)}).
	 *
	 * @param width the width of the target diagonal matrix
	 * @return this computation if it is a single value, otherwise empty
	 */
	@Override
	public Optional<Computable> getDiagonalScalar(int width) {
		if (getShape().getTotalSizeLong() == 1) return Optional.of(this);
		return Optional.empty();
	}

	/**
	 * Computes the derivative of the concatenation with respect to the target.
	 *
	 * <p>When all inputs are subsets of the target (possibly negated), the Jacobian is
	 * computed directly as a single sparse projection matrix via {@link ConcatProjectionComputation}.
	 * This avoids materializing intermediate projection matrices for each input.</p>
	 *
	 * <p>Otherwise, falls back to concatenating input deltas along the same axis:</p>
	 * <pre>
	 * d(concat)/dtarget = concat(dA1/dtarget, dA2/dtarget, ..., dAn/dtarget) along axis d
	 * </pre>
	 *
	 * @param target The {@link Producer} with respect to which the derivative is computed
	 * @return A {@link CollectionProducer} that computes the derivative
	 */
	@Override
	protected CollectionProducer deltaMatrix(Producer<?> target) {
		TraversalPolicy targetShape = shape(target);
		TraversalPolicy fullShape = getShape().append(targetShape);

		// Try direct projection for the common subset pattern
		CollectionProducer projection = tryCreateProjection(target, targetShape, fullShape);
		if (projection != null) return projection;

		// Fall back to concat of input deltas
		Producer<PackedCollection>[] inputDeltas = new Producer[inputShapes.length];

		for (int i = 0; i < inputShapes.length; i++) {
			CollectionProducer input = (CollectionProducer) getInputs().get(i + 1);
			inputDeltas[i] = input.delta(target);
		}

		return concat(axis, inputDeltas).reshape(fullShape);
	}

	/**
	 * Returns the {@link ReduceAxis#OUT output-reduced} delta of this concatenation: each input
	 * receives the part of the weight that lies over it along the concatenation axis, and the
	 * inputs' own output-reduced deltas carry those parts to the target, where they are summed.
	 * No term is larger than the weight, so the Jacobian is never formed. Every other case,
	 * including a concatenation whose count is not fixed, is left to the supertype.
	 *
	 * @param target the producer with respect to which to differentiate
	 * @param axis   the axis the delta is reduced along
	 * @param weight the weight of each output, or null for ones
	 * @return the reduced delta
	 */
	@Override
	protected CollectionProducer deltaDependent(Producer<?> target, ReduceAxis axis,
												Producer<PackedCollection> weight) {
		if (axis != ReduceAxis.OUT || !isFixedCount()) {
			return super.deltaDependent(target, axis, weight);
		}

		CollectionProducer outputWeight = weight == null
				? constant(getShape(), 1.0) : c(weight).reshape(getShape());
		CollectionProducer total = null;

		for (int i = 0; i < inputShapes.length; i++) {
			Producer<PackedCollection> input = (Producer<PackedCollection>) getInputs().get(i + 1);
			if (input.cannotMatch(target)) continue;

			int[] position = new int[inputShapes[i].getDimensions()];
			position[this.axis] = offsets[i];
			CollectionProducer part = c(input).delta(target, ReduceAxis.OUT,
					subset(inputShapes[i].traverseEach(), outputWeight, position));
			total = total == null ? part : total.add(part);
		}

		return total == null ? super.deltaDependent(target, axis, weight) : total;
	}

	/**
	 * Attempts to create a direct projection matrix for the concat Jacobian.
	 *
	 * <p>When all inputs are subsets of the target (possibly negated), the Jacobian
	 * is a sparse matrix with at most one non-zero per row. This can be computed
	 * directly without materializing intermediate projection matrices.</p>
	 *
	 * @return A ConcatProjectionComputation if applicable, null otherwise
	 */
	private CollectionProducer tryCreateProjection(Producer<?> target,
												   TraversalPolicy targetShape,
												   TraversalPolicy fullShape) {
		Expression<?>[][] allOffsets = new Expression[inputShapes.length][];
		double[] allScales = new double[inputShapes.length];

		for (int i = 0; i < inputShapes.length; i++) {
			Object input = getInputs().get(i + 1);
			double[] scale = new double[]{1.0};
			Expression<?>[] offsets = extractSubsetOffsets(input, target, scale);
			if (offsets == null) return null;
			allOffsets[i] = offsets;
			allScales[i] = scale[0];
		}

		int[] boundaries = new int[inputShapes.length];
		int cumulative = 0;
		for (int i = 0; i < inputShapes.length; i++) {
			cumulative += inputShapes[i].length(axis);
			boundaries[i] = cumulative;
		}

		return new ConcatProjectionComputation(fullShape, getShape(), targetShape,
				axis, boundaries, allOffsets, allScales);
	}

	/**
	 * Extracts subset offsets from an input, tracing through minus operations.
	 *
	 * @param input The input producer to analyze
	 * @param target The differentiation target
	 * @param scale Output parameter: scale[0] will be set to the accumulated scale factor
	 * @return The position offsets if the input is a subset of the target, null otherwise
	 */
	private Expression<?>[] extractSubsetOffsets(Object input, Producer<?> target, double[] scale) {
		if (input instanceof CollectionSubsetComputation) {
			CollectionSubsetComputation subset = (CollectionSubsetComputation) input;
			if (subset.getInputs().get(1).refersTo(target)) {
				return subset.getPosition();
			}
		} else if (input instanceof CollectionMinusComputation) {
			CollectionMinusComputation minus = (CollectionMinusComputation) input;
			double[] innerScale = new double[]{1.0};
			Expression<?>[] offsets = extractSubsetOffsets(minus.getInputs().get(1), target, innerScale);
			if (offsets != null) {
				scale[0] = -innerScale[0];
				return offsets;
			}
		}
		return null;
	}

	/**
	 * Generates a new concatenation computation with the specified child processes.
	 *
	 * <p>This method computes the output shape dynamically from the input shapes,
	 * which is essential for correct delta propagation where input shapes change.</p>
	 *
	 * @param children The child processes to use as inputs
	 * @return A new CollectionConcatenateComputation with the updated children
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		Producer<PackedCollection>[] inputs = children.stream()
				.skip(1)
				.map(p -> (Producer<PackedCollection>) p)
				.toArray(Producer[]::new);

		// Compute output shape from input shapes (needed for delta propagation
		// where input shapes have target dimensions appended)
		TraversalPolicy firstShape = shape(inputs[0]);
		long[] dims = new long[firstShape.getDimensions()];
		for (int i = 0; i < dims.length; i++) {
			if (i == axis) {
				// Sum sizes along the concatenation axis
				long axisSum = 0;
				for (Producer<PackedCollection> input : inputs) {
					axisSum += shape(input).length(axis);
				}
				dims[i] = axisSum;
			} else {
				dims[i] = firstShape.length(i);
			}
		}
		TraversalPolicy outputShape = new TraversalPolicy(dims);

		return copyConfigurationTo(new CollectionConcatenateComputation(outputShape, axis, group, inputs));
	}

	/**
	 * Returns a signature that distinguishes this concatenation from any other with a different
	 * geometry. The compiled kernel bakes in the per-input axis lengths and element counts (it indexes
	 * each operand by those dimensions rather than reading them from a runtime size argument), so the
	 * signature must encode the input shapes in addition to the output shape and axis. Without the input
	 * shapes a kernel compiled for one geometry could be reused for operands of a different shape,
	 * producing incorrect indices.
	 *
	 * @return the signature, or {@code null} if the base signature is unavailable
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) {
			return null;
		}

		StringBuilder builder = new StringBuilder(signature);
		builder.append("{axis=").append(axis);
		// inputShapes is null during the super constructor's initial prepareMetadata call (before this
		// subclass assigns its fields); the constructor re-runs init() after the fields are set, so the
		// final signature includes the input shapes.
		if (inputShapes != null) {
			for (TraversalPolicy inputShape : inputShapes) {
				builder.append("|").append(inputShape.toStringDetail());
			}
		}
		builder.append("}");
		return builder.toString();
	}
}
