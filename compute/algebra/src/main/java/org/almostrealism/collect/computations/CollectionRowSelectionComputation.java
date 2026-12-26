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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;

/**
 * The selection of one group of the inputs of a concatenation that a larger gather reads from:
 * for every output row, the row of the group at the row index less the position of the group's
 * first row, or the nearest row of the group when the index falls outside it. A selection is
 * computed by a kernel of its own so that the {@link CollectionRowChoiceComputation choice} among
 * the selections reads it as one argument (see {@link CollectionRowGatherComputation}).
 */
public class CollectionRowSelectionComputation extends GroupedRowGatherComputation {

	/** The position, in the concatenation the larger gather reads from, of the group's first row. */
	private final int groupStart;

	/** The number of rows of the group. */
	private final int groupRows;

	/**
	 * Creates the selection of one group.
	 *
	 * @param shape      the output shape, whose last axis is the row length
	 * @param groupStart the position of the first row of the group in the concatenation
	 * @param groupRows  the number of rows of the group, at least one
	 * @param collection the rows of the group, laid out as consecutive rows
	 * @param rowIndex   the producer of one row position, in the concatenation, per output row
	 */
	public CollectionRowSelectionComputation(TraversalPolicy shape, int groupStart, int groupRows,
											 Producer<PackedCollection> collection,
											 Producer<PackedCollection> rowIndex) {
		super(shape, collection, rowIndex);
		this.groupStart = groupStart;
		this.groupRows = groupRows;
	}

	/**
	 * Returns {@code true}, so that the choice among the selections reads each as a single
	 * argument.
	 *
	 * @param context the current process context
	 * @return {@code true}
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		return true;
	}

	/**
	 * Returns the row index less the position of the group's first row, kept within the group.
	 *
	 * @param index     the row index of the output row
	 * @param outputRow the position of the output row
	 * @return the row of the group to read
	 */
	@Override
	protected Expression<?> row(Expression<?> index, Expression<?> outputRow) {
		Expression<?> local = index.subtract(groupStart);
		return Conditional.of(local.lessThan(0), e(0),
				Conditional.of(local.lessThan(groupRows), local, e(groupRows - 1)));
	}

	/**
	 * Returns the selection of the same group reading the given collection at the given row index.
	 *
	 * @param collection the rows of the group
	 * @param rowIndex   the producer of one row position per output row
	 * @return the new selection
	 */
	@Override
	protected CollectionRowGatherComputation gather(Producer<PackedCollection> collection,
													Producer<PackedCollection> rowIndex) {
		return new CollectionRowSelectionComputation(getShape(), groupStart, groupRows, collection, rowIndex);
	}

	/** @return the position and number of rows of the group */
	@Override
	protected String groupSignature() {
		return "group=" + groupStart + "+" + groupRows;
	}
}
