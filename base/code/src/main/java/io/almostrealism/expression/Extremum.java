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

package io.almostrealism.expression;

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.kernel.KernelStructureContext;

import java.util.List;
import java.util.OptionalLong;

/**
 * A binary expression that selects one of its two numeric operands: the larger for
 * {@link Max}, the smaller for {@link Min}.
 *
 * <p>Everything that does not depend on which operand is selected lives here, so that
 * {@link Max} and {@link Min} cannot drift apart:</p>
 * <ul>
 *   <li>Operand types are aligned on construction. When exactly one operand is
 *       floating-point, the other is converted with {@link Expression#toDouble()}, because
 *       some languages reject a {@code min}/{@code max} call over mixed integer and
 *       floating-point arguments as ambiguous.</li>
 *   <li>The upper bound, the numeric evaluation and the derivative all apply the same
 *       selection, given by {@link #select(long, long)}, {@link #select(double, double)}
 *       and {@link #selectsLeft()}.</li>
 *   <li>{@link #recreate(List)} accepts exactly two children and rebuilds through the
 *       subclass factory, via {@link #rebuild(Expression, Expression)}, so that
 *       simplifications such as constant folding apply to the rebuilt node.</li>
 * </ul>
 */
public abstract class Extremum extends BinaryExpression<Double> {
	/**
	 * Constructs an extremum of the two given operands, converting an integer operand to
	 * floating point when the other operand is floating point.
	 *
	 * @param a the first operand
	 * @param b the second operand
	 */
	protected Extremum(Expression<? extends Number> a, Expression<? extends Number> b) {
		super(Double.class,
				b.isFP() && !a.isFP() ? a.toDouble() : a,
				a.isFP() && !b.isFP() ? b.toDouble() : b);
	}

	/**
	 * Selects between two integer values, used to combine the operand upper bounds.
	 *
	 * @param a the first value
	 * @param b the second value
	 * @return the selected value
	 */
	protected abstract long select(long a, long b);

	/**
	 * Selects between two floating-point values, used for numeric evaluation.
	 *
	 * @param a the first value
	 * @param b the second value
	 * @return the selected value
	 */
	protected abstract double select(double a, double b);

	/**
	 * Returns the condition under which the left operand is the one selected, used to
	 * route the derivative to the selected operand.
	 *
	 * @return a boolean expression comparing the left operand with the right operand
	 */
	protected abstract Expression<Boolean> selectsLeft();

	/**
	 * Creates a simplified expression of the same kind over the given operands, used by
	 * {@link #recreate(List)}.
	 *
	 * @param a the first operand
	 * @param b the second operand
	 * @return the simplified expression
	 */
	protected abstract Expression<Double> rebuild(Expression<?> a, Expression<?> b);

	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		OptionalLong l = getLeft().upperBound(context);
		OptionalLong r = getRight().upperBound(context);
		if (l.isPresent() && r.isPresent()) {
			return OptionalLong.of(select(l.getAsLong(), r.getAsLong()));
		}

		return OptionalLong.empty();
	}

	@Override
	public Number evaluate(Number... children) {
		return select(children[0].doubleValue(), children[1].doubleValue());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The derivative follows the selected operand: the derivative of the left operand
	 * where {@link #selectsLeft()} holds, and the derivative of the right operand otherwise.</p>
	 */
	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		return conditional(target.getShape(),
				selectsLeft(),
				getLeft().delta(target),
				getRight().delta(target));
	}

	@Override
	public Expression<Double> recreate(List<Expression<?>> children) {
		if (children.size() != 2) {
			throw new UnsupportedOperationException();
		}

		return rebuild(children.get(0), children.get(1));
	}
}
