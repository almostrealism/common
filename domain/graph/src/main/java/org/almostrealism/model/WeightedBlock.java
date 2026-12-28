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

package org.almostrealism.model;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.ConvolutionWeights;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A {@link SequentialBlock} whose layers are built over weights that the block creates for them:
 * the randomly drawn weights of an untrained layer, or the effective weight a weight-normalized
 * convolution computes from its stored magnitude and direction. The layers borrow those weights,
 * so the block is their owner. It allocates a weight through {@link #weight}, or takes over the
 * parameters of a convolution through {@link #own}, computes their values during
 * {@link #setup()}, ahead of the setup of its children, and releases them when it is
 * {@link #destroy() destroyed}.
 *
 * <p>Only what the block creates or is given to own belongs to it. A weight a caller already
 * holds, such as a checkpoint tensor, is passed to the layers directly and stays the caller's, and
 * state that outlives one forward pass, such as an attention cache, is allocated and owned by the
 * caller of the model that reads it.</p>
 */
public class WeightedBlock extends SequentialBlock {
	/** The weights created through {@link #weight} and the parameters given to {@link #own}, in order. */
	@Owned
	private List<Destroyable> parts = new ArrayList<>();

	/** The operations that compute the values of {@link #parts}, in the same order. */
	private final List<Supplier<Runnable>> initialization = new ArrayList<>();

	/**
	 * Creates an empty block with the given input shape.
	 *
	 * @param inputShape the shape of data arriving at the first child's forward cell
	 */
	public WeightedBlock(TraversalPolicy inputShape) {
		super(inputShape);
	}

	/**
	 * Allocates a weight of {@code shape} that this block owns, for a layer of this block to be
	 * built over. Its values are set by {@code initialization}, which runs as part of this block's
	 * {@link #setup()}; until then every element is zero.
	 *
	 * @param shape          the shape of the weight
	 * @param initialization produces the operation that writes the weight's values into the
	 *                       collection it is given
	 * @return the weight, valid until this block is destroyed
	 * @throws IllegalStateException if this block has been destroyed
	 */
	public PackedCollection weight(TraversalPolicy shape,
								   Function<PackedCollection, Supplier<Runnable>> initialization) {
		if (parts == null) {
			throw new IllegalStateException("Cannot create a weight for a destroyed block");
		}

		PackedCollection weight = new PackedCollection(shape);
		parts.add(weight);
		weight.clear();
		this.initialization.add(initialization.apply(weight));
		return weight;
	}

	/**
	 * Takes ownership of the parameters of a convolution that layers of this block are built over.
	 * Their {@link ConvolutionWeights#setup() setup}, which computes the filters of a
	 * weight-normalized convolution, becomes part of this block's {@link #setup()}, and they are
	 * released with this block. A block owns the weights of its layers and nothing else, so no
	 * other kind of object can be given to it.
	 *
	 * @param convolution the parameters, which nothing else may release from here on
	 * @return {@code convolution}
	 * @throws IllegalStateException if this block has been destroyed, in which case the parameters
	 *                               remain the caller's
	 */
	public ConvolutionWeights own(ConvolutionWeights convolution) {
		if (parts == null) {
			throw new IllegalStateException("Cannot give parameters to a destroyed block");
		}

		parts.add(convolution);
		initialization.add(convolution.setup());
		return convolution;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Computes the values of every {@link #weight weight} this block created and of the
	 * convolution parameters it {@link #own owns}, in the order they were added, and then runs the
	 * setup of each child block.</p>
	 */
	@Override
	public Supplier<Runnable> setup() {
		OperationList setup = new OperationList("Weight Initialization");
		initialization.forEach(setup::add);
		setup.add(super.setup());
		return setup;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also releases the weights this block created and the parameters it owns, and forgets how
	 * to initialize them.</p>
	 */
	@Override
	public void destroy() {
		initialization.clear();
		super.destroy();
	}
}
