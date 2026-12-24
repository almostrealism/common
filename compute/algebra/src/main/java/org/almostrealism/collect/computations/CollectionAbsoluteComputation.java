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
import io.almostrealism.expression.Absolute;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * A computation that takes the absolute value of each element of a {@link PackedCollection}.
 *
 * <p>Chain rule: {@code d/dx[|f(x)|] = sign(f(x)) * f'(x)}. The absolute value has no derivative
 * at zero; there the sign is taken to be negative, as {@link Absolute} does.</p>
 *
 * @see UnaryCollectionComputation
 * @see org.almostrealism.collect.CollectionFeatures#abs(Producer)
 *
 * @author Michael Murray
 */
public class CollectionAbsoluteComputation extends UnaryCollectionComputation {
	/**
	 * Constructs an absolute value computation.
	 *
	 * @param shape the output shape
	 * @param input the input producer
	 */
	public CollectionAbsoluteComputation(TraversalPolicy shape, Producer<PackedCollection> input) {
		super("abs", shape, Absolute::of, input);
	}

	/**
	 * Returns the sign of the input: one where it is positive and minus one elsewhere.
	 *
	 * @return the cofactor of the chain rule
	 */
	@Override
	protected CollectionProducer getCofactor() {
		return greaterThan(getInputs().get(1), c(0.0), c(1.0), c(-1.0));
	}

	@Override
	protected UnaryCollectionComputation create(TraversalPolicy shape, Producer<PackedCollection> input) {
		return new CollectionAbsoluteComputation(shape, input);
	}
}
