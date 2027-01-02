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
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Named;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Receptor;
import org.almostrealism.graph.SummationCell;
import org.almostrealism.hardware.OperationList;

import java.util.function.Supplier;

/**
 * The backward {@link org.almostrealism.graph.Cell} of a value that several consumers read: a
 * {@link SummationCell} that adds up the gradients the consumers push into it and sends their sum to
 * its {@link #setReceptor(Receptor) receptor} once.
 *
 * <p>Every consumer pushes its gradient in the same way and in any order, and one that never pushes a
 * gradient contributes nothing. The {@link BackwardPass} being built takes the place of the clock
 * that ticks the cells of a forward graph: it places the {@link #setup()} that clears the sum before
 * the first gradient the cell receives in that pass, and the {@link #tick()} that sends the sum after
 * the last. The sum must be read by the operations the receptor returns: the next pass clears it.</p>
 *
 * <p>The buffer is allocated when a backward pass first needs it, so a model used only for inference
 * holds no gradient memory. The cell releases it when it is destroyed.</p>
 *
 * @see org.almostrealism.model.BranchBlock
 * @see org.almostrealism.model.ParallelBlock
 * @author Michael Murray
 */
public class GradientAccumulationCell extends SummationCell implements Named, Destroyable {
	/**
	 * Creates a cell with no receptor.
	 *
	 * @param name  names the value whose gradient this is
	 * @param shape the shape of the gradient
	 */
	public GradientAccumulationCell(String name, TraversalPolicy shape) {
		super(shape);
		setName(name);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Adds one consumer's gradient to the sum. The sum is sent upstream at the end of the
	 * {@link BackwardPass} being built, or directly after this gradient when none is.</p>
	 *
	 * @param input the gradient, of the same total size as the value
	 * @return the operation that adds the gradient
	 */
	@Override
	public Supplier<Runnable> push(Producer<PackedCollection> input) {
		return BackwardPass.join(getName() + " backward", pass -> {
			pass.open(this);
			return super.push(input);
		});
	}

	/**
	 * Clears the sum. A {@link BackwardPass} does this before any gradient is added, so that nothing
	 * an earlier pass left in the buffer, even one that was interrupted, is part of the sum.
	 *
	 * @return the operation that clears the sum
	 */
	@Override
	public Supplier<Runnable> setup() { return reset(p(getCachedValue())); }

	/**
	 * Sends the sum to the receptor, if there is one. The operations of a backward pass read a gradient
	 * pushed to them when they run, so the sum is not copied first.
	 *
	 * @return the operations of the receptor
	 */
	@Override
	public Supplier<Runnable> tick() {
		OperationList tick = new OperationList(getName() + " release");
		if (getReceptor() != null) tick.add(getReceptor().push(next()));
		return tick;
	}

	/**
	 * Returns the sum itself, the value {@link #tick()} sends. This cell makes no copy of it to output,
	 * so there is no separate output value to read, and the sum remains until the next pass clears it.
	 *
	 * @param value ignored, as it is by every cell that holds its own state
	 * @return a producer for the sum
	 */
	@Override
	public Producer<PackedCollection> getResultant(Producer<PackedCollection> value) {
		return p(getCachedValue());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Releases the buffer that holds the sum, if a backward pass allocated it.</p>
	 */
	@Override
	public void destroy() {
		destroyValues();
		Destroyable.super.destroy();
	}
}
