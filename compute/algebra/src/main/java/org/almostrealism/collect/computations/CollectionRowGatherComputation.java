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

package org.almostrealism.collect.computations;

import io.almostrealism.code.ComputationBase;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;

/**
 * Whole rows of a collection, gathered at the row positions given by another collection: the
 * output's last axis is the row, and every row of the output is the row of the collection selected
 * by the corresponding entry of the row index (see
 * {@link CollectionFeatures#rows(TraversalPolicy, Producer, Producer)}).
 *
 * <h2>Gathering from a concatenation</h2>
 * <p>A gather reads one row of its collection for every row of its output, so when the collection
 * is a {@link CollectionConcatenateComputation concatenation} along its leading axis, as the
 * stack of every expert of a mixture is, the gather reads only the inputs holding the chosen rows.
 * A kernel computing the gather nevertheless takes every input of the concatenation as an
 * argument. When there are more large inputs than the
 * {@link ProcessContext#getArgumentLimit(Process) argument limit} of the context the gather
 * compiles for allows, {@link #optimize(ProcessContext)} divides the inputs into
 * {@link CollectionConcatenateComputation#groups(ProcessContext, int) groups} that one kernel can
 * read each and replaces the gather by two stages, both reading the same row index:</p>
 * <ul>
 *   <li>a {@link #isSelection() selection} of each group, a gather computed by a kernel of its
 *       own that reads, for every output row, the row of its group at the row index less the
 *       position of the group's first row (any row of the group when the index falls outside it);
 *       and</li>
 *   <li>a choice, a gather from the concatenation of the selections that reads, for every output
 *       row, that row of the selection of the group holding the row index.</li>
 * </ul>
 * <p>A selection materializes only as many rows as the gather produces, so the concatenation is
 * never materialized, and every output row is the same row of the same input, copied exactly.</p>
 *
 * @see CollectionConcatenateComputation
 */
public class CollectionRowGatherComputation extends TraversableExpressionComputation
		implements CollectionFeatures {

	/**
	 * The position, in the concatenation a larger gather reads from, of the first row of the group
	 * this gather is the {@link #isSelection() selection} of; zero for any other gather.
	 */
	private final int groupStart;

	/**
	 * The number of rows of the group this gather is the {@link #isSelection() selection} of, or
	 * zero when it is not a selection.
	 */
	private final int groupRows;

	/**
	 * The position of the first row of every group, in order, when this gather chooses among the
	 * selections of those groups; {@code null} for any other gather.
	 */
	private final int[] groupStarts;

	/**
	 * Creates the gather of whole rows of a collection.
	 *
	 * @param shape      the output shape, whose last axis is the row length
	 * @param collection the collection to read rows from, laid out as consecutive rows
	 * @param rowIndex   the producer of one row position per output row
	 */
	public CollectionRowGatherComputation(TraversalPolicy shape, Producer<PackedCollection> collection,
										  Producer<PackedCollection> rowIndex) {
		this(shape, 0, 0, null, collection, rowIndex);
	}

	/**
	 * Creates a gather of whole rows of a collection, which may be the {@link #isSelection()
	 * selection} of one group of a concatenation, or the choice among the selections of every
	 * group (see the class description).
	 *
	 * @param shape       the output shape, whose last axis is the row length
	 * @param groupStart  the position of the first row of the selected group
	 * @param groupRows   the number of rows of the selected group, or zero if this is no selection
	 * @param groupStarts the position of the first row of every group when this is a choice
	 * @param collection  the collection to read rows from, laid out as consecutive rows
	 * @param rowIndex    the producer of one row position per output row
	 */
	protected CollectionRowGatherComputation(TraversalPolicy shape, int groupStart, int groupRows,
											 int[] groupStarts, Producer<PackedCollection> collection,
											 Producer<PackedCollection> rowIndex) {
		super("rowAtIndex", shape, collection, rowIndex);
		this.groupStart = groupStart;
		this.groupRows = groupRows;
		this.groupStarts = groupStarts;
		init();
	}

	/**
	 * Returns whether this gather is the selection of one group of the inputs of a concatenation
	 * that a larger gather reads from, computed by a kernel of its own so that the gather choosing
	 * among the selections reads it as one argument.
	 *
	 * @return {@code true} if this gather is such a selection
	 */
	public boolean isSelection() {
		return groupRows > 0;
	}

	/**
	 * Returns whether this gather chooses among the selections of the groups of a concatenation.
	 *
	 * @return {@code true} if this gather is such a choice
	 */
	public boolean isChoice() {
		return groupStarts != null;
	}

	/**
	 * Returns the number of values in each row this computation gathers: the length of the last
	 * axis of its output.
	 *
	 * @return the row length
	 */
	public int getRowLength() {
		return getShape().length(getShape().getDimensions() - 1);
	}

	/**
	 * Returns {@code true} when this gather is a {@link #isSelection() selection}, so that the
	 * gather choosing among the selections reads each as a single argument; otherwise defers to
	 * the supertype.
	 *
	 * @param context the current process context
	 * @return {@code true} if this computation should be isolated
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		return isSelection() || super.isIsolationTarget(context);
	}

	/**
	 * Isolates a child of this gather, except that a {@link #isSelection() selection} or a
	 * {@link #isChoice() choice} keeps inline every child that is not itself an
	 * {@link Process#isIsolationTarget(ProcessContext) isolation target}. A selection exists to
	 * read the chosen rows of its group in place, and a choice to read the chosen rows of the
	 * selections, so computing their whole collection in a kernel of its own, as an optimization
	 * strategy judging only by parallelism may decide, would materialize exactly what the
	 * grouping avoids.
	 *
	 * @param process the child to isolate
	 * @return the isolated child, or the child itself when it stays inline
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolate(
			Process<Process<?, ?>, Evaluable<? extends PackedCollection>> process) {
		// TODO(review): a computed row index that is no isolation target is inlined into every selection and the choice
		if ((isSelection() || isChoice()) && !process.isIsolationTarget(ProcessContext.base(process))) {
			return process;
		}

		return super.isolate(process);
	}

	/**
	 * Gathers each output row from the row of the collection that the row index chooses for it.
	 *
	 * @param args the destination, the collection and the row index
	 * @return the expression of the gathered rows
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		long rowLength = getRowLength();
		return CollectionExpression.create(getShape(), idx -> {
			Expression<?> outputRow = idx.divide(rowLength);
			Expression<?> row = row(args[2].getValueAt(outputRow).toInt(), outputRow);
			return args[1].getValueAt(row.multiply(rowLength).add(idx.imod(rowLength)));
		});
	}

	/**
	 * Returns the row of the collection that an output row reads: the row index itself, or for a
	 * {@link #isSelection() selection} the row index less the position of its group's first row,
	 * kept within the group, or for a {@link #isChoice() choice} the output row of the selection
	 * of the group holding the row index.
	 *
	 * @param index     the row index of the output row
	 * @param outputRow the position of the output row
	 * @return the row of the collection to read
	 */
	private Expression<?> row(Expression<?> index, Expression<?> outputRow) {
		if (isSelection()) {
			Expression<?> local = index.subtract(groupStart);
			return Conditional.of(local.lessThan(0), e(0),
					Conditional.of(local.lessThan(groupRows), local, e(groupRows - 1)));
		}

		if (isChoice()) {
			Expression<?> group = e(groupStarts.length - 1);
			for (int g = groupStarts.length - 1; g > 0; g--) {
				group = Conditional.of(index.lessThan(groupStarts[g]), e(g - 1), group);
			}

			long outputRows = getShape().getTotalSizeLong() / getRowLength();
			return group.multiply(outputRows).add(outputRow);
		}

		return index;
	}

	/**
	 * Optimizes this gather for the context it compiles for, first replacing a gather from a
	 * concatenation that one kernel cannot read by the choice among the selections of its groups
	 * (see the class description).
	 *
	 * @param ctx the context of the optimization
	 * @return the optimized gather
	 */
	@Override
	public ComputationBase<PackedCollection, PackedCollection, Evaluable<? extends PackedCollection>> optimize(ProcessContext ctx) {
		OptionalInt limit = ctx.getArgumentLimit(this);
		if (limit.isPresent()) {
			CollectionRowGatherComputation grouped = grouped(ctx, limit.getAsInt());
			if (grouped != this) {
				grouped.setComputeRequirements(getComputeRequirements());
				return grouped.optimize(ctx);
			}
		}

		return super.optimize(ctx);
	}

	/**
	 * Returns this gather in a form that a context whose kernels declare at most {@code limit}
	 * arguments can compile without materializing the concatenation it reads from: the choice
	 * among the {@link #isSelection() selections} of the
	 * {@link CollectionConcatenateComputation#groups(ProcessContext, int) groups} of that
	 * concatenation, when one kernel cannot read every input of it and the inputs can be
	 * grouped, and otherwise this gather itself. The collection must be the concatenation along
	 * its leading axis, or a reshape of it that keeps its layout, with every input holding whole
	 * rows of this gather. A selection or a choice is returned as it is.
	 *
	 * @param ctx   the context of the optimization deciding the kernel boundaries
	 * @param limit the most arguments a kernel may declare
	 * @return this gather, or the choice among the selections of the groups
	 */
	public CollectionRowGatherComputation grouped(ProcessContext ctx, int limit) {
		if (isSelection() || isChoice()) return this;

		CollectionConcatenateComputation concat = rowConcatenation();
		if (concat == null) return this;

		Producer<PackedCollection> index = (Producer<PackedCollection>) getInputs().get(2);
		int indexArguments = MemoryDataArgumentMap.getArgumentCount(ctx, index, limit);
		List<Integer> arguments = new ArrayList<>();
		arguments.add(indexArguments);
		arguments.addAll(concat.getArgumentCounts(ctx, limit));

		if (MemoryDataArgumentMap.fitsArgumentLimit(arguments, limit)) return this;

		List<Producer<PackedCollection>> groups = concat.groups(ctx, limit - Math.max(indexArguments, 1));
		if (groups.size() < 2 || groups.size() == arguments.size() - 1) return this;

		int rowLength = getRowLength();
		int outputRows = (int) (getShape().getTotalSizeLong() / rowLength);
		TraversalPolicy selectionShape = shape(outputRows, rowLength);

		Producer<PackedCollection>[] selections = new Producer[groups.size()];
		int[] starts = new int[groups.size()];
		int start = 0;
		for (int g = 0; g < groups.size(); g++) {
			int rows = (int) (shape(groups.get(g)).getTotalSizeLong() / rowLength);
			starts[g] = start;
			selections[g] = new CollectionRowGatherComputation(selectionShape, start, rows, null,
					reshape(shape(rows, rowLength), groups.get(g)), index);
			start += rows;
		}

		Producer<PackedCollection> selected = concat(shape(groups.size() * outputRows, rowLength), selections);
		return new CollectionRowGatherComputation(getShape(), 0, 0, starts, selected, index);
	}

	/**
	 * Returns the concatenation this gather reads rows from when its collection is a
	 * concatenation along the leading axis, or a reshape of one that keeps its layout, whose every
	 * input holds whole rows of this gather; otherwise {@code null}.
	 *
	 * @return the concatenation, or {@code null}
	 */
	private CollectionConcatenateComputation rowConcatenation() {
		Object collection = getInputs().get(1);
		while (collection instanceof ReshapeProducer reshape && reshape.getOrdering() == null) {
			collection = reshape.getComputation();
		}

		if (!(collection instanceof CollectionConcatenateComputation concat)) return null;
		if (concat.getAxis() != 0 || concat.getShape().getOrder() != null) return null;

		long collectionSize = shape((Producer<?>) getInputs().get(1)).getTotalSizeLong();
		if (concat.getShape().getTotalSizeLong() != collectionSize) return null;

		long inputRow = concat.getShape().getTotalSizeLong() / concat.getShape().length(0);
		return inputRow % getRowLength() == 0 ? concat : null;
	}

	/**
	 * Generates a new gather with the given children, keeping whether it is a
	 * {@link #isSelection() selection} or a {@link #isChoice() choice}.
	 *
	 * @param children the destination, the collection and the row index
	 * @return the new gather
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return copyConfigurationTo(new CollectionRowGatherComputation(getShape(), groupStart, groupRows,
				groupStarts, (Producer<PackedCollection>) children.get(1),
				(Producer<PackedCollection>) children.get(2)));
	}

	/**
	 * Returns a signature that distinguishes a {@link #isSelection() selection} or a
	 * {@link #isChoice() choice} from any gather that maps rows differently, since the compiled
	 * kernel bakes in the group positions it maps rows by.
	 *
	 * @return the signature, or {@code null} if the base signature is unavailable
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null || (groupRows == 0 && groupStarts == null)) return signature;

		return signature + "{group=" + groupStart + "+" + groupRows
				+ "|starts=" + Arrays.toString(groupStarts) + "}";
	}
}
