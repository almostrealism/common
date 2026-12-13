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
 * A ceiling expression that rounds its operand up to the nearest integer.
 *
 * <p>Generates code of the form {@code ceil(input)}. When the operand has a statically
 * known double value, the ceiling result is embedded directly in the generated literal. The
 * rounding behavior — constant folding, the integer identity, the monotone bound, the
 * piecewise-constant derivative, and host evaluation — is inherited from
 * {@link RoundingExpression}.</p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * Expression<Double> value = new DoubleConstant(3.2);
 * Expression<Double> ceil = Ceiling.of(value);
 * // The constant operand is folded: ceil is a DoubleConstant with value 4.0
 * }</pre>
 *
 * @see Floor
 * @see RoundingExpression
 */
public class Ceiling extends RoundingExpression {
	/**
	 * Constructs a new ceiling expression.
	 *
	 * @param input the expression to compute the ceiling of
	 */
	public Ceiling(Expression<Double> input) {
		super(input);
	}

	/** {@inheritDoc} Returns {@code "ceil"}. */
	@Override
	protected String getFunctionName() { return "ceil"; }

	@Override
	protected double applyToDouble(double operand) { return Math.ceil(operand); }

	@Override
	protected Expression<Double> createNode(Expression<?> input) {
		return foldOrCreate(Math::ceil, input, Ceiling::new);
	}

	/**
	 * Creates a ceiling expression for the given operand, rounding toward positive infinity.
	 *
	 * <p>A constant operand is folded to its ceiled value, an integral operand is returned
	 * unchanged ({@code ceil(n) == n}), and a floating-point operand produces a {@link Ceiling}
	 * node; see {@link RoundingExpression#rounding} for the full reduction.</p>
	 *
	 * @param in the expression whose ceiling is computed
	 * @return a constant, the operand unchanged, or a new {@link Ceiling}
	 */
	public static <T> Expression<T> of(Expression in) {
		return (Expression<T>) rounding(Math::ceil, in, Ceiling::new);
	}
}
