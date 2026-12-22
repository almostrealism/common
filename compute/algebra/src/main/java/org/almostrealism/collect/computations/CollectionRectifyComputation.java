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
import io.almostrealism.expression.Rectify;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * A computation that rectifies each element of a {@link PackedCollection}, {@code max(x, 0)}.
 *
 * <p>Chain rule: {@code d/dx[max(f(x), 0)] = [f(x) > 0] * f'(x)}, where the step {@code [f(x) > 0]}
 * is one where the input is positive and zero elsewhere (the subgradient chosen at the kink is
 * zero). Declaring that step as the element-wise partial lets a reduced delta scale the upstream
 * weight by it and pass it on to the input, rather than forming and contracting the diagonal
 * Jacobian of the rectifier, which is as large as the square of the input.</p>
 *
 * @see UnaryCollectionComputation
 * @see Rectify
 *
 * @author Michael Murray
 */
public class CollectionRectifyComputation extends UnaryCollectionComputation {

	/**
	 * Creates a rectify computation for the given input with the specified output shape.
	 *
	 * @param shape the output shape
	 * @param input the input producer to rectify
	 */
	public CollectionRectifyComputation(TraversalPolicy shape, Producer<PackedCollection> input) {
		super("rectify", shape, Rectify::of, input);
	}

	/**
	 * Returns the derivative of the rectifier at the input: one where the input is positive and
	 * zero elsewhere.
	 *
	 * @return the cofactor of the chain rule
	 */
	@Override
	protected CollectionProducer getCofactor() {
		return greaterThan(getInputs().get(1), c(0.0), c(1.0), c(0.0));
	}

	@Override
	protected UnaryCollectionComputation create(TraversalPolicy shape, Producer<PackedCollection> input) {
		return new CollectionRectifyComputation(shape, input);
	}
}
