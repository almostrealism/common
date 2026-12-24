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

import java.util.List;

/**
 * A greater-than ({@code >}) or greater-than-or-equal ({@code >=}) comparison expression.
 *
 * <p>Generates {@code left > right} or {@code left >= right} depending on the
 * {@code orEqual} flag. Constant operands are folded at construction time.</p>
 */
public class Greater extends Comparison {
	/** When {@code true} this comparison is {@code >=}; otherwise {@code >}. */
	private boolean orEqual;

	/**
	 * Constructs a strict greater-than comparison ({@code left > right}).
	 *
	 * @param left  the left operand
	 * @param right the right operand
	 */
	public Greater(Expression<?> left, Expression<?> right) {
		this(left, right, false);
	}

	/**
	 * Constructs a greater-than or greater-than-or-equal comparison.
	 *
	 * @param left    the left operand
	 * @param right   the right operand
	 * @param orEqual {@code true} for {@code >=}, {@code false} for {@code >}
	 */
	public Greater(Expression<?> left, Expression<?> right, boolean orEqual) {
		super(left, right);
		this.orEqual = orEqual;
	}

	@Override
	public String getExpression(LanguageOperations lang) {
		return lang.greaterThan(getChildren().get(0).getWrappedExpression(lang),
				getChildren().get(1).getWrappedExpression(lang), orEqual);
	}

	/**
	 * Returns whether this comparison also holds when its operands are equal.
	 *
	 * @return {@code true} for {@code >=}, {@code false} for {@code >}
	 */
	public boolean isOrEqual() { return orEqual; }

	@Override
	protected boolean compare(double left, double right) {
		return holds(left, right, orEqual);
	}

	/**
	 * Evaluates this comparison on two numeric values without constructing a node, so that
	 * {@link #of(Expression, Expression, boolean)} can fold constant operands.
	 *
	 * @param left    the left value
	 * @param right   the right value
	 * @param orEqual {@code true} for {@code >=}, {@code false} for {@code >}
	 * @return whether {@code left > right}, or {@code left >= right} when {@code orEqual}
	 */
	private static boolean holds(double left, double right, boolean orEqual) {
		return orEqual ? left >= right : left > right;
	}

	@Override
	public Expression<Boolean> recreate(List<Expression<?>> children) {
		if (children.size() != 2) throw new UnsupportedOperationException();
		return new Greater(children.get(0), children.get(1), orEqual);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Two comparisons with the same operands are equal only if both are strict or
	 * both are inclusive: {@code a > b} and {@code a >= b} differ at equality and must
	 * never be substituted for one another by a structural cache or match.</p>
	 */
	@Override
	protected boolean compareAttributes(Expression<?> other) {
		return orEqual == ((Greater) other).orEqual;
	}

	/**
	 * Creates a strict greater-than expression ({@code left > right}), folding constants.
	 *
	 * @param left  the left operand
	 * @param right the right operand
	 * @return a boolean constant if both operands are constant, otherwise a {@link Greater}
	 */
	public static Expression<Boolean> of(Expression<?> left, Expression<?> right) {
		return Greater.of(left, right, false);
	}

	/**
	 * Creates a greater-than or greater-than-or-equal expression, folding constants.
	 *
	 * @param left    the left operand
	 * @param right   the right operand
	 * @param orEqual {@code true} for {@code >=}, {@code false} for {@code >}
	 * @return a boolean constant if both operands are constant, otherwise a {@link Greater}
	 */
	public static Expression<Boolean> of(Expression<?> left, Expression<?> right, boolean orEqual) {
		return Comparison.of(left, right, (l, r) -> holds(l, r, orEqual),
				() -> new Greater(left, right, orEqual));
	}
}
