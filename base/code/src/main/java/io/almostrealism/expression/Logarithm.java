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
import io.almostrealism.collect.ConstantCollectionExpression;
import io.almostrealism.kernel.KernelStructureContext;

import java.util.OptionalLong;

/**
 * A natural logarithm expression that computes {@code log(input)}.
 *
 * <p>Generates code of the form {@code log(input)}. The factory method cancels
 * {@code log(exp(x))} back to {@code x} and folds a constant operand to a
 * {@link DoubleConstant} — mirroring {@link Exp} and {@link Absolute} (see
 * {@link #of(Expression)}). The derivative is
 * {@code 1 / input}.</p>
 */
public class Logarithm extends UnaryMathFunction {

	/**
	 * Constructs a natural logarithm expression for the given operand.
	 *
	 * @param input the operand whose logarithm is computed
	 */
	protected Logarithm(Expression<Double> input) {
		super(input);
	}

	/** {@inheritDoc} Returns 15, reflecting the cost of the {@code log()} library call. */
	@Override
	public int getComputeCost() { return 15; }

	@Override
	protected String getFunctionName() { return "log"; }

	@Override
	protected double applyToDouble(double operand) { return Math.log(operand); }

	@Override
	protected Expression<Double> createNode(Expression<?> input) {
		return new Logarithm((Expression<Double>) input);
	}

	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		return OptionalLong.of(1);
	}

	@Override
	public CollectionExpression delta(CollectionExpression target) {
		Expression<?> in = getChildren().get(0);
		CollectionExpression delta = in.delta(target);
		CollectionExpression u = new ConstantCollectionExpression(target.getShape(), in);
		return quotient(target.getShape(), delta, u);
	}

	/**
	 * Creates a natural logarithm expression, cancelling {@code log(exp(x))} to {@code x} and
	 * folding a constant operand to a {@link DoubleConstant}.
	 *
	 * <p>The {@code log(exp(x))} cancellation takes precedence. Otherwise a compile-time
	 * constant operand is folded to a {@link DoubleConstant} holding {@code Math.log} of it,
	 * exactly as {@link Exp#of(Expression)} and {@link Absolute#of(Expression)} fold their
	 * constant operands. That includes the non-finite results — {@code log(0)} is
	 * {@code -Infinity}, {@code log(negative)} is {@code NaN} — which a {@link DoubleConstant}
	 * renders as the IEEE-754 division that yields the value (see
	 * {@link io.almostrealism.lang.LanguageOperations#stringForDouble(double)}); a program
	 * containing one is compiled without the assumption of finite math (see
	 * {@link Expression#containsNonFiniteLiteral()}).</p>
	 *
	 * <p>Non-FP operands are widened with {@link Expression#toDouble()} so the emitted
	 * {@code log()} call always has a floating-point argument — Metal's {@code log()}
	 * overloads are FP-only and an integer operand triggers a compile ambiguity.</p>
	 *
	 * @param input the operand
	 * @param <T>   the result type (always {@link Double})
	 * @return {@code x} for {@code log(exp(x))}, a folded {@link DoubleConstant} for a constant
	 *         operand, otherwise a new {@link Logarithm}
	 */
	public static <T> Expression<T> of(Expression input) {
		if (input instanceof Exp) {
			return (Expression<T>) input.getChildren().get(0);
		}

		return (Expression<T>) of(Math::log, input, Logarithm::new);
	}
}
