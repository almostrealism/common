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

import io.almostrealism.lang.LanguageOperations;

import java.util.List;

/**
 * An {@link Exponent} whose base is the constant {@code 2}, rendered so that it is exact whenever
 * the exponent is an integer.
 *
 * <p>A general {@code pow(2, x)} is not exact on every device: a fast-math power function can
 * return {@code 0.49999994} for {@code pow(2, -1)}, which corrupts scales that must be exact
 * powers of two, such as the shared exponents of block floating-point formats. This power is
 * therefore decomposed in the expression tree into the whole part
 * {@code w = clamp(floor(x), -1100, 1100)} and the fraction {@code x - w}, both ordinary
 * expression nodes (so the exponent is shared and common subexpressions can be declared once),
 * and rendered through {@link LanguageOperations#powerOfTwo(String, String)}, which scales exactly
 * by the whole part. The clamp keeps the integer conversion of the whole part defined and lies
 * beyond every finite power of two in double precision, so an exponent outside it still
 * overflows or underflows.</p>
 *
 * <p>Everything else, evaluation, bounds, the derivative and the base and exponent children,
 * is that of the {@link Exponent} it is. {@link Exponent#create(Expression, Expression)} creates
 * it for every power whose base is a constant power of two.</p>
 *
 * @see Exponent#create(Expression, Expression)
 */
public class PowerOfTwo extends Exponent {
	/** The largest magnitude of the whole part, beyond every finite double-precision power of two. */
	private static final double WHOLE_LIMIT = 1100.0;

	/**
	 * Constructs a power of two from its exponent and the decomposition of that exponent.
	 *
	 * @param exponent the exponent
	 * @param fraction the exponent less its whole part
	 * @param whole    the clamped whole part of the exponent
	 */
	protected PowerOfTwo(Expression<Double> exponent, Expression<Double> fraction,
						 Expression<Double> whole) {
		super(new DoubleConstant(2.0), exponent, fraction, whole);
	}

	/** {@inheritDoc} Renders through {@link LanguageOperations#powerOfTwo(String, String)}. */
	@Override
	public String getExpression(LanguageOperations lang) {
		return lang.powerOfTwo(getChildren().get(2).getExpression(lang),
				getChildren().get(3).getExpression(lang));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The children are the base, the exponent, the fraction and the whole part. A replaced base
	 * or a constant exponent is no longer this power, whose decomposition then does not apply, so
	 * the result is the {@link Exponent#of(Expression, Expression) power} of those two.</p>
	 */
	@Override
	public Expression<Double> recreate(List<Expression<?>> children) {
		if (children.size() != 4) {
			throw new UnsupportedOperationException();
		}

		Expression<Double> base = (Expression<Double>) children.get(0);
		Expression<Double> exponent = (Expression<Double>) children.get(1);
		if (base.doubleValue().orElse(0.0) != 2.0 || exponent.doubleValue().isPresent()) {
			return Exponent.of(base, exponent);
		}

		return new PowerOfTwo(exponent, (Expression<Double>) children.get(2),
				(Expression<Double>) children.get(3)).process();
	}

	/**
	 * Creates {@code 2^exponent} for {@link Exponent#create(Expression, Expression)}, which has
	 * already folded a constant exponent and is the only way to obtain a {@link PowerOfTwo}.
	 *
	 * <p>The exponent is read three times (by the power, its whole part and its fraction) and
	 * the whole part twice, and each read is {@link Expression#process() processed} so the
	 * active {@link io.almostrealism.scope.ExpressionCache} counts every occurrence. An exponent
	 * worth declaring is then a candidate for
	 * {@link io.almostrealism.scope.CommonSubexpressions common sub-expression replacement},
	 * and the generated code computes it once rather than once for every read.</p>
	 *
	 * @param exponent the exponent, whose value is not constant
	 * @return a new {@link PowerOfTwo}
	 */
	protected static PowerOfTwo of(Expression<Double> exponent) {
		Expression<Double> whole = Max.of(
				Min.of(Floor.of(exponent.process()), new DoubleConstant(WHOLE_LIMIT)),
				new DoubleConstant(-WHOLE_LIMIT));
		Expression<Double> fraction = Difference.of(exponent.process(), whole.process());
		return new PowerOfTwo(exponent.process(), fraction, whole.process());
	}
}
