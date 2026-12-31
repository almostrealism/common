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

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.scope.Scope;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.function.IntFunction;

/**
 * A ternary conditional expression that evaluates to one of two branches
 * depending on a boolean condition.
 *
 * <p>Generates code of the form {@code condition ? positive : negative}.
 * When {@link #enableSimplification} is active and a kernel series provider is
 * available, the condition may be resolved statically and the result replaced
 * with the appropriate branch expression or an equivalent arithmetic form.</p>
 *
 * @param <T> the numeric type of the conditional result
 */
public class Conditional<T extends Number> extends Expression<T> {
	/**
	 * When {@code true}, enables algebraic simplification of conditional expressions
	 * when the condition can be statically resolved through the kernel series provider.
	 */
	public static boolean enableSimplification = false;

	/**
	 * When {@code true}, logs a warning if the positive branch value equals the
	 * right-hand side of an equality condition, which may indicate a redundant branch.
	 */
	public static boolean enableInputBranchWarning = false;

	/**
	 * Constructs a conditional expression with the given condition and branch expressions.
	 *
	 * @param type     the Java numeric type of the result
	 * @param condition the boolean-valued guard expression
	 * @param positive  the expression yielded when the condition is true
	 * @param negative  the expression yielded when the condition is false
	 * @throws IllegalArgumentException if the condition already has a statically known boolean value
	 */
	protected Conditional(Class<T> type, Expression<Boolean> condition,
						  Expression<Double> positive, Expression<Double> negative) {
		super(type, condition, positive, negative);

		if (condition.booleanValue().isPresent()) {
			throw new IllegalArgumentException();
		}
	}

	/**
	 * Returns the boolean-valued guard expression that selects between the two branches.
	 * This is the first child; the accessor localises the erasure cast to the boolean
	 * type that the condition always carries.
	 *
	 * @return the condition expression
	 */
	public Expression<Boolean> getCondition() {
		return (Expression<Boolean>) getChildren().get(0);
	}

	/** {@inheritDoc} The condition selects a branch, but is not an operand of the result. */
	@Override
	protected boolean computeWide() {
		return !isFP() && (getChildren().get(1).isWide() || getChildren().get(2).isWide());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Only the condition is always evaluated; which of the branches is depends on it.</p>
	 */
	@Override
	public List<Expression<?>> getUnconditionalChildren() { return List.of(getCondition()); }

	@Override
	public String getExpression(LanguageOperations lang) {
		return getCondition().getWrappedExpression(lang) + " ? " +
				getChildren().get(1).getWrappedExpression(lang) +
				" : " + getChildren().get(2).getWrappedExpression(lang);
	}

	@Override
	public boolean isValue(IndexValues values) {
		// TODO  This should just be the parent implementation
		return getCondition().isValue(values) &&
				getChildren().get(1).isValue(values) &&
				getChildren().get(2).isValue(values);
	}

	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		OptionalLong l = getChildren().get(1).upperBound(context);
		OptionalLong r = getChildren().get(2).upperBound(context);
		if (l.isPresent() && r.isPresent()) {
			return OptionalLong.of(Math.max(l.getAsLong(), r.getAsLong()));
		}

		return OptionalLong.empty();
	}

	@Override
	public Number evaluate(Number... children) {
		return children[0].doubleValue() != 0.0 ? children[1] : children[2];
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Selects the positive or negative branch value at each position according to
	 * whether the condition is non-zero there, matching {@link #evaluate(Number...)}.</p>
	 */
	@Override
	protected double[] computeValues(IndexRange range) {
		double[] condition = getCondition().values(range);
		double[] positive = getChildren().get(1).values(range);
		double[] negative = getChildren().get(2).values(range);
		double[] out = new double[range.getLength()];

		for (int i = 0; i < out.length; i++) {
			out[i] = condition[i] != 0.0 ? positive[i] : negative[i];
		}

		return out;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The derivative selects the derivative of whichever branch the condition would,
	 * {@code condition ? d(positive)/dx : d(negative)/dx}. The condition is treated as
	 * independent of the target, so the measure-zero boundary where it flips is not
	 * differentiated. This is the general form of {@link Max#delta(CollectionExpression)}
	 * and {@link Min#delta(CollectionExpression)}.</p>
	 */
	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		return conditional(target.getShape(),
				getCondition(),
				getChildren().get(1).delta(target),
				getChildren().get(2).delta(target));
	}

	@Override
	public Expression simplify(KernelStructureContext context, int depth) {
		Expression<?> flat = super.simplify(context, depth);
		if (!enableSimplification || !(flat instanceof Conditional)) return flat;

		Expression<Boolean> condition = (Expression<Boolean>) flat.getChildren().get(0);
		Expression<Double> positive = (Expression<Double>) flat.getChildren().get(1);
		Expression<Double> negative = (Expression<Double>) flat.getChildren().get(2);

		OptionalDouble ld = positive.doubleValue();
		OptionalDouble rd = negative.doubleValue();

		boolean replaceCondition = false;
		if (context.getSeriesProvider() != null && !flat.isSingleIndexMasked()) {
			int len = context.getSeriesProvider().getMaximumLength().orElse(0);
			OptionalLong max = condition.getIndices().stream()
					.mapToLong(id -> id.upperBound(context).orElse(Integer.MAX_VALUE))
					.findFirst();
			if (max.isPresent()) {
				replaceCondition = max.getAsLong() < len;
			}
		}

		if (replaceCondition) {
			Expression<?> series = context.getSeriesProvider().getSeries(condition);
			Optional<Boolean> r = series.booleanValue();

			if (r.isPresent()) {
				return r.get() ? positive : negative;
			}

			Optional<Expression<?>> indicator = series.equalityOperand(1.0);

			if (indicator.isPresent()) {
				Expression<?> exp = indicator.get();

				if (rd.isPresent() && rd.getAsDouble() == 0) {
					return exp.multiply(positive);
				} else if (ld.isPresent() && ld.getAsDouble() == 0) {
					return exp.add(1).imod(2).multiply(negative);
				} else {
					return exp.multiply(positive).add(exp.add(1).imod(2).multiply(negative));
				}
			}
		}

		return Conditional.of(condition, positive, negative);
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		if (children.size() != 3) throw new UnsupportedOperationException();
		return Conditional.of((Expression<Boolean>) children.get(0),
				children.get(1), children.get(2));
	}

	/**
	 * Creates and post-processes a conditional expression for the given branches.
	 * Delegates to {@link #create} and then applies {@link Expression#process}.
	 *
	 * @param condition the boolean guard expression
	 * @param positive  the branch used when the condition is true
	 * @param negative  the branch used when the condition is false
	 * @return a simplified or restructured expression representing the conditional
	 */
	public static Expression of(Expression<Boolean> condition, Expression<?> positive, Expression<?> negative) {
		return create(condition, positive, negative).process();
	}

	/**
	 * Constructs a conditional expression, applying constant-folding and structural
	 * optimizations before returning the result.
	 *
	 * <p>If the condition has a statically known boolean value the corresponding branch
	 * is returned directly. If both branches are equal a single constant is returned.
	 * If one branch is zero the expression is converted to a {@link Mask}.</p>
	 *
	 * <p>Branches of different types give the {@linkplain NAryExpression#promotedType promoted}
	 * type, as the operands of an arithmetic operation do: a
	 * conditional selecting between an {@link Integer} and a {@link Long} is a {@link Long}, and
	 * only a floating-point branch makes it floating-point. An integer branch is routinely
	 * replaced by a {@link Long} reference to a declared common subexpression, so treating any
	 * type mismatch as floating-point would turn an integer index computation into a
	 * floating-point one, which an integer {@link Mod} around it cannot accept. A non-numeric
	 * branch mixed with a branch of another type gives a floating-point conditional; see
	 * {@link #branchType}.</p>
	 *
	 * @param condition the boolean guard expression
	 * @param positive  the branch used when the condition is true
	 * @param negative  the branch used when the condition is false
	 * @return the optimized expression representing the conditional
	 */
	public static Expression create(Expression<Boolean> condition, Expression<?> positive, Expression<?> negative) {
		Optional<Boolean> cond = condition.booleanValue();

		if (cond.isPresent()) {
			return cond.get() ? positive : negative;
		}

		OptionalDouble cd = condition.doubleValue();

		if (cd.isPresent()) {
			Scope.console.features(Conditional.class)
					.warn("Conditional created with numeric condition");
			return cd.getAsDouble() == 0.0 ? negative : positive;
		}

		OptionalDouble ld = positive.doubleValue();
		OptionalDouble rd = negative.doubleValue();

		if (enableInputBranchWarning && ld.isPresent()
				&& condition.equalityOperand(ld.getAsDouble()).isPresent()) {
			Scope.console.features(Conditional.class)
					.warn("Conditional output is equivalent to a branch of the condition");
		}

		if (rd.isPresent() && ld.isPresent() && rd.getAsDouble() == ld.getAsDouble()) {
			boolean fp = positive.isFP() || negative.isFP();
			return fp ? new DoubleConstant(rd.getAsDouble()) :
					ExpressionFeatures.getInstance().e((long) rd.getAsDouble());
		}

		if (rd.isPresent() && rd.getAsDouble() == 0.0) {
			return Mask.of(condition, positive);
		}

		if (ld.isPresent() && ld.getAsDouble() == 0.0) {
			return Mask.of(condition.not(), negative);
		}

		return new Conditional(branchType(positive, negative), condition, positive, negative);
	}

	/**
	 * Determines the type of a conditional selecting between the given branches.
	 *
	 * <p>Branches of the same type give that type. Numeric branches of different types give
	 * their {@linkplain NAryExpression#promotedType promoted} type. A branch whose type is not
	 * a {@link Number} (a {@link Boolean} comparison, for example) has no numeric promotion,
	 * so a conditional mixing it with a branch of any other type is floating-point, which is
	 * the type every generated language can represent both branches in.</p>
	 *
	 * @param positive the branch used when the condition is true
	 * @param negative the branch used when the condition is false
	 * @return the type of the conditional
	 */
	private static Class<?> branchType(Expression<?> positive, Expression<?> negative) {
		if (positive.getType() == negative.getType()) {
			return positive.getType();
		}

		if (Number.class.isAssignableFrom(positive.getType())
				&& Number.class.isAssignableFrom(negative.getType())) {
			return NAryExpression.promotedType(List.of(positive, negative));
		}

		return Double.class;
	}

	/**
	 * Builds a linear selection over {@code count} candidate values, choosing the one
	 * whose branch position equals the integer value of {@code index} at runtime.
	 *
	 * <p>The result is a right-folded chain of {@link #of(Expression, Expression, Expression)}
	 * conditionals equivalent to
	 * {@code index == count-1 ? valueAt(count-1) : ( ... : (index == 1 ? valueAt(1) : valueAt(0)))}.
	 * The branch for position {@code 0} is the final fallback, so callers must supply a selector
	 * already reduced into {@code [0, count)} (for example via {@code imod(count)}) — the position
	 * {@code 0} value is returned whenever the selector matches none of positions {@code 1..count-1}.
	 * When {@code count} is one, {@code valueAt(0)} is returned directly with no conditional.</p>
	 *
	 * @param index   the integer-valued selector expression, assumed to be in {@code [0, count)}
	 * @param count   the number of candidate branches; must be at least one
	 * @param valueAt supplies the candidate value for each branch position in {@code [0, count)}
	 * @return an expression that evaluates to the selected branch value
	 * @throws IllegalArgumentException if {@code count} is less than one
	 */
	public static Expression select(Expression<?> index, int count, IntFunction<Expression<?>> valueAt) {
		if (count < 1) {
			throw new IllegalArgumentException("count must be at least one (was " + count + ")");
		}

		Expression v = valueAt.apply(0);

		for (int j = 1; j < count; j++) {
			v = Conditional.of(index.eq(new IntegerConstant(j)), valueAt.apply(j), v);
		}

		return v;
	}
}