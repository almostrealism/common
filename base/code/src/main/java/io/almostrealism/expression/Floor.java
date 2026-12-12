/*
 * Copyright 2023 Michael Murray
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

/**
 * A floor expression that rounds its operand down to the nearest integer.
 *
 * <p>Generates code of the form {@code floor(input)}. When the operand has a statically
 * known double value, the floor result is embedded directly in the generated literal. The
 * rounding behavior — constant folding, the integer identity, the monotone bound, the
 * piecewise-constant derivative, and host evaluation — is inherited from
 * {@link RoundingExpression}.</p>
 *
 * @see Ceiling
 * @see RoundingExpression
 */
public class Floor extends RoundingExpression {
	/**
	 * Constructs a floor expression for the given operand.
	 *
	 * @param input the expression whose value is to be floored
	 */
	public Floor(Expression<Double> input) {
		super(input);
	}

	/** {@inheritDoc} Returns {@code "floor"}. */
	@Override
	protected String getFunctionName() { return "floor"; }

	@Override
	protected double applyToDouble(double operand) { return Math.floor(operand); }

	@Override
	protected Expression<Double> createNode(Expression<?> input) {
		return foldOrCreate(Math::floor, input, Floor::new);
	}

	/**
	 * Creates a floor expression for the given operand, rounding toward negative infinity.
	 *
	 * <p>A constant operand is folded to its floored value, an integral operand is returned
	 * unchanged ({@code floor(n) == n}), and a floating-point operand produces a {@link Floor}
	 * node; see {@link RoundingExpression#rounding} for the full reduction.</p>
	 *
	 * @param in the expression to floor
	 * @return a constant, the operand unchanged, or a new {@link Floor}
	 */
	public static <T> Expression<T> of(Expression in) {
		return (Expression<T>) rounding(Math::floor, in, Floor::new);
	}
}
