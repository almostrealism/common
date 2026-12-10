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

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.kernel.KernelStructureContext;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A subtraction expression that computes the difference of two or more sub-expressions.
 *
 * <p>Generates code of the form {@code a - b - c}. The factory method applies
 * constant-folding and zero-operand pruning when {@link #enableFactorySimplification} is true.</p>
 *
 * @param <T> the numeric result type
 */
public class Difference<T extends Number> extends NAryExpression<T> {
	/**
	 * When {@code true}, enables algebraic simplifications in the factory method,
	 * including zero-value pruning and negation promotion.
	 */
	public static boolean enableFactorySimplification = true;

	/**
	 * Constructs a difference expression from the given operands.
	 *
	 * @param values the operands: the first is the minuend, subsequent ones are subtrahends
	 */
	public Difference(Expression<T>... values) {
		super((Class<T>) promotedType(List.of(values)), "-", values);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The largest difference is reached when the minuend is at its upper bound
	 * and every subtrahend is at its lower bound.</p>
	 */
	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		return bound(context, true);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The smallest difference is reached when the minuend is at its lower bound
	 * and every subtrahend is at its upper bound.</p>
	 */
	@Override
	protected OptionalLong computeLowerBound(KernelStructureContext context) {
		return bound(context, false);
	}

	/**
	 * Combines the bound of the minuend in the requested direction with the
	 * opposite bound of each subtrahend.
	 *
	 * @param context the kernel structure context for bounds analysis
	 * @param upper   {@code true} for the upper bound, {@code false} for the lower bound
	 * @return the bound of this difference, or empty if any operand bound is unknown
	 */
	private OptionalLong bound(KernelStructureContext context, boolean upper) {
		List<Expression<?>> children = getChildren();
		OptionalLong first = upper ? children.get(0).upperBound(context) : children.get(0).lowerBound(context);
		if (first.isEmpty()) return OptionalLong.empty();

		long result = first.getAsLong();
		for (int i = 1; i < children.size(); i++) {
			Expression<?> child = children.get(i);
			OptionalLong term = upper ? child.lowerBound(context) : child.upperBound(context);
			if (term.isEmpty()) return OptionalLong.empty();
			result -= term.getAsLong();
		}

		return OptionalLong.of(result);
	}

	@Override
	protected boolean computePossiblyNegative() {
		return true;
	}

	@Override
	public Number computeValue(IndexValues indexValues) {
		List<Number> values = getChildren().stream()
				.map(e -> e.value(indexValues))
				.collect(Collectors.toList());

		if (values.stream().anyMatch(v -> !(v instanceof Integer))) {
			return IntStream.range(0, values.size())
					.mapToDouble(i -> i == 0 ? values.get(i).doubleValue() : -1 * values.get(i).doubleValue())
					.reduce(0.0, (a, b) -> a + b);
		} else {
			return IntStream.range(0, values.size())
					.map(i -> i == 0 ? values.get(i).intValue() : -1 * values.get(i).intValue())
					.reduce(0, (a, b) -> a + b);
		}
	}

	@Override
	public Number evaluate(Number... children) {
		double value = children[0].doubleValue();
		for (int i = 1; i < children.length; i++) {
			value = value - children[i].doubleValue();
		}

		return value;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer difference follows a progression when every term does and the
	 * negated subtrahends combine with the first term under
	 * {@link ArithmeticIndexSequence#plus(ArithmeticIndexSequence)}.</p>
	 */
	@Override
	public ArithmeticIndexSequence arithmeticSequence(Index index, long len) {
		if (isFP()) return null;

		ArithmeticIndexSequence result = getChildren().get(0).arithmeticSequence(index, len);

		for (int i = 1; result != null && i < getChildren().size(); i++) {
			ArithmeticIndexSequence term = getChildren().get(i).arithmeticSequence(index, len);
			result = term == null ? null : result.plus(term.negated());
		}

		return result;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>When the result type is {@link Integer}, the running difference is narrowed to
	 * 32 bits after each term, since truncation to {@code int} commutes with subtraction;
	 * this reproduces the wraparound that {@link #computeValue(IndexValues)} exhibits when
	 * every child is an {@link Integer} (e.g. subtracting from {@code Integer.MIN_VALUE}),
	 * which plain {@code long} arithmetic would not.</p>
	 */
	@Override
	protected double[] computeValues(IndexRange range) {
		double[][] c = range.values(getChildren());
		double[] out = new double[range.getLength()];

		if (isFP()) {
			for (int i = 0; i < out.length; i++) {
				double v = c[0][i];
				for (int j = 1; j < c.length; j++) v -= c[j][i];
				out[i] = v;
			}
		} else if (getType() == Integer.class) {
			for (int i = 0; i < out.length; i++) {
				long l = (long) c[0][i];
				for (int j = 1; j < c.length; j++) l -= (long) c[j][i];
				out[i] = IndexRange.exact((int) l);
			}
		} else {
			for (int i = 0; i < out.length; i++) {
				long l = (long) c[0][i];
				for (int j = 1; j < c.length; j++) l -= (long) c[j][i];
				out[i] = IndexRange.exact(l);
			}
		}

		return out;
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		return Difference.of(children.toArray(new Expression[0]));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Differentiation is linear, so the derivative of {@code a - b - c} is the derivative
	 * of the minuend minus the derivative of every subtrahend, {@code da - db - dc}, in the
	 * same form as {@link Sum#delta(CollectionExpression)} with the subtrahends negated as
	 * {@link Minus#delta(CollectionExpression)} negates its operand.</p>
	 */
	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		List<Expression<?>> children = getChildren();
		List<CollectionExpression<?>> terms = new ArrayList<>();
		terms.add(children.get(0).delta(target));
		for (int i = 1; i < children.size(); i++) {
			terms.add(minus(target.getShape(), children.get(i).delta(target)));
		}

		CollectionExpression delta = sum(target.getShape(), (List) terms);
		return deltaUnlessTarget(target, delta);
	}

	/**
	 * Creates a difference expression, applying simplifications such as zero-pruning
	 * and negation promotion.
	 *
	 * @param values the operands: the first is the minuend, subsequent ones are subtrahends
	 * @param <T>    the numeric result type
	 * @return a simplified expression representing the difference
	 * @throws IllegalArgumentException if no operands are provided
	 */
	public static <T> Expression<T> of(Expression... values) {
		if (values.length == 0) throw new IllegalArgumentException();
		if (!enableFactorySimplification) return new Difference(values);

		Expression first = values[0];
		OptionalDouble fd = first.doubleValue();
		OptionalLong fl = first.longValue();

		if (fd.orElse(-1.0) == 0.0) {
			return Sum.of(values).minus();
		}

		values = Stream.of(values).skip(1)
				.filter(e -> e.doubleValue().orElse(-1) != 0.0)
				.toArray(Expression[]::new);
		if (values.length == 0) return first;

		if (values.length == 1) {
			OptionalLong vl = values[0].longValue();
			OptionalDouble vd = values[0].doubleValue();

			if (fl.isPresent() && vl.isPresent()) {
				return (Expression) ExpressionFeatures.getInstance()
						.e(fl.getAsLong() - vl.getAsLong());
			} else if (fd.isPresent() && vd.isPresent()) {
				return (Expression) ExpressionFeatures.getInstance()
						.e(fd.getAsDouble() - vd.getAsDouble());
			}

			return new Difference(first, values[0]);
		}

		return new Difference(Stream.concat(Stream.of(first), Stream.of(values))
				.toArray(Expression[]::new));
	}
}
