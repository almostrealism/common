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
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;

import java.util.Arrays;

/**
 * The choice among the {@link CollectionRowSelectionComputation selections} of the groups of a
 * concatenation: a gather from the concatenation of the selections that reads, for every output
 * row, that row of the selection of the group holding the row index (see
 * {@link CollectionRowGatherComputation}).
 */
public class CollectionRowChoiceComputation extends GroupedRowGatherComputation {

	/** The position, in the original concatenation, of the first row of every group, in order. */
	private final int[] groupStarts;

	/**
	 * Creates the choice among the selections of the groups.
	 *
	 * @param shape       the output shape, whose last axis is the row length
	 * @param groupStarts the position of the first row of every group, in order
	 * @param selections  the concatenation of the selections of the groups, in order
	 * @param rowIndex    the producer of one row position, in the original concatenation, per
	 *                    output row
	 */
	public CollectionRowChoiceComputation(TraversalPolicy shape, int[] groupStarts,
										  Producer<PackedCollection> selections,
										  Producer<PackedCollection> rowIndex) {
		super(shape, selections, rowIndex);
		this.groupStarts = groupStarts;
	}

	/**
	 * Returns the output row of the selection of the group holding the row index.
	 *
	 * @param index     the row index of the output row
	 * @param outputRow the position of the output row
	 * @return the row of the concatenated selections to read
	 */
	@Override
	protected Expression<?> row(Expression<?> index, Expression<?> outputRow) {
		Expression<?> group = e(groupStarts.length - 1);
		for (int g = groupStarts.length - 1; g > 0; g--) {
			group = Conditional.of(index.lessThan(groupStarts[g]), e(g - 1), group);
		}

		long outputRows = getShape().getTotalSizeLong() / getRowLength();
		return group.multiply(outputRows).add(outputRow);
	}

	/**
	 * Returns the choice among the same groups reading the given selections at the given row index.
	 *
	 * @param collection the concatenation of the selections
	 * @param rowIndex   the producer of one row position per output row
	 * @return the new choice
	 */
	@Override
	protected CollectionRowGatherComputation gather(Producer<PackedCollection> collection,
													Producer<PackedCollection> rowIndex) {
		return new CollectionRowChoiceComputation(getShape(), groupStarts, collection, rowIndex);
	}

	/** @return the position of the first row of every group */
	@Override
	protected String groupSignature() {
		return "starts=" + Arrays.toString(groupStarts);
	}
}
