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
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryRegionList;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The {@link GradientAccumulationCell} of a value that layers read from the memory it was captured in,
 * rather than receive from a cell.
 *
 * <p>A layer sends the gradient of its input to the cell before it, but it has no cell to send the
 * gradient of anything else its operator reads. A value captured in memory, such as the timestep
 * embedding every block of a diffusion model reads, is therefore known to the {@link BackwardPass}
 * by this cell: the backward pass of each layer finds the captured values its operator
 * {@link #isReadBy(Producer) reads}, and has the cell of each
 * {@link #pushGradientOf(CollectionProducer, Producer) add its gradient}.</p>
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
	 * Returns the memory the value is captured in.
	 *
	 * @return the memory layers read the value from
	 */
	public PackedCollection getValue() { return value; }

	/**
	 * Returns whether a computation reads the captured value, as a whole or any contiguous part of it.
	 *
	 * @param result the computation
	 * @return {@code true} if {@code result} may have a gradient with respect to the value
	 * @throws UnsupportedOperationException if the memory the computation reads cannot be determined,
	 *         or it reads the value through a view with a memory ordering
	 */
	public boolean isReadBy(Producer<PackedCollection> result) { return !viewsReadBy(result).isEmpty(); }

	/**
	 * Adds the gradient that one computation reading the value contributes to it: for each part of the
	 * value the computation reads, its {@link ReduceAxis#OUT output-reduced} delta with respect to that
	 * part, weighted by the gradient of the computation. A delta matches a provider only when both
	 * present the same elements, so a delta with respect to the whole value would treat a view of part
	 * of it as a constant.
	 *
	 * @param result   a computation that {@link #isReadBy(Producer) reads} the value
	 * @param gradient the gradient of {@code result}
	 * @return the operation that adds the gradient
	 */
	public Supplier<Runnable> pushGradientOf(CollectionProducer result, Producer<PackedCollection> gradient) {
		OperationList op = new OperationList(getName() + " gradient");
		for (PackedCollection view : viewsReadBy(result)) {
			op.add(push(result.delta(p(view), ReduceAxis.OUT, gradient).reshape(view.getShape()).each(),
					view.getShape(), view.getOffset() - value.getOffset()));
		}

		return op;
	}

	/**
	 * Returns the distinct contiguous parts of the value that a computation reads. They are found by
	 * walking its process tree with {@link MemoryRegionList#providers(Process)}, the same tree it is
	 * differentiated through. Parts may overlap: each is a separate argument of the computation, and
	 * the gradient of an element is the sum of its gradients in all of them.
	 *
	 * @param result the computation
	 * @return views of the value, empty if {@code result} does not read it
	 * @throws UnsupportedOperationException if part of the tree does not expose the memory it reads, so
	 *         a gradient could be missed, or a view of the value has a memory ordering
	 */
	private List<PackedCollection> viewsReadBy(Producer<PackedCollection> result) {
		MemoryRegionList regions = MemoryRegionList.providers(Process.asProcess(result));
		if (!regions.isComplete()) {
			throw new UnsupportedOperationException("The gradient of " + getName()
					+ " cannot be computed, because a layer may read it in a computation"
					+ " that does not expose the memory it reads");
		}

		List<PackedCollection> views = new ArrayList<>();
		for (MemoryData region : regions.getRegions()) {
			if (!region.overlaps(value)) continue;
			if (!region.isRegularLayout()) {
				throw new UnsupportedOperationException("The gradient of " + getName()
						+ " cannot be computed through a view with a memory ordering");
			}

			if (views.stream().noneMatch(region::hasSameElements)) {
				views.add(value.range(shape(region.getMemLength()), region.getOffset() - value.getOffset()));
			}
		}

		return views;
	}
}
