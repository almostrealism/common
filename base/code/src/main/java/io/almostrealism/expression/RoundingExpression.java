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
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;

import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;

/**
 * A unary function that rounds its operand to an integer — the shared base of {@link Floor} and
 * {@link Ceiling}. A rounding function is a {@link UnaryMathFunction} with three properties that
 * the transcendental functions ({@code sin}, {@code exp}, …) do not share, and that are captured
 * here once rather than in each rounding node:
 *
 * <ul>
 *   <li><b>Integer identity.</b> Rounding a value already known to be integral returns the operand
 *       unchanged — {@code floor(n) == n} and {@code ceil(n) == n} — which {@link #rounding} applies
 *       in addition to the constant folding every unary function performs.</li>
 *   <li><b>Monotone bound.</b> Both functions are non-decreasing, so an upper bound on the operand
 *       is an upper bound on the result; {@link #computeUpperBound(KernelStructureContext)} simply
 *       propagates the operand's bound (an integral bound {@code U} satisfies both {@code floor(U)}
 *       and {@code ceil(U)} equal to {@code U}).</li>
 *   <li><b>Piecewise-constant derivative.</b> A rounding function steps between integers and is
 *       otherwise flat, so its derivative is zero everywhere it is differentiable; {@link #delta}
 *       returns the zero collection.</li>
 * </ul>
 *
 * <p>The operand is evaluated with the same {@link #applyToDouble(double)} operation its generated
 * code performs, over both a single {@link IndexValues index assignment} and an {@link IndexRange},
 * and a rounding node reports itself a {@link #isValue(IndexValues) value} exactly when its operand
 * is one. Concrete functions supply only the function name, the backing operation, and node
 * construction through the {@link UnaryMathFunction} template methods.</p>
 *
 * @see Floor
 * @see Ceiling
 */
public abstract class RoundingExpression extends UnaryMathFunction {
	/**
	 * Constructs a rounding expression over the given operand.
	 *
	 * @param input the operand to round
	 */
	protected RoundingExpression(Expression<Double> input) {
		super(input);
	}

	@Override
	public String getExpression(LanguageOperations lang) {
		OptionalDouble v = getChildren().get(0).doubleValue();
		return v.isPresent()
				? getFunctionName() + "(" + v.getAsDouble() + ")"
				: getFunctionName() + "(" + getChildren().get(0).getExpression(lang) + ")";
	}

	@Override
	public String getWrappedExpression(LanguageOperations lang) { return getExpression(lang); }

	@Override
	public OptionalDouble doubleValue() {
		OptionalDouble v = getChildren().get(0).doubleValue();
		if (v.isPresent()) return OptionalDouble.of(applyToDouble(v.getAsDouble()));
		return OptionalDouble.empty();
	}

	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		return getChildren().get(0).upperBound(context);
	}

	@Override
	public boolean isValue(IndexValues values) {
		return getChildren().get(0).isValue(values);
	}

	@Override
	public Number computeValue(IndexValues indexValues) {
		return applyToDouble((double) getChildren().get(0).value(indexValues));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Applies the rounding operation to each operand value, matching
	 * {@link #computeValue(IndexValues)}.</p>
	 */
	@Override
	protected double[] computeValues(IndexRange range) {
		double[] c = getChildren().get(0).values(range);
		double[] out = new double[range.getLength()];

		for (int i = 0; i < out.length; i++) {
			out[i] = applyToDouble(c[i]);
		}

		return out;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A rounding function is piecewise constant, so its derivative is zero everywhere it is
	 * differentiable (away from the integer boundaries where it steps).</p>
	 */
	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		return constantZero(target.getShape());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An operand that is already integral is returned unchanged, as {@link #rounding} returns it,
	 * without being {@link Expression#process() processed} again; the operand was counted by the
	 * active expression cache when it was built, so a second lookup would count it twice.</p>
	 */
	@Override
	public Expression<Double> recreate(List<Expression<?>> children) {
		if (children.size() == 1 && isRoundingIdentity(children.get(0))) {
			return (Expression<Double>) children.get(0);
		}

		return super.recreate(children);
	}

	/**
	 * Returns whether rounding the operand is the identity: it is not floating-point and is not a
	 * constant (a constant is folded instead, so the result is a {@link DoubleConstant}).
	 *
	 * @param input the operand to round
	 * @return true when rounding {@code input} returns {@code input} unchanged
	 */
	private static boolean isRoundingIdentity(Expression<?> input) {
		return !input.isFP() && !input.doubleValue().isPresent();
	}

	/**
	 * Creates a rounding expression, reducing the operand where the result is already determined.
	 *
	 * <p>Applies the following reductions in order:</p>
	 * <ol>
	 *   <li>Constant folding: a numeric literal operand becomes a {@link DoubleConstant} holding
	 *       the rounded value, computed with {@code fold}.</li>
	 *   <li>Integer identity: when the operand is not floating-point ({@code !in.isFP()}), rounding
	 *       is the identity, so the operand is returned unchanged. This eliminates the rounding call
	 *       from generated code and avoids backends (such as Metal) whose rounding overloads are
	 *       FP-only. Boolean operands are also covered, even though that case is unlikely in
	 *       practice.</li>
	 *   <li>Cast fallback: a floating-point operand is widened with {@link Expression#toDouble()} so
	 *       the emitted call always has a floating-point argument, and {@code node} builds the
	 *       expression over it.</li>
	 * </ol>
	 *
	 * <p>Only the integer identity is specific to rounding; constant folding and the cast fallback
	 * are delegated to {@link UnaryMathFunction#of}, so the identity is applied only when the
	 * operand is not a constant and folding still takes precedence for integer literals.</p>
	 *
	 * @param fold  the {@link Math} operation applied when the operand is a compile-time constant
	 * @param input the operand to round
	 * @param node  builds the rounding node from the widened operand when no reduction applies
	 * @return a constant, the operand unchanged, or {@code node}'s result
	 */
	protected static Expression<Double> rounding(DoubleUnaryOperator fold, Expression<?> input,
												 Function<Expression<Double>, ? extends Expression<Double>> node) {
		if (isRoundingIdentity(input)) {
			return (Expression<Double>) input;
		}

		return of(fold, input, node);
	}
}
