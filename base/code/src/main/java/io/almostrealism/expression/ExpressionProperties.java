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

import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexValues;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.OptionalDouble;

/**
 * Type predicates and compile-time constant-value queries for {@link Expression}.
 *
 * <p>These default methods report what an expression <em>is</em> — its result type, whether it
 * is masked or a single index, and any value it folds to at compile time. They are co-located
 * on this mixin to keep {@link Expression} focused on structure, evaluation, and simplification;
 * concrete subtypes override the ones they can answer more precisely (e.g. constants override
 * {@link #intValue()}). {@link Expression} implements this interface, so every expression
 * exposes these queries.</p>
 *
 * <p>The progressions of constant values belong here too: the
 * {@link #arithmeticSequence(Index, long) sequence} one expression takes over an index, and the
 * {@link #isProgression(Expression, Expression) progression} of distinct expressions whose integer
 * constants advance evenly.</p>
 *
 * @param <T> the numeric result type of the implementing {@link Expression}
 */
public interface ExpressionProperties<T> {

	/**
	 * Returns this query mixin as the {@link Expression} it is mixed into.
	 *
	 * @return this, viewed as an {@link Expression}
	 */
	private Expression<T> self() {
		return (Expression<T>) this;
	}

	/**
	 * Checks if this expression produces an integer result.
	 *
	 * @return {@code true} if the result type is {@link Integer}
	 */
	public default boolean isInt() { return self().getType() == Integer.class; }

	/**
	 * Checks if this expression produces a 64-bit integer result.
	 *
	 * @return {@code true} if the result type is {@link Long}
	 */
	public default boolean isLong() { return self().getType() == Long.class; }

	/**
	 * Checks if this expression produces a floating-point result. Every other result type
	 * is integral: {@link Integer}, {@link Long} and {@link Boolean}, which, as in the
	 * generated C code, is an integer taking the values 0 and 1. There is therefore no
	 * separate test for an integral result; it is {@code !isFP()}.
	 *
	 * @return {@code true} if the result type is {@link Double}
	 */
	public default boolean isFP() { return self().getType() == Double.class; }

	/**
	 * Checks if this expression represents a null value.
	 *
	 * @return {@code true} if this is a null expression; default implementation returns {@code false}
	 */
	public default boolean isNull() { return false; }

	/**
	 * Checks if this expression is masked (e.g., wrapped in a conditional or guard).
	 *
	 * @return {@code true} if this expression is masked; default implementation returns {@code false}
	 */
	public default boolean isMasked() { return false; }

	/**
	 * Returns the expression that a write to this expression lands in.
	 *
	 * <p>For most expressions that is the expression itself. An expression that only wraps the
	 * element it stands for, such as a {@link Mask} guarding an array reference, returns the
	 * wrapped element instead, exactly as its {@link Expression#assign(Expression) assignment}
	 * writes to that element. A statement that updates an element in place without an
	 * assignment, such as an atomic accumulation, writes to this target.</p>
	 *
	 * @return the expression that receives a write to this one; this expression by default
	 */
	public default Expression<T> getAssignmentTarget() { return self(); }

	/**
	 * Checks if this expression is the index of the kernel thread evaluating it.
	 *
	 * @return {@code true} if this is a kernel index; default implementation returns {@code false}
	 */
	public default boolean isKernelIndex() { return false; }

	/**
	 * Checks if this expression or any descendant is the {@link #isKernelIndex() kernel index}.
	 *
	 * @return {@code true} if the kernel index appears anywhere in this expression tree
	 */
	public default boolean containsKernelIndex() {
		return isKernelIndex() || self().getChildren().stream().anyMatch(Expression::containsKernelIndex);
	}

	/**
	 * Checks if generated code evaluates this expression in 64-bit integer arithmetic, which its
	 * {@link Expression#getType() type} does not tell: the {@link #isKernelIndex() kernel index} is
	 * typed {@link Integer} but is a 64-bit integer in every generated language, and so is every
	 * operation on it, while a {@link LongConstant} that fits in 32 bits is written as a 32-bit
	 * literal.
	 *
	 * <p>An operation is as wide as the widest of its operands. A child that is not an operand of
	 * the result (the condition of a {@link Conditional}, the operand of a {@link Cast} or the
	 * position of an {@link InstanceReference}) is disregarded. This makes it narrower than
	 * {@link #containsKernelIndex()}, which reports the kernel index anywhere within the
	 * expression.</p>
	 *
	 * @return {@code true} if the result is a 64-bit integer in generated code
	 */
	boolean isWide();

	/**
	 * Returns whether this node is a literal whose value is infinite or not a number. Such a
	 * literal needs a language that keeps non-finite values: a compiler that assumes finite
	 * math (such as Metal with fast math) folds it to an arbitrary value.
	 *
	 * @return {@code true} if this node is a non-finite literal; {@code false} by default
	 * @see Expression#containsNonFiniteLiteral()
	 */
	public default boolean isNonFiniteLiteral() { return false; }

	/**
	 * Returns {@code true} if this expression reads a declared {@link Variable} directly,
	 * so its value is only known at runtime and can be the destination of an assignment.
	 *
	 * @return {@code true} if this is a variable reference; {@code false} by default
	 */
	public default boolean isVariableReference() { return false; }

	/**
	 * Returns {@code true} if this expression references {@code variable} as a whole, at no position.
	 *
	 * @param variable the variable to compare against
	 * @return {@code true} if this is a whole reference to {@code variable}; {@code false} by default
	 */
	public default boolean isReferenceTo(Variable<?, ?> variable) { return false; }

	/**
	 * Returns {@code true} if any subset of the children of this expression may be combined,
	 * through {@link Expression#generate(List)} of that subset, into one child that takes their
	 * place without changing the value of this expression. Only an associative and commutative
	 * operation whose children share one arithmetic, such as {@link Sum}, can promise this.
	 *
	 * @return {@code true} if the operands may be grouped; {@code false} by default
	 */
	public default boolean isOperandGroupable() { return false; }

	/**
	 * Checks if this expression consists of exactly one index reference.
	 *
	 * @return {@code true} if this is a single index expression; default implementation returns {@code false}
	 */
	public default boolean isSingleIndex() { return false; }

	/**
	 * Checks if this expression is a masked single index (a guard around a single index reference).
	 *
	 * @return {@code true} if this is a masked expression whose first child is a single index
	 */
	public default boolean isSingleIndexMasked() { return isMasked() && self().getChildren().get(0).isSingleIndex(); }

	/**
	 * Checks if this expression can produce a concrete value given the specified index assignments.
	 *
	 * <p>This is used to determine if the expression can be evaluated with the given
	 * index values, which is important for sequence generation and optimization.</p>
	 *
	 * @param values the index value assignments to check against
	 * @return {@code true} if this expression can produce a value with these assignments;
	 *         default implementation returns {@code false}
	 */
	public default boolean isValue(IndexValues values) { return false; }

	/**
	 * Computes the numeric value of this expression at the given index values, which must
	 * {@link #isValue(IndexValues) determine it}.
	 *
	 * @param values the index values
	 * @return the value
	 */
	Number value(IndexValues values);

	/**
	 * Returns whether the given index values are enough to know that this expression is zero.
	 * An expression can be zero without its value being {@link #isValue(IndexValues) determined}:
	 * a {@link Mask} is zero wherever its condition does not hold, whatever it masks.
	 *
	 * @param values the index values
	 * @return {@code true} if this expression is known to be zero
	 */
	public default boolean isKnownZero(IndexValues values) {
		return isValue(values) && value(values).doubleValue() == 0.0;
	}

	/**
	 * Returns the type of a local variable that this expression can be hoisted into
	 * without changing the arithmetic of the code that refers to the variable.
	 *
	 * <p>That is this expression's own type, except for an expression typed as
	 * {@link Integer} that is promoted to {@link Long Long.class} when either</p>
	 * <ul>
	 *   <li>it refers to the {@link #isKernelIndex() kernel index}, which every generated
	 *       language renders as a 64-bit integer, so the expression is evaluated in 64 bits
	 *       wherever it appears inline. A variable of 32 bits would hold its value, but every
	 *       product or sum that the variable then takes part in would be evaluated in 32 bits
	 *       instead, and overflow where the inline expression did not &mdash; for example the
	 *       row of a flattened Jacobian position multiplied by a stride of a million; or</li>
	 *   <li>its bounds analysis indicates values that can exceed the 32-bit signed integer
	 *       range, or cannot bound it at all.</li>
	 * </ul>
	 *
	 * @return the type to declare a variable holding this expression with
	 */
	public default Class<?> getDeclarationType() {
		Class<?> type = self().getType();
		if (type != Integer.class) return type;
		if (self().containsKernelIndex()) return Long.class;

		OptionalLong upper = self().upperBound(null);
		OptionalLong lower = self().lowerBound(null);

		if (upper.isEmpty() || lower.isEmpty()) return Long.class;
		if (upper.getAsLong() > Integer.MAX_VALUE) return Long.class;
		if (lower.getAsLong() < Integer.MIN_VALUE) return Long.class;

		return type;
	}

	/**
	 * Returns the arithmetic progression this expression follows over the first
	 * {@code len} values of the given index, derived from its structure alone.
	 *
	 * <p>Index arithmetic built from an index, integer constants, sums, products and
	 * quotients by constants, moduli by constants and negations follows the form
	 * {@code offset + scale * ((i % mod) / granularity)}, and that form composes under
	 * those operations by exact rules (see {@link ArithmeticIndexSequence}). When every
	 * step of the derivation is exact the result describes the expression at every
	 * position without evaluating it; when any step is not, or the expression involves
	 * anything else (floating point, comparisons, masks, several variable factors), the
	 * result is {@code null} and the sequence must be enumerated instead. The default
	 * returns {@code null}.</p>
	 *
	 * @param index the index to vary
	 * @param len the number of index values, starting from zero
	 * @return the progression, or {@code null} if it cannot be established structurally
	 */
	public default ArithmeticIndexSequence arithmeticSequence(Index index, long len) { return null; }

	/**
	 * Returns the progressions of the terms this expression is a sum of, over the first
	 * {@code len} values of the given index, or {@code null} if any term has none.
	 *
	 * <p>A sum reports one progression per addend; anything else reports its own
	 * {@link #arithmeticSequence(Index, long)} as the single term. Consumers such as
	 * a modulus or a quotient can reason about the terms separately, dropping those
	 * that cannot affect the result, where the combined progression alone would
	 * establish nothing.</p>
	 *
	 * @param index the index to vary
	 * @param len the number of index values, starting from zero
	 * @return the term progressions, or {@code null} if any term cannot be established
	 */
	public default List<ArithmeticIndexSequence> arithmeticTerms(Index index, long len) {
		ArithmeticIndexSequence seq = arithmeticSequence(index, len);
		return seq == null ? null : List.of(seq);
	}

	/**
	 * Returns whether this expression, {@code next} and {@code after} are consecutive members of a
	 * progression of expressions: they differ in nothing but integer constants, each of which
	 * advances by the same amount from this expression to {@code next} as from {@code next} to
	 * {@code after}. Equal expressions are such a progression, in which nothing advances.
	 *
	 * <p>Where {@link #arithmeticSequence(Index, long)} describes the values one expression takes
	 * over an index, this compares the structure of distinct expressions, such as the terms of a
	 * sum that each read the next element of an array.</p>
	 *
	 * @param next  the expression that follows this one
	 * @param after the expression that follows {@code next}
	 * @return true if the three expressions are consecutive members of a progression
	 * @see #progressionMember(Expression, DefaultIndex)
	 */
	public default boolean isProgression(Expression<?> next, Expression<?> after) {
		Expression<T> self = self();
		if (!self.isSameOperation(next) || !self.isSameOperation(after)) return false;

		if (isIntegerConstant()) {
			long first = longValue().getAsLong();
			long second = next.longValue().getAsLong();
			return second - first == after.longValue().getAsLong() - second;
		}

		List<Expression<?>> children = self.getChildren();
		if (children.isEmpty()) return self.equals(next) && self.equals(after);
		if (next.getChildren().size() != children.size() ||
				after.getChildren().size() != children.size()) return false;

		for (int i = 0; i < children.size(); i++) {
			if (!children.get(i).isProgression(next.getChildren().get(i), after.getChildren().get(i))) {
				return false;
			}
		}

		return true;
	}

	/**
	 * Returns the member, at the given position, of the {@link #isProgression(Expression, Expression)
	 * progression} whose member at position zero is this expression and whose member at position one
	 * is {@code next}. Each integer constant that advances becomes the
	 * {@link ArithmeticIndexSequence#getExpression(Expression, boolean) expression} of its
	 * progression over the position; everything else is kept.
	 *
	 * <p>The two expressions must be able to begin a progression: equal, or with the same
	 * operation at every node and leaves that are either equal or both integer constants.</p>
	 *
	 * @param next     the member at position one
	 * @param position the position, whose limit is the number of members
	 * @return the member at the position
	 * @throws IllegalArgumentException if this expression and {@code next} cannot begin a
	 *                                  progression, or if the position has no limit
	 */
	public default Expression<?> progressionMember(Expression<?> next, DefaultIndex position) {
		Expression<T> self = self();
		if (self.equals(next)) return self;

		List<Expression<?>> children = self.getChildren();
		if (!self.isSameOperation(next) || next.getChildren().size() != children.size() ||
				(children.isEmpty() && !isIntegerConstant())) {
			throw new IllegalArgumentException(next + " does not follow " + self + " in a progression");
		}

		if (isIntegerConstant()) {
			long start = longValue().getAsLong();
			long step = next.longValue().getAsLong() - start;
			long count = position.getLimit().orElseThrow(() ->
					new IllegalArgumentException("The position " + position.getName() + " has no limit"));
			return new ArithmeticIndexSequence(start, step, 1, count, count)
					.getExpression(isLong() ? position.toLong() : position, true);
		}

		List<Expression<?>> members = new ArrayList<>();
		for (int i = 0; i < children.size(); i++) {
			members.add(children.get(i).progressionMember(next.getChildren().get(i), position));
		}

		return self.generate(members);
	}

	/**
	 * Returns whether this expression is an integer constant, which may advance within a
	 * {@link #isProgression(Expression, Expression) progression}: a leaf of integer type whose value
	 * is known at compile time.
	 *
	 * @return true if this is an integer constant
	 */
	private boolean isIntegerConstant() {
		return self().getChildren().isEmpty() && (isInt() || isLong()) && longValue().isPresent();
	}

	/**
	 * Checks if this expression's value is a multiple of another expression's value.
	 *
	 * <p>This method only works for compile-time constant integer expressions.
	 * Returns empty if either expression is not a constant.</p>
	 *
	 * @param e the expression to check divisibility against
	 * @return {@link Optional} containing {@code true} if this value is evenly divisible
	 *         by the other; empty if not determinable at compile time
	 */
	public default Optional<Boolean> isMultiple(Expression<?> e) {
		if (intValue().isPresent() && e.intValue().isPresent()) {
			return Optional.of(intValue().getAsInt() % e.intValue().getAsInt() == 0);
		}

		return Optional.empty();
	}

	/**
	 * Returns a value every evaluation of this integer expression is structurally known
	 * to be a multiple of: the magnitude of its value for a constant whose magnitude fits in
	 * a {@code long}, and 1 otherwise. An expression
	 * whose structure establishes a factor, such as a {@link Product} of constant factors,
	 * overrides this to report it; a caller such as
	 * {@link Quotient#tryBoundedRemainderSimplify(Sum, long)} trusts the answer to decide
	 * which terms of a sum a divisor shares a factor with.
	 *
	 * @return a positive value every evaluation of this expression is a multiple of
	 */
	public default long constantIntegerFactor() {
		OptionalLong constant = longValue();
		return constant.isPresent() && constant.getAsLong() != Long.MIN_VALUE
				? Math.abs(constant.getAsLong()) : 1;
	}

	/**
	 * Returns the compile-time boolean value of this expression, if known.
	 *
	 * <p>This method enables constant folding for boolean expressions. Subclasses
	 * representing constant boolean values should override this method.</p>
	 *
	 * @return an {@link Optional} containing the boolean value if this expression
	 *         represents a compile-time constant; empty otherwise
	 */
	public default Optional<Boolean> booleanValue() { return Optional.empty(); }

	/**
	 * Returns the operand this expression tests for equality against the given constant,
	 * if this expression is such a test (e.g. {@code x == 1} reports {@code x} for
	 * {@code value} 1).
	 *
	 * @param value the constant the operand must be compared against
	 * @return the operand compared against {@code value}; empty if this expression is not
	 *         an equality test against that constant (the default)
	 */
	public default Optional<Expression<?>> equalityOperand(double value) { return Optional.empty(); }

	/**
	 * Returns a simplified form of the equality {@code this == other} that follows from
	 * the structure of this expression, if there is one. {@link Equals} consults the
	 * left-hand side of every equality it creates; subtypes that know how an equality
	 * against them reduces (for example {@link Mask}) override this. A reduction must preserve
	 * the value of the equality for every value of its operands: under integer division,
	 * for instance, {@code x / d == c} is not {@code x == c * d}, so {@link Quotient} offers none.
	 *
	 * @param other  the right-hand side of the equality
	 * @return the simplified equality; empty if this expression offers none (the default)
	 */
	public default Optional<Expression<?>> equalityWith(Expression<?> other) {
		return Optional.empty();
	}

	/**
	 * Returns the additive terms of this expression. An expression that is not a
	 * sum is its own single term; {@link Sum} overrides this to return its operands.
	 *
	 * @return the list of additive terms
	 */
	public default List<Expression<?>> getTerms() {
		return List.of(self());
	}

	/**
	 * Returns the compile-time integer value of this expression, if known.
	 *
	 * <p>This method enables constant folding for integer expressions. Subclasses
	 * representing constant integer values should override this method.</p>
	 *
	 * @return an {@link OptionalInt} containing the integer value if this expression
	 *         represents a compile-time constant; empty otherwise
	 */
	public default OptionalInt intValue() { return OptionalInt.empty(); }

	/**
	 * Returns the compile-time long value of this expression, if known.
	 *
	 * <p>By default, this returns the integer value promoted to long. Subclasses
	 * representing constant long values should override this method.</p>
	 *
	 * @return an {@link OptionalLong} containing the long value if this expression
	 *         represents a compile-time constant; empty otherwise
	 */
	public default OptionalLong longValue() {
		OptionalInt intValue = intValue();
		return intValue.isPresent() ? OptionalLong.of(intValue.getAsInt()) : OptionalLong.empty();
	}

	/**
	 * Returns the compile-time double value of this expression, if known.
	 *
	 * <p>By default, this returns the integer value promoted to double. Subclasses
	 * representing constant floating-point values should override this method.</p>
	 *
	 * @return an {@link OptionalDouble} containing the double value if this expression
	 *         represents a compile-time constant; empty otherwise
	 */
	public default OptionalDouble doubleValue() {
		OptionalInt intValue = intValue();
		return intValue.isPresent() ? OptionalDouble.of(intValue.getAsInt()) : OptionalDouble.empty();
	}

	/**
	 * Returns the integer {@code m} for which this expression is the compile-time constant
	 * {@code 2^m}, such as {@code 1} for {@code 2}, {@code 2} for {@code 4} or {@code -1} for
	 * {@code 0.5}. Only a power of two within the normal double-precision range qualifies.
	 *
	 * @return the power of two this constant is; empty if its {@link #doubleValue() value} is
	 *         unknown or is not an exact, normal power of two
	 */
	public default OptionalInt powerOfTwoExponent() {
		OptionalDouble value = doubleValue();
		if (value.isEmpty()) return OptionalInt.empty();

		double v = value.getAsDouble();
		if (v < Double.MIN_NORMAL || !Double.isFinite(v)) return OptionalInt.empty();

		int m = Math.getExponent(v);
		return v == Math.scalb(1.0, m) ? OptionalInt.of(m) : OptionalInt.empty();
	}

	/**
	 * Orders this expression against {@code other} by structure alone, ignoring the value of
	 * every {@link Constant} in either tree: nodes are compared by their
	 * {@link Expression#shapeHash() shape hash}, then by their number of children, and then
	 * child by child. Two expressions that differ only
	 * in the values of their constants, such as {@code (k + 5) * 3} and {@code (k + 6) * 4},
	 * compare equal, so an order built on this keeps them in the same place relative to any
	 * other expression. {@link #compareConstants(Expression)} orders such expressions.
	 *
	 * <p>A result of zero does not imply that the structures are equal, since distinct
	 * operations can share a shape hash; a total order must break such ties further.</p>
	 *
	 * @param other the expression to order this one against
	 * @return a negative, zero or positive value as this expression orders before, with or
	 *         after {@code other}
	 */
	public default int compareShape(Expression<?> other) {
		if (this == other) return 0;

		int c = Integer.compare(self().shapeHash(), other.shapeHash());
		if (c != 0) return c;

		List<Expression<?>> children = self().getChildren();
		List<Expression<?>> others = other.getChildren();
		c = Integer.compare(children.size(), others.size());
		if (c != 0) return c;

		for (int i = 0; i < children.size(); i++) {
			c = children.get(i).compareShape(others.get(i));
			if (c != 0) return c;
		}

		return 0;
	}

	/**
	 * Orders this expression against {@code other} by the values of the constants they hold,
	 * taken in the order a depth-first walk of both trees meets them, which is meaningful when
	 * the two {@link #compareShape(Expression) have the same shape}. The first pair of
	 * constants whose values differ decides the order, so {@code (k + 5) * 3} orders before
	 * {@code (k + 6) * 3}, and a group of terms whose constants all advance together keeps one
	 * order throughout.
	 *
	 * <p>Two leaves are ordered by numeric value: exactly when both have a
	 * {@link #longValue() long value}, otherwise by their {@link #doubleValue() double values}.
	 * A leaf with no numeric value, such as a boolean constant or an index, orders with any
	 * other leaf. Every leaf is compared the same way, whatever its kind, so the order is the
	 * same from either side. Expressions with different numbers of children order by that
	 * number, which a pair of the same shape never has.</p>
	 *
	 * @param other the expression to order this one against
	 * @return a negative, zero or positive value as the constants of this expression order
	 *         before, with or after those of {@code other}
	 */
	public default int compareConstants(Expression<?> other) {
		if (this == other) return 0;

		List<Expression<?>> children = self().getChildren();
		List<Expression<?>> others = other.getChildren();
		int c = Integer.compare(children.size(), others.size());
		if (c != 0) return c;

		if (children.isEmpty()) {
			OptionalLong value = longValue();
			OptionalLong otherValue = other.longValue();
			if (value.isPresent() && otherValue.isPresent()) {
				return Long.compare(value.getAsLong(), otherValue.getAsLong());
			}

			OptionalDouble fp = doubleValue();
			OptionalDouble otherFp = other.doubleValue();
			if (fp.isPresent() && otherFp.isPresent()) {
				return Double.compare(fp.getAsDouble(), otherFp.getAsDouble());
			}

			return 0;
		}

		for (int i = 0; i < children.size(); i++) {
			c = children.get(i).compareConstants(others.get(i));
			if (c != 0) return c;
		}

		return 0;
	}
}
