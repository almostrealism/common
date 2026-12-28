/*
 * Copyright 2024 Michael Murray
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

/**
 * A minimum expression that returns the smaller of two numeric sub-expressions.
 *
 * <p>Generates code using the language-specific {@code min()} function.
 * Constant operands are folded at factory time. Operand type alignment, bounds,
 * evaluation and the derivative are shared with {@link Max} through {@link Extremum}.</p>
 */
public class Min extends Extremum {
	/**
	 * Constructs a minimum expression for the two given operands.
	 *
	 * @param a the first operand
	 * @param b the second operand
	 */
	protected Min(Expression<? extends Number> a, Expression<? extends Number> b) {
		super(a, b);
	}

	@Override
	public String getExpression(LanguageOperations lang) {
		return lang.min(
				getChildren().get(0).getExpression(lang),
				getChildren().get(1).getExpression(lang));
	}

	/** {@inheritDoc} Selects the smaller value. */
	@Override
	protected long select(long a, long b) { return Math.min(a, b); }

	/** {@inheritDoc} Selects the smaller value. */
	@Override
	protected double select(double a, double b) { return Math.min(a, b); }

	/** {@inheritDoc} The left operand is selected where it is less than the right. */
	@Override
	protected Expression<Boolean> selectsLeft() {
		return getLeft().lessThan(getRight());
	}

	/** {@inheritDoc} Delegates to {@link #of(Expression, Expression)}. */
	@Override
	protected Expression<Double> rebuild(Expression<?> a, Expression<?> b) {
		return Min.of(a, b);
	}

	/**
	 * Creates a minimum expression, delegating to {@link #create} for constant folding.
	 *
	 * @param a the first operand
	 * @param b the second operand
	 * @return the simplified minimum expression
	 */
	public static Expression<Double> of(Expression<?> a, Expression<?> b) {
		// TODO
//		return ExpressionCache.match(create(a, b));
		return create(a, b);
	}

	/**
	 * Creates a minimum expression, folding to a constant when both operands are constant.
	 *
	 * @param a the first operand
	 * @param b the second operand
	 * @return a constant if both operands are constant, otherwise a {@link Min}
	 */
	public static Expression create(Expression<?> a, Expression<?> b) {
		OptionalDouble aVal = a.doubleValue();
		OptionalDouble bVal = b.doubleValue();

		if (aVal.isPresent() && bVal.isPresent()) {
			return Constant.of(Math.min(aVal.getAsDouble(), bVal.getAsDouble()));
		}

		return new Min((Expression<? extends Number>) a, (Expression<? extends Number>) b);
	}
}
