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

package io.almostrealism.expression;

import io.almostrealism.lang.LanguageOperations;

import java.util.OptionalDouble;
import java.util.stream.Stream;

/**
 * A maximum expression that returns the larger of two numeric sub-expressions.
 *
 * <p>Generates code using the language-specific {@code max()} function. Operand type
 * alignment, bounds, evaluation and the derivative are shared with {@link Min} through
 * {@link Extremum}.</p>
 */
public class Max extends Extremum {
	/**
	 * Constructs a maximum expression for the two given operands.
	 *
	 * @param a the first operand
	 * @param b the second operand
	 */
	protected Max(Expression<? extends Number> a, Expression<? extends Number> b) {
		super(a, b);
	}

	@Override
	public String getExpression(LanguageOperations lang) {
		return lang.max(
				getChildren().get(0).getExpression(lang),
				getChildren().get(1).getExpression(lang));
	}

	/** {@inheritDoc} Selects the larger value. */
	@Override
	protected long select(long a, long b) { return Math.max(a, b); }

	/** {@inheritDoc} Selects the larger value. */
	@Override
	protected double select(double a, double b) { return Math.max(a, b); }

	/** {@inheritDoc} The left operand is selected where it is greater than the right. */
	@Override
	protected Expression<Boolean> selectsLeft() {
		return getLeft().greaterThan(getRight());
	}

	/** {@inheritDoc} Delegates to {@link #of(Expression[])}. */
	@Override
	protected Expression<Double> rebuild(Expression<?> a, Expression<?> b) {
		return Max.of((Expression<Double>) a, (Expression<Double>) b);
	}

	/**
	 * Creates a maximum expression over one or more operands, applying constant-folding
	 * and {@link Rectify} promotion when one operand is zero.
	 *
	 * @param values the operands; must have at least one element
	 * @return the simplified maximum expression
	 * @throws IllegalArgumentException if no operands are provided
	 */
	public static Expression<Double> of(Expression<Double>... values) {
		if (values.length == 0) {
			throw new IllegalArgumentException();
		}

		if (values.length == 2) {
			if (values[0].doubleValue().orElse(-1.0) == 0.0) {
				return Rectify.of(values[1]);
			} else if (values[1].doubleValue().orElse(-1.0) == 0.0) {
				return Rectify.of(values[0]);
			}
		}

		OptionalDouble v[] = Stream.of(values)
				.map(Expression::doubleValue)
				.toArray(OptionalDouble[]::new);

		if (Stream.of(v).anyMatch(OptionalDouble::isEmpty)) {
			Expression<Double> result = values[0];
			for (int i = 1; i < values.length; i++) {
				result = new Max(result, values[i]);
			}

			return result;
		} else {
			double max = Stream.of(v)
					.mapToDouble(OptionalDouble::getAsDouble)
					.max().getAsDouble();
			return Constant.of(max);
		}
	}
}
