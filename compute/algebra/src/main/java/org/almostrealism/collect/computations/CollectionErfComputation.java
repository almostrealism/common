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
import io.almostrealism.expression.Erf;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * A computation that applies the error function element-wise to a {@link PackedCollection}.
 *
 * <p>Chain rule: d/dx[erf(f(x))] = 2 / sqrt(pi) * exp(-f(x)^2) * f'(x)</p>
 *
 * <p>Each element is the {@link Erf} expression of the input, and the derivative is that of the
 * error function itself, as for {@link CollectionSineComputation}: the cofactor
 * {@code 2 / sqrt(pi) exp(-f(x)^2)} is a computation of its own that multiplies the delta of the
 * input, rather than the derivative of the polynomial approximation that {@link Erf} renders.</p>
 *
 * @see UnaryCollectionComputation
 * @see Erf
 *
 * @author Michael Murray
 */
public class CollectionErfComputation extends UnaryCollectionComputation {

	/**
	 * Creates an error function computation for the given input with the specified output shape.
	 *
	 * @param shape the output shape
	 * @param input the input producer to apply the error function to
	 */
	public CollectionErfComputation(TraversalPolicy shape, Producer<PackedCollection> input) {
		super("erf", shape, Erf::of, input);
	}

	/**
	 * Returns the derivative of the error function at the input, {@code 2 / sqrt(pi) exp(-input^2)}.
	 *
	 * @return the cofactor of the chain rule
	 */
	@Override
	protected CollectionProducer getCofactor() {
		CollectionProducer input = c(getInputs().get(1));
		return exp(input.multiply(input).minus()).multiply(2.0 / Math.sqrt(Math.PI));
	}

	@Override
	protected UnaryCollectionComputation create(TraversalPolicy shape, Producer<PackedCollection> input) {
		return new CollectionErfComputation(shape, input);
	}
}
