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

import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.DefaultIndex;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The terms of a sum, seen as one group of consecutive terms that repeats: each occurrence of the
 * group has the structure of the one before it, and every integer constant in it advances by the
 * same amount from each occurrence to the next. The terms {@code a[i], a[i + 1], a[i + 2], ...}
 * repeat with a group of one term, and {@code a[i] * u, a[i + 1] * v, a[i + 2] * u, ...} with a
 * group of two.
 *
 * <p>Such a sum can be computed by a loop that adds {@link #getTerms(DefaultIndex) one group} in
 * each iteration, whose size does not depend on the number of terms. The few terms before and after
 * the repetition are kept as they are, as the {@link #getLeading() leading} and
 * {@link #getTrailing() trailing} terms, so that the leading terms, the groups in order, and the
 * trailing terms are the terms of the sum in the order the sum adds them.</p>
 *
 * @see io.almostrealism.code.ExpressionAssignment#divideWideSum(String)
 */
public class RepeatingTerms {
	/** The most terms one occurrence of the group may have. */
	public static final int MAX_GROUP_TERMS = 32;

	/** All of the terms, in the order they are added. */
	private final List<Expression<?>> terms;

	/** The position of the first term of the first occurrence of the group. */
	private final int start;

	/** The number of terms in the group. */
	private final int groupTerms;

	/** The number of occurrences of the group. */
	private final int count;

	/**
	 * Creates a view of terms already known to repeat.
	 *
	 * @param terms      all of the terms
	 * @param start      the position of the first repeating term
	 * @param groupTerms the number of terms in the group
	 * @param count      the number of occurrences of the group, at least three
	 */
	private RepeatingTerms(List<Expression<?>> terms, int start, int groupTerms, int count) {
		this.terms = terms;
		this.start = start;
		this.groupTerms = groupTerms;
		this.count = count;
	}

	/**
	 * Finds the repetition in the given terms. The shortest group that leaves few enough terms out
	 * is used, extended to as many whole repetitions of itself as fit in
	 * {@link #MAX_GROUP_TERMS}, so that a loop over the groups has little overhead per term.
	 *
	 * @param terms    the terms, in the order they are added
	 * @param maxOther the most terms allowed outside the repetition, before and after it together
	 * @return the repetition, or empty if no group repeats throughout the rest of the terms
	 */
	public static Optional<RepeatingTerms> of(List<Expression<?>> terms, int maxOther) {
		for (int period = 1; period <= MAX_GROUP_TERMS && 3 * period <= terms.size(); period++) {
			int groupTerms = period * (MAX_GROUP_TERMS / period);
			int runStart = 0;

			for (int i = 2 * period; i <= terms.size(); i++) {
				if (i < terms.size() && isProgression(
						terms.get(i - 2 * period), terms.get(i - period), terms.get(i))) {
					continue;
				}

				int count = (i - runStart) / groupTerms;
				if (count > 2 && terms.size() - count * groupTerms <= maxOther) {
					return Optional.of(new RepeatingTerms(terms, runStart, groupTerms, count));
				}

				runStart = i - 2 * period + 1;
			}
		}

		return Optional.empty();
	}

	/**
	 * Returns the number of times the group occurs.
	 *
	 * @return the number of occurrences, at least three
	 */
	public int getCount() { return count; }

	/**
	 * Returns the terms before the first occurrence of the group.
	 *
	 * @return the leading terms, possibly none
	 */
	public List<Expression<?>> getLeading() { return terms.subList(0, start); }

	/**
	 * Returns the terms after the last occurrence of the group.
	 *
	 * @return the trailing terms, possibly none
	 */
	public List<Expression<?>> getTrailing() {
		return terms.subList(start + count * groupTerms, terms.size());
	}

	/**
	 * Returns the terms of one occurrence of the group as expressions of its position.
	 *
	 * @param occurrence the position of the occurrence, from zero up to but excluding
	 *                   {@link #getCount()}
	 * @return the terms of the group at that position, in the order they are added
	 */
	public List<Expression<?>> getTerms(DefaultIndex occurrence) {
		List<Expression<?>> group = new ArrayList<>();
		for (int i = start; i < start + groupTerms; i++) {
			group.add(atOccurrence(terms.get(i), terms.get(i + groupTerms), occurrence));
		}

		return group;
	}

	/**
	 * Returns whether three expressions differ in nothing but integer constants, each of which
	 * advances by the same amount from the first to the second as from the second to the third.
	 *
	 * @param a the first expression
	 * @param b the second expression
	 * @param c the third expression
	 * @return true if the expressions are equal or are consecutive members of such a progression
	 */
	private static boolean isProgression(Expression<?> a, Expression<?> b, Expression<?> c) {
		if (!a.isSameOperation(b) || !a.isSameOperation(c)) return false;

		if (isIntegerConstant(a)) {
			long first = a.longValue().getAsLong();
			long second = b.longValue().getAsLong();
			return second - first == c.longValue().getAsLong() - second;
		}

		if (a instanceof InstanceReference) {
			ArrayVariable<?> array = getArray(a);
			if (array == null || !array.equals(getArray(b)) || !array.equals(getArray(c))) return false;
		} else if (a.getChildren().isEmpty() || a instanceof StaticReference) {
			return a.equals(b) && a.equals(c);
		}

		int children = a.getChildren().size();
		if (b.getChildren().size() != children || c.getChildren().size() != children) return false;

		for (int i = 0; i < children; i++) {
			if (!isProgression(a.getChildren().get(i), b.getChildren().get(i), c.getChildren().get(i))) {
				return false;
			}
		}

		return true;
	}

	/**
	 * Returns the member of a progression at the given position.
	 *
	 * @param first      the member at position zero
	 * @param second     the member at position one
	 * @param occurrence the position, whose limit is the number of members
	 * @return the member at the position
	 * @see #isProgression(Expression, Expression, Expression)
	 */
	private static Expression<?> atOccurrence(Expression<?> first, Expression<?> second, DefaultIndex occurrence) {
		if (first.equals(second)) return first;

		if (isIntegerConstant(first)) {
			long start = first.longValue().getAsLong();
			long step = second.longValue().getAsLong() - start;
			long count = occurrence.getLimit().orElseThrow();
			return new ArithmeticIndexSequence(start, step, 1, count, count)
					.getExpression(first instanceof LongConstant ? occurrence.toLong() : occurrence, true);
		}

		List<Expression<?>> children = new ArrayList<>();
		for (int i = 0; i < first.getChildren().size(); i++) {
			children.add(atOccurrence(first.getChildren().get(i), second.getChildren().get(i), occurrence));
		}

		return first instanceof InstanceReference ?
				getArray(first).reference(children.get(0)) : first.generate(children);
	}

	/**
	 * Returns whether the expression is a constant that may advance within a progression.
	 *
	 * @param e the expression
	 * @return true if it is an integer constant
	 */
	private static boolean isIntegerConstant(Expression<?> e) {
		return e instanceof IntegerConstant || e instanceof LongConstant;
	}

	/**
	 * Returns the array an element reference reads at a position.
	 *
	 * @param e the element reference
	 * @return the array, or {@code null} if the reference is not to a position in an array
	 */
	private static ArrayVariable<?> getArray(Expression<?> e) {
		InstanceReference<?, ?> reference = (InstanceReference<?, ?>) e;
		return !e.getChildren().isEmpty() && reference.getReferent() instanceof ArrayVariable ?
				(ArrayVariable<?>) reference.getReferent() : null;
	}
}
