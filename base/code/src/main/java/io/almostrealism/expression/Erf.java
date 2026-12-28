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
import io.almostrealism.sequence.Index;

import java.util.List;

/**
 * The error function {@code erf(x) = 2 / sqrt(pi) * integral from 0 to x of exp(-t^2) dt}.
 *
 * <p>The value is the approximation 7.1.26 of Abramowitz and Stegun, whose absolute error is
 * below 1.5e-7, finer than single precision resolves near one. For {@code a = |x|} and
 * {@code t = 1 / (1 + p a)} the magnitude is {@code 1 - (a1 t + a2 t^2 + a3 t^3 + a4 t^4 + a5 t^5)
 * exp(-a^2)}, and the function is odd, so with {@code s} the sign of {@code x} it is
 * {@code s - s (a1 t + ... + a5 t^5) exp(-x^2)}. Not every backend provides an error function,
 * so the approximation is what is rendered.</p>
 *
 * <p>This expression <em>is</em> that sum: it extends {@link Sum} with the two terms {@code s} and
 * {@code -s (a1 t + ... + a5 t^5) exp(-x^2)}, so it simplifies as the sum does. When the operand
 * cannot be negative the sign is the constant {@code 1}, and subtracting one from the error
 * function leaves only the second term. What the sum alone would not give is a clean derivative:
 * {@link #delta(CollectionExpression)} is {@code 2 / sqrt(pi) exp(-x^2)} times the operand's
 * delta, rather than the derivative of the approximation's polynomial.</p>
 *
 * @see Exp
 * @author Michael Murray
 */
public class Erf extends Sum<Double> {
	/** The constant {@code p} of the substitution {@code t = 1 / (1 + p |x|)}. */
	public static final double P = 0.3275911;

	/** The polynomial coefficients {@code a1} through {@code a5}, lowest power first. */
	private static final double[] COEFFICIENTS = {
			0.254829592, -0.284496736, 1.421413741, -1.453152027, 1.061405429
	};

	/** The operand whose error function this is. */
	private final Expression<Double> input;

	/**
	 * Constructs the error function of the given operand from its two terms.
	 *
	 * @param input the operand
	 * @param sign  the sign of the operand, {@code 1} or {@code -1}
	 * @param tail  the term {@code -s (a1 t + ... + a5 t^5) exp(-x^2)}
	 */
	protected Erf(Expression<Double> input, Expression<? extends Number> sign,
				  Expression<? extends Number> tail) {
		super(List.of(sign, tail));
		this.input = input;
	}

	/**
	 * Returns the operand whose error function this is.
	 *
	 * @return the operand
	 */
	public Expression<Double> getInput() { return input; }

	/**
	 * Rebuilds this error function over two terms that replace its own without changing its
	 * value, as simplification and invariant extraction do, so the result keeps the operand and
	 * with it the derivative of the error function. A different number of terms is no longer
	 * this error function and is rebuilt as the plain {@link Sum} it is.
	 *
	 * @param children the replacement terms
	 * @return the error function over the replacement terms, or their sum
	 */
	@Override
	public Expression<Double> recreate(List<Expression<?>> children) {
		if (children.size() != 2) return super.recreate(children);

		return new Erf(input, (Expression<? extends Number>) children.get(0),
				(Expression<? extends Number>) children.get(1)).process();
	}

	/**
	 * Substitutes the value into the operand and rebuilds the error function of the result,
	 * since a substitution changes the operand that {@link #delta(CollectionExpression)} reads
	 * as well as the terms.
	 *
	 * @param name  the name of the variable to replace
	 * @param value the value to substitute
	 * @return the error function of the substituted operand, or this if nothing changed
	 */
	@Override
	public Expression<Double> withValue(String name, Number value) {
		return rebuild(input.withValue(name, value));
	}

	/**
	 * Replaces the target within the operand and rebuilds the error function of the result.
	 *
	 * @param target      the expression to find and replace
	 * @param replacement the expression to substitute for the target
	 * @return the replacement if this is the target, otherwise the error function of the
	 *         operand with the replacement applied
	 */
	@Override
	public Expression<Double> replace(Expression target, Expression replacement) {
		if (this.equals(target)) return replacement;
		return rebuild(input.replace(target, replacement));
	}

	/**
	 * Substitutes the index within the operand and rebuilds the error function of the result.
	 *
	 * @param index the index to replace
	 * @param e     the expression to substitute for the index
	 * @return the error function of the substituted operand, or this if the index is absent
	 */
	@Override
	public Expression<Double> withIndex(Index index, Expression<?> e) {
		if (!containsIndex(index)) return this;
		return rebuild(input.withIndex(index, e));
	}

	/**
	 * Returns the error function of the given operand, which is this one when the operand is
	 * unchanged.
	 *
	 * @param operand the operand after a substitution
	 * @return this if the operand is unchanged, otherwise the error function of the operand
	 */
	protected Expression<Double> rebuild(Expression<Double> operand) {
		return operand == input ? this : of(operand);
	}

	/**
	 * The derivative of the error function is {@code 2 / sqrt(pi) exp(-x^2)}, so the delta is
	 * the product of the operand's delta and that cofactor.
	 *
	 * @param target the expression to differentiate with respect to
	 * @return the delta of this error function
	 */
	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		CollectionExpression<?> delta = input.delta(target);
		CollectionExpression<?> cofactor = new ConstantCollectionExpression(target.getShape(), derivative());
		return product(target.getShape(), List.of(delta, cofactor));
	}

	/**
	 * Returns the derivative of this error function with respect to its operand,
	 * {@code 2 / sqrt(pi) exp(-x^2)}.
	 *
	 * @return the derivative of the error function at the operand
	 */
	public Expression<Double> derivative() {
		Expression<?> square = Product.of(input, input);
		return (Expression<Double>) Product.of(new DoubleConstant(2.0 / Math.sqrt(Math.PI)),
				Exp.of(Minus.of(square)));
	}

	/**
	 * Computes the approximation of the error function this expression renders, for a known
	 * value, which is how {@link #of(Expression)} folds a constant operand.
	 *
	 * @param x the operand
	 * @return the approximate error function of {@code x}
	 */
	private static double value(double x) {
		double a = Math.abs(x);
		double t = 1.0 / (1.0 + P * a);
		double polynomial = 0.0;
		for (int i = COEFFICIENTS.length - 1; i >= 0; i--) {
			polynomial = (polynomial + COEFFICIENTS[i]) * t;
		}

		return Math.signum(x) * (1.0 - polynomial * Math.exp(-a * a));
	}

	/**
	 * Creates the error function of the given operand, folding a constant operand to a
	 * {@link DoubleConstant}. A non-FP operand is widened with {@link Expression#toDouble()}.
	 *
	 * @param input the operand
	 * @return a constant if the operand has a known value, otherwise a new {@code Erf}
	 */
	public static Expression<Double> of(Expression<?> input) {
		if (input.doubleValue().isPresent()) {
			return new DoubleConstant(value(input.doubleValue().getAsDouble()));
		}

		Expression<Double> x = input.getType() == Double.class ? (Expression<Double>) input : input.toDouble();
		Expression<? extends Number> sign = x.isPossiblyNegative() ?
				Conditional.of(x.lessThan(new DoubleConstant(0.0)),
						new DoubleConstant(-1.0), new DoubleConstant(1.0)) :
				new DoubleConstant(1.0);

		Expression<?> t = Quotient.of(new DoubleConstant(1.0),
				Sum.of(new DoubleConstant(1.0), Product.of(new DoubleConstant(P), Absolute.of(x))));
		Expression<?> polynomial = new DoubleConstant(COEFFICIENTS[COEFFICIENTS.length - 1]);
		for (int i = COEFFICIENTS.length - 2; i >= 0; i--) {
			polynomial = Sum.of(Product.of(polynomial, t), new DoubleConstant(COEFFICIENTS[i]));
		}

		Expression<?> tail = Product.of(Minus.of(sign), Product.of(polynomial, t),
				Exp.of(Minus.of(Product.of(x, x))));
		return new Erf(x, sign, (Expression<? extends Number>) tail).process();
	}
}
