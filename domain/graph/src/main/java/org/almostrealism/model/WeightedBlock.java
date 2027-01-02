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
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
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
 * so the block is their owner. It allocates every one of them itself, through its {@code weight}
 * methods, computes their values during {@link #setup()}, ahead of the setup of its children, and
 * releases them when it is {@link #destroy() destroyed}.
 *
 * <p>Only what the block creates belongs to it, and nothing can be handed to it to look after. A
 * weight a caller already holds is passed to the layers directly and stays the caller's, and so
 * does state the caller has to reach between forward passes.</p>
 */
public class WeightedBlock extends SequentialBlock {
	/** The weights created for the layers of this block, in order. */
	@Owned
	private List<PackedCollection> created = new ArrayList<>();

	/**
	 * The operations that compute the values of the {@link #created} weights that do not start at
	 * zero, in the order those weights were created. They belong to this block, as does any state
	 * they were built over, such as the values a random generator has drawn.
	 */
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
		PackedCollection weight = weight(shape);
		this.initialization.add(initialization.apply(weight));
		return weight;
	}

	/**
	 * Allocates a weight of {@code shape} that this block owns, every element of which is zero
	 * until a layer of this block writes it.
	 *
	 * @param shape the shape of the weight
	 * @return the weight, valid until this block is destroyed
	 * @throws IllegalStateException if this block has been destroyed
	 */
	public PackedCollection weight(TraversalPolicy shape) {
		if (created == null) {
			throw new IllegalStateException("Cannot create a weight for a destroyed block");
		}

		PackedCollection weight = new PackedCollection(shape);
		created.add(weight);
		return weight;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Computes the values of the weights this block created, in the order they were created, and
	 * then runs the setup of each child block.</p>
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
	 * <p>Also releases the weights this block created and the operations that initialize them, so
	 * that random values drawn for a weight do not outlive it.</p>
	 */
	@Override
	public void destroy() {
		Try.runAll(initialization.stream()
						.map(operation -> (Runnable) () -> Destroyable.destroy(operation)).toList(),
				initialization::clear, super::destroy);
	}
}
