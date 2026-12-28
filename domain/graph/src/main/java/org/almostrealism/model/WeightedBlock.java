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
import io.almostrealism.lifecycle.Owned;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A {@link SequentialBlock} whose layers are built over weights that the block creates for them:
 * the randomly drawn weights of an untrained layer, or the effective weight a weight-normalized
 * convolution computes from its stored magnitude and direction. The layers borrow those weights,
 * so the block is their owner. It allocates each one through {@link #weight}, computes its values
 * during {@link #setup()}, ahead of the setup of its children, and releases it when it is
 * {@link #destroy() destroyed}.
 *
 * <p>Only weights the block creates belong to it. A weight a caller already holds, such as a
 * checkpoint tensor, is passed to the layers directly and stays the caller's, and state that
 * outlives one forward pass, such as an attention cache, is allocated and owned by the caller of
 * the model that reads it.</p>
 */
public class WeightedBlock extends SequentialBlock {
	/** The weights this block created through {@link #weight}, in creation order. */
	@Owned
	private List<PackedCollection> weights = new ArrayList<>();

	/** The operations that compute the values of {@link #weights}, in the same order. */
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
		if (weights == null) {
			throw new IllegalStateException("Cannot create a weight for a destroyed block");
		}

		PackedCollection weight = new PackedCollection(shape);
		weights.add(weight);
		weight.clear();
		this.initialization.add(initialization.apply(weight));
		return weight;
	}

	/**
	 * Allocates the effective filters of a weight-normalized convolution as a {@link #weight} of
	 * this block, which its setup computes as {@link #weightNorm weightNorm}{@code (magnitude,
	 * direction, filters)}. The magnitude and direction are borrowed and must still hold their
	 * values when the setup runs.
	 *
	 * @param shape     the shape of the filters, whose leading dimension is the channel count the
	 *                  magnitude scales
	 * @param magnitude one value per leading-dimension channel
	 * @param direction the direction, matching {@code shape}
	 * @return the filters, valid until this block is destroyed
	 * @throws IllegalStateException if this block has been destroyed
	 */
	public PackedCollection weightNormalized(TraversalPolicy shape, PackedCollection magnitude,
											 PackedCollection direction) {
		return weight(shape, filters -> weightNorm(magnitude, direction, filters));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Computes the values of every {@link #weight weight} this block created, in creation
	 * order, and then runs the setup of each child block.</p>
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
	 * <p>Also releases the weights this block created, and forgets how to initialize them.</p>
	 */
	@Override
	public void destroy() {
		initialization.clear();
		super.destroy();
	}
}
