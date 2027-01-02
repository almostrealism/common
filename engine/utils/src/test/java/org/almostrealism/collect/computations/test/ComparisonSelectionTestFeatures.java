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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.ComparisonExpression;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;

/**
 * Construction of the greater-than selection as an expression computation over a
 * {@link ComparisonExpression}, for tests that compare it with
 * {@link org.almostrealism.collect.computations.GreaterThanCollection}, which
 * {@code greaterThanConditional} now builds, or that need its masked-expression deltas.
 */
public interface ComparisonSelectionTestFeatures extends CollectionFeatures {
	/**
	 * Builds the selection {@code a > b ? t : f} (or {@code a >= b ? t : f}) as an expression
	 * computation over a {@link ComparisonExpression}. When either branch is a literal zero, each
	 * element is a {@link io.almostrealism.expression.Mask}, so its deltas take the
	 * masked-expression path.
	 *
	 * @param a            the left operand of the comparison
	 * @param b            the right operand of the comparison
	 * @param t            the value selected where the condition holds
	 * @param f            the value selected elsewhere
	 * @param includeEqual whether equal operands meet the condition
	 * @return the selection computed through a comparison expression
	 */
	default CollectionProducer expressionSelection(Producer<PackedCollection> a, Producer<PackedCollection> b,
												   Producer<PackedCollection> t, Producer<PackedCollection> f,
												   boolean includeEqual) {
		return compute((shape, args) -> (Producer<PackedCollection>)
						new DefaultTraversableExpressionComputation("greaterThan", shape,
								e -> new ComparisonExpression("greaterThan", shape,
										(l, r) -> greater(l, r, includeEqual),
										e[1], e[2], e[3], e[4]),
								args.toArray(Producer[]::new)),
				null, a, b, t, f);
	}
}
