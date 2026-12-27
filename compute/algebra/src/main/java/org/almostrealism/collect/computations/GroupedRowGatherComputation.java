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
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;

/**
 * One stage of a gather from a concatenation too large for one kernel to read, as
 * {@link CollectionRowGatherComputation#grouped(ProcessContext, int)} divides it: the
 * {@link CollectionRowSelectionComputation selection} of one group of the inputs, or the
 * {@link CollectionRowChoiceComputation choice} among the selections of every group. A stage
 * maps the row index to a row of its own collection by the group positions it was created with,
 * is never divided again, and reads its collection in place.
 */
public abstract class GroupedRowGatherComputation extends CollectionRowGatherComputation {

	/**
	 * Creates a stage of a divided gather.
	 *
	 * @param shape      the output shape, whose last axis is the row length
	 * @param collection the collection to read rows from, laid out as consecutive rows
	 * @param rowIndex   the producer of one row position per output row
	 */
	protected GroupedRowGatherComputation(TraversalPolicy shape, Producer<PackedCollection> collection,
										  Producer<PackedCollection> rowIndex) {
		super(shape, collection, rowIndex);
	}

	/**
	 * Isolates a child of this stage only when the child is itself an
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
		if (!process.isIsolationTarget(ProcessContext.base(process))) {
			return process;
		}

		return super.isolate(process);
	}

	/**
	 * Returns this stage as it is: it already reads only what one kernel can.
	 *
	 * @param ctx   the context of the optimization deciding the kernel boundaries
	 * @param limit the most arguments a kernel may declare
	 * @return this stage
	 */
	@Override
	public CollectionRowGatherComputation grouped(ProcessContext ctx, int limit) {
		return this;
	}

	/**
	 * Returns a signature that distinguishes this stage from any gather that maps rows
	 * differently, since the compiled kernel bakes in the group positions it maps rows by.
	 *
	 * @return the signature, or {@code null} if the base signature is unavailable
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) return null;

		return signature + "{" + groupSignature() + "}";
	}

	/**
	 * Returns the description of the group positions this stage maps rows by, as it appears in
	 * the {@link #signature() signature}.
	 *
	 * @return the description of the group positions
	 */
	protected abstract String groupSignature();
}
