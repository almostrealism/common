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
 * @see io.almostrealism.code.WriteStatement#simplify(io.almostrealism.kernel.KernelStructureContext, int)
 */
public class RepeatingTerms {
	/**
	 * The number of terms up to which a short group is extended by repeating it, so that the cost
	 * of an iteration of a loop over the groups is spread over about this many terms. A group that
	 * is longer already is used as it is: this does not limit how long a group may be.
	 */
	public static final int EXTENDED_GROUP_TERMS = 32;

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
	 * {@link #EXTENDED_GROUP_TERMS}, so that a loop over the groups has little overhead per term.
	 *
	 * <p>A group of any length is found if it occurs at least three times; two occurrences cannot
	 * show that the constants advance evenly. The search for a group of one length ends once more
	 * terms than {@code maxOther} precede whatever repetition of it may remain, so terms that do
	 * not repeat are rejected after only their first few are examined at each length.</p>
	 *
	 * <p>Before that search, a length is rejected if the terms fail to repeat with it anywhere in
	 * the {@link #findBreak(List, int, int, int, int[]) middle} that every repetition of it must
	 * cover. That check begins with the terms at which the previous length was rejected, and then
	 * proceeds from both ends of the middle. Terms that repeat for a long stretch and then stop,
	 * or whose repetition is broken at one place, are therefore rejected after a few comparisons
	 * at most lengths rather than after the whole stretch is examined again.</p>
	 *
	 * @param terms    the terms, in the order they are added
	 * @param maxOther the most terms allowed outside the repetition, before and after it together
	 * @return the repetition, or empty if no group repeats throughout the rest of the terms
	 */
	public static Optional<RepeatingTerms> of(List<Expression<?>> terms, int maxOther) {
		int[] suspects = new int[0];

		for (int period = 1; 3 * period <= terms.size(); period++) {
			int position = findBreak(terms, period,
					maxOther + 2 * period, terms.size() - maxOther, suspects);
			if (position >= 0) {
				suspects = new int[] { position - 2 * period, position - period, position };
				continue;
			}

			int groupTerms = period * Math.max(1, EXTENDED_GROUP_TERMS / period);
			int runStart = 0;

			for (int i = 2 * period; i <= terms.size() && runStart <= maxOther; i++) {
				if (i < terms.size() && isContinued(terms, period, i)) continue;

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
	 * Finds a term, at a position from {@code from} up to but excluding {@code to}, that does not
	 * {@link #isContinued(List, int, int) continue} the progression of the terms one and two
	 * periods before it. A repetition with the given period, whose leading and trailing terms
	 * together number at most {@code maxOther}, begins at a position no greater than
	 * {@code maxOther} and ends at a position no less than the number of terms less
	 * {@code maxOther}, so every term from {@code maxOther} plus two periods up to that end continues
	 * such a progression, and there is no such repetition if this finds a term that does not.
	 *
	 * <p>The progressions that contain a suspect are examined first. When a repetition is broken at
	 * one place, by an irregular term or by a second run of terms that begins there, the terms that
	 * showed it for one period nearly always show it for the next as well. The rest of the positions
	 * are then examined alternately from either end of the range, so that a range whose terms stop
	 * repeating near either of its ends is rejected quickly.</p>
	 *
	 * @param terms    the terms
	 * @param period   the number of terms between the members of each progression
	 * @param from     the first position to examine, no less than two periods
	 * @param to       the position after the last to examine, no greater than the number of terms
	 * @param suspects the positions of terms likely not to belong to a progression, possibly none
	 * @return the position of a term that does not continue its progression, or -1 if every term in
	 *         the range does, including when the range is empty
	 */
	private static int findBreak(List<Expression<?>> terms, int period, int from, int to, int[] suspects) {
		for (int suspect : suspects) {
			for (int i = suspect; i <= suspect + 2 * period; i += period) {
				if (i >= from && i < to && !isContinued(terms, period, i)) return i;
			}
		}

		for (int low = from, high = to - 1; low <= high; low++, high--) {
			if (!isContinued(terms, period, low)) return low;
			if (high != low && !isContinued(terms, period, high)) return high;
		}

		return -1;
	}

	/**
	 * Returns whether the term at a position continues the
	 * {@link #isProgression(Expression, Expression, Expression) progression} of the terms one and
	 * two periods before it.
	 *
	 * @param terms    the terms
	 * @param period   the number of terms between the members of the progression
	 * @param position the position of the term, no less than two periods
	 * @return true if the three terms are consecutive members of a progression
	 */
	private static boolean isContinued(List<Expression<?>> terms, int period, int position) {
		return isProgression(terms.get(position - 2 * period), terms.get(position - period), terms.get(position));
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

		int children = a.getChildren().size();
		if (children == 0) return a.equals(b) && a.equals(c);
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

		return first.generate(children);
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
}
