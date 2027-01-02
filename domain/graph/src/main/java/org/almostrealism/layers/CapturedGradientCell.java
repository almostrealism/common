/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.MemoryRegionList;

import java.util.function.Supplier;

/**
 * The {@link GradientAccumulationCell} of a value that layers read from the memory it was captured in,
 * rather than receive from a cell.
 *
 * <p>A layer sends the gradient of its input to the cell before it, but it has no cell to send the
 * gradient of anything else its operator reads. A value captured in memory, such as the timestep
 * embedding every block of a diffusion model reads, is therefore known to the {@link BackwardPass}
 * by this cell: the backward pass of each layer finds the captured values its operator
 * {@link #isReadBy(Producer) reads}, and pushes the gradient of each into its cell.</p>
 *
 * <p>The cell allocates the memory the value is captured in, and releases it when it is destroyed.</p>
 *
 * @see org.almostrealism.model.Model#captureInput(org.almostrealism.model.Block)
 * @see DefaultGradientPropagation
 */
public class CapturedGradientCell extends GradientAccumulationCell {
	/** The memory the value is captured in. */
	@Owned private PackedCollection value;

	/**
	 * Creates a cell with no receptor, and the memory the value is captured in.
	 *
	 * @param name  names the value
	 * @param shape the shape of the value
	 */
	public CapturedGradientCell(String name, TraversalPolicy shape) {
		super(name, shape);
		this.value = new PackedCollection(shape);
	}

	/**
	 * Returns the captured value, for layers to compute with and to differentiate them with respect to.
	 *
	 * @return a producer of the memory the value is captured in
	 */
	public CollectionProducer getValue() { return cp(value); }

	/**
	 * Returns whether a computation reads the captured value. This is found by walking its process tree
	 * with {@link MemoryRegionList#providers(Process)}, the same tree it is differentiated through.
	 *
	 * <p>A delta with respect to {@link #getValue()} covers everything a computation derives from that
	 * producer, including a selection of some of its elements. It does not cover a separate view of the
	 * memory, which to a delta is another variable, or a read the tree does not expose. A computation
	 * with either is refused, since its gradient would be incomplete.</p>
	 *
	 * @param result the computation
	 * @return {@code true} if {@code result} may have a gradient with respect to the value
	 * @throws UnsupportedOperationException if the memory the computation reads cannot be determined,
	 *         or it reads part of the captured memory, or all of it in another order, through a view
	 */
	public boolean isReadBy(Producer<PackedCollection> result) {
		MemoryRegionList regions = MemoryRegionList.providers(Process.asProcess(result));
		if (!regions.isComplete()) {
			throw new UnsupportedOperationException("The gradient of " + getName()
					+ " cannot be computed, because a layer may read it in a computation"
					+ " that does not expose the memory it reads");
		}

		boolean read = false;
		for (MemoryData region : regions.getRegions()) {
			if (!region.overlaps(value)) continue;
			if (!region.hasSameElements(value)) {
				throw new UnsupportedOperationException("The gradient of " + getName()
						+ " cannot be computed, because a layer reads a separate view of its memory"
						+ " instead of selecting elements of the captured value");
			}

			read = true;
		}

		return read;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The layers that read the value depend on this cell to train whatever produced it, so a sum
	 * that nothing would receive is refused rather than discarded.</p>
	 *
	 * @throws UnsupportedOperationException if this cell has no receptor
	 */
	@Override
	public Supplier<Runnable> tick() {
		if (getReceptor() == null) {
			throw new UnsupportedOperationException("The gradient of " + getName()
					+ " cannot be delivered, because the block that produces it, or the last block"
					+ " of its chain, has no backward cell");
		}

		return super.tick();
	}
}
