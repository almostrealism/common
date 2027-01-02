/*
 * Copyright 2025 Michael Murray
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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Nameable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CellAdapter;

import java.util.function.Supplier;

/**
 * A {@link Cell} that executes a {@link BackPropagation} strategy during the backward pass.
 *
 * <p>{@code BackPropagationCell} bridges the cell-based computation graph with the
 * gradient propagation model. It stores a reference to the forward-pass input
 * (set via {@link #setForwardInput(PackedCollection)}) and invokes the configured
 * {@link BackPropagation} strategy when data is pushed to it during backpropagation.</p>
 *
 * <p>This cell is created by {@link LayerFeatures} and connected as the backward
 * cell of each {@link DefaultCellularLayer}. The downstream receptor is the backward
 * cell of the preceding layer in the network.</p>
 *
 * <p>The cell owns the {@link BackPropagation} it is constructed with, and destroying the cell
 * destroys it, releasing the memory the propagation allocated for the backward passes it built.
 * A propagation must therefore be given to only one cell; every factory in this module creates a
 * new one for each cell.</p>
 *
 * @see BackPropagation
 * @see DefaultGradientPropagation
 * @see DefaultCellularLayer
 * @author Michael Murray
 */
public class BackPropagationCell extends CellAdapter<PackedCollection>
		implements Learning, Nameable, Destroyable, CodeFeatures {
	/**
	 * The gradient propagation strategy to invoke during backpropagation, released with this cell
	 * together with the gradients it stores. The forward input belongs to the layer that records
	 * it, and the upstream receptor to the preceding layer.
	 */
	@Owned
	private BackPropagation propagation;

	/**
	 * Supplies the forward-pass input collection, set by the owning layer after construction.
	 * It is read when the backward pass is pushed, so that it reflects the buffer the owning
	 * layer records into at that time rather than the one it held when this cell was wired.
	 */
	private Supplier<PackedCollection> input;

	/**
	 * Creates a new BackPropagationCell with the given name and propagation strategy.
	 *
	 * @param name        a human-readable name for logging and diagnostics
	 * @param propagation the strategy used to compute and propagate gradients
	 */
	public BackPropagationCell(String name, BackPropagation propagation) {
		setName(name);
		this.propagation = propagation;

		if (propagation instanceof Nameable && ((Nameable) propagation).getName() == null) {
			((Nameable) propagation).setName(name);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Delegates the parameter update to the propagation strategy if it supports learning.</p>
	 *
	 * @param update the parameter update strategy
	 */
	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		if (propagation instanceof Learning) {
			((Learning) propagation).setParameterUpdate(update);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Invokes the backpropagation strategy with the given gradient and the stored
	 * forward-pass input, propagating the resulting gradient to the meter, if there is one,
	 * and then to the upstream receptor. With neither, the strategy is given no receptor, so that
	 * it need not compute a gradient nothing reads.</p>
	 *
	 * @param gradient the gradient of the loss with respect to this layer's output
	 * @return a supplier that performs gradient computation and parameter updates
	 */
	@Override
	public Supplier<Runnable> push(Producer<PackedCollection> gradient) {
		return propagation.propagate(gradient, p(input == null ? null : input.get()),
				getMeter() == null ? getReceptor() : super::push);
	}

	/**
	 * Sets the forward-pass input collected during the forward pass.
	 * This must be called before the first backward push.
	 *
	 * @param input the input data from the forward pass
	 */
	public void setForwardInput(PackedCollection input) {
		setForwardInput(() -> input);
	}

	/**
	 * Sets the source of the forward-pass input, which is consulted each time the backward
	 * pass is pushed. A layer whose input buffer is released when input tracking is turned
	 * off, and replaced when it is turned on again, supplies its current buffer this way so
	 * that a later backward push never reads released memory.
	 * This must be called before the first backward push.
	 *
	 * @param input supplies the input data from the forward pass
	 */
	public void setForwardInput(Supplier<PackedCollection> input) {
		this.input = input;
	}
}
