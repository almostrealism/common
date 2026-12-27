/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.graph;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;

import java.util.function.Supplier;

/**
 * A {@link CachedStateCell} specialised for {@link PackedCollection} data.
 *
 * <p>{@code CollectionCachedStateCell} provides a concrete implementation of
 * {@link CachedStateCell} that uses standard assignment ({@code a(1, ...)}) of each
 * element for copying values and resets values to zero. It is the base class for
 * common collection-based cells such as {@link SummationCell}.</p>
 *
 * @see CachedStateCell
 * @see SummationCell
 * @author Michael Murray
 */
public class CollectionCachedStateCell extends CachedStateCell<PackedCollection> implements CodeFeatures {
	/** The shape of the cached and output values. */
	private final TraversalPolicy valueShape;

	/**
	 * Creates a new CollectionCachedStateCell with a single-element blank collection
	 * for both the cached and output values.
	 */
	public CollectionCachedStateCell() {
		this(new TraversalPolicy(1));
	}

	/**
	 * Creates a new CollectionCachedStateCell with a blank collection of the given shape
	 * for both the cached and output values.
	 *
	 * @param shape the shape of the value the cell holds
	 */
	public CollectionCachedStateCell(TraversalPolicy shape) {
		this.valueShape = shape;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Allocates a zeroed collection of the shape given to the constructor.</p>
	 */
	@Override
	protected PackedCollection createValue() {
		return new PackedCollection(valueShape);
	}

	/**
	 * Returns a producer of the given value that is assigned one element at a time.
	 *
	 * @param value the value
	 * @return {@code value} traversed over each element, or {@code value} itself if it already is
	 */
	protected Producer<PackedCollection> elements(Producer<PackedCollection> value) {
		return shape(value).getSizeLong() == 1 ? value : traverseEach(value);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Assigns {@code in} to {@code out} element by element.</p>
	 *
	 * @param out the destination producer
	 * @param in  the source producer
	 * @return an operation that performs the assignment
	 */
	@Override
	protected Supplier<Runnable> assign(Producer<PackedCollection> out,
										Producer<PackedCollection> in) {
		return a(1, elements(out), in);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Resets {@code out} to zero by assigning {@code c(0)} to each element.</p>
	 *
	 * @param out the producer to reset to zero
	 * @return an operation that performs the reset
	 */
	@Override
	public Supplier<Runnable> reset(Producer<PackedCollection> out) {
		return a(1, elements(out), c(0));
	}
}
