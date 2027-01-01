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
import io.almostrealism.expression.Floor;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * A computation that rounds each element of a {@link PackedCollection} down to the nearest integer.
 *
 * <p>The floor is constant between integers, so its derivative is zero everywhere it is defined.</p>
 *
 * @see UnaryCollectionComputation
 * @see org.almostrealism.collect.CollectionFeatures#floor(Producer)
 *
 * @author Michael Murray
 */
public class CollectionFloorComputation extends UnaryCollectionComputation {
	/**
	 * Constructs a floor computation.
	 *
	 * @param shape the output shape
	 * @param input the input producer
	 */
	public CollectionFloorComputation(TraversalPolicy shape, Producer<PackedCollection> input) {
		super("floor", shape, Floor::of, input);
	}

	/**
	 * Returns zero for every element, the derivative of a piecewise constant function.
	 *
	 * @return the cofactor of the chain rule
	 */
	@Override
	protected CollectionProducer getCofactor() {
		return zeros(getShape());
	}

	@Override
	protected UnaryCollectionComputation create(TraversalPolicy shape, Producer<PackedCollection> input) {
		return new CollectionFloorComputation(shape, input);
	}
}
