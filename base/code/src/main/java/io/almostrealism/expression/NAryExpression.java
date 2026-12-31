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

import io.almostrealism.sequence.IndexValues;
import io.almostrealism.lang.LanguageOperations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * An n-ary infix expression that joins two or more sub-expressions with the same operator.
 *
 * <p>Generates code of the form {@code a op b op c}. Subclasses specialise this for
 * specific operators such as {@code +}, {@code *}, and {@code &}.</p>
 *
 * @param <T> the result type of the expression
 */
public class NAryExpression<T> extends Expression<T> {

	/** The infix operator string used to join child expressions (e.g. {@code "+"}, {@code "&"}). */
	private final String operator;

	/**
	 * Constructs an n-ary expression from a list of operands.
	 *
	 * @param type     the result type
	 * @param operator the infix operator joining the operands
	 * @param values   the operand expressions; must have at least two elements
	 */
	public NAryExpression(Class<T> type, String operator, List<Expression<?>> values) {
		this(type, operator, values.toArray(new Expression[0]));
	}

	/**
	 * Constructs an n-ary expression from a varargs array of operands.
	 *
	 * @param type     the result type
	 * @param operator the infix operator joining the operands
	 * @param values   the operand expressions; must have at least two elements
	 */
	public NAryExpression(Class<T> type, String operator, Expression<?>... values) {
		super(type, validateExpressions(values));
		this.operator = operator;
	}

	@Override
	protected boolean computePossiblyNegative() {
		for (Expression<?> child : getChildren()) {
			if (child.isPossiblyNegative()) return true;
		}

		return false;
	}

	@Override
	public boolean isValue(IndexValues values) {
		for (Expression<?> child : getChildren()) {
			if (!child.isValue(values)) return false;
		}

		return true;
	}

	@Override
	public String getExpression(LanguageOperations lang) {
		return getChildren().stream()
				.map(expression -> expression.getWrappedExpression(lang))
				.collect(Collectors.joining(" " + operator + " "));
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		return new NAryExpression<>(getType(), operator, children);
	}

	@Override
	protected boolean compareAttributes(Expression<?> other) {
		return operator.equals(((NAryExpression<?>) other).getOperator());
	}

	/**
	 * Returns the infix operator that joins the operands of this expression.
	 *
	 * @return the operator string, such as {@code "+"} or {@code "&"}
	 */
	public String getOperator() {
		return operator;
	}

	/**
	 * Determines the numeric result type of an arithmetic n-ary operation combining the
	 * given operands, which is also the type of a {@link Conditional} selecting between
	 * them. Returns {@code Double.class} if any operand is floating-point,
	 * {@code Long.class} if any operand is a non-{@code Integer} integral type, otherwise
	 * {@code Integer.class}.
	 *
	 * @param operands the operand expressions
	 * @return the promoted numeric type
	 * @throws UnsupportedOperationException if any operand's type is not a {@link Number} subtype
	 */
	protected static Class<? extends Number> promotedType(List<? extends Expression<?>> operands) {
		boolean ln = false;

		for (Expression<?> e : operands) {
			if (!Number.class.isAssignableFrom(e.getType())) {
				throw new UnsupportedOperationException();
			} else if (e.isFP()) {
				return Double.class;
			} else if (!Objects.equals(e.getType(), Integer.class)) {
				ln = true;
			}
		}

		return ln ? Long.class : Integer.class;
	}

	/**
	 * Returns whether every operand of this expression has the same type as the expression
	 * itself, so that combining any subset of them first leaves the arithmetic unchanged.
	 *
	 * @return {@code true} if all operands share the type of this expression
	 */
	protected boolean hasUniformOperandType() {
		for (Expression<?> operand : getChildren()) {
			if (!Objects.equals(operand.getType(), getType())) return false;
		}

		return true;
	}

	/**
	 * Returns the given operands with every operand that is itself an expression of
	 * {@code kind} replaced, in place, by that operand's own operands, so that an associative
	 * operation applied to the result of the same operation becomes one expression rather
	 * than a nested pair: {@code (a * b) * c} is the single product {@code a * b * c}.
	 *
	 * <p>Only an operand whose class is exactly {@code kind} is merged; a subclass represents
	 * something more specific than the bare operation and is kept whole. An operand is also
	 * kept whole when merging it would change the arithmetic its own operands are combined
	 * in (see {@link #sharesArithmeticWith(List)}).</p>
	 *
	 * <p>This is for associative operations only. The caller is the factory of {@code kind}
	 * and is responsible for {@code kind} being one.</p>
	 *
	 * @param kind     the exact class of nested expression to merge
	 * @param operands the operands of the expression being created
	 * @return the merged operands, or {@code operands} itself when there was nothing to merge
	 */
	protected static List<Expression<?>> mergeOperands(Class<? extends NAryExpression> kind,
													   List<Expression<?>> operands) {
		if (operands.stream().noneMatch(e -> e.getClass() == kind)) return operands;

		List<Expression<?>> merged = new ArrayList<>();
		boolean altered = false;

		for (Expression<?> operand : operands) {
			if (operand.getClass() == kind && kind.cast(operand).sharesArithmeticWith(operands)) {
				merged.addAll(operand.getChildren());
				altered = true;
			} else {
				merged.add(operand);
			}
		}

		return altered ? merged : operands;
	}

	/**
	 * Returns the expression {@code factory} creates from the given operands after the nested
	 * expressions of {@code kind} among them are merged (see {@link #mergeOperands(Class, List)}),
	 * or {@code null} when there is nothing to merge or the merged expression would be wider.
	 *
	 * <p>Merging lets constants from separate levels fold into one, and a folded integer
	 * constant that no longer fits in an {@code int} is a {@code long}. Without the merge every
	 * level is evaluated, and wraps on overflow, in {@code int} arithmetic; with it the whole
	 * expression would become {@code long} and stop wrapping, which is a different value. Such
	 * a merge is therefore refused, and the caller creates the expression from the operands as
	 * they were given. Within one width, integer arithmetic wraps modulo the same power of two
	 * at every level, so a merge that keeps the width keeps the value.</p>
	 *
	 * @param kind     the exact class of nested expression to merge
	 * @param operands the operands of the expression being created
	 * @param factory  the factory of {@code kind}, applied to the merged operands
	 * @return the merged expression, or {@code null} if the operands should not be merged
	 */
	protected static Expression<?> createMerged(Class<? extends NAryExpression> kind,
												List<Expression<?>> operands,
												Function<Expression<?>[], Expression<?>> factory) {
		List<Expression<?>> merged = mergeOperands(kind, operands);
		if (merged == operands) return null;

		Expression<?> result = factory.apply(merged.toArray(new Expression[0]));
		boolean widened = Objects.equals(result.getType(), Long.class) &&
				operands.stream().noneMatch(e -> Objects.equals(e.getType(), Long.class));
		return widened ? null : result;
	}

	/**
	 * Returns whether the operands of this expression would be combined in the same arithmetic
	 * if they were operands of an expression over {@code operands} directly.
	 *
	 * <p>A nested integer expression is evaluated in integer arithmetic, wrapping on overflow
	 * at its own width, before its result is widened to join a floating-point or wider
	 * integer sibling. Merged, its operands could be combined with that sibling first and
	 * would not wrap, so such an expression is not merged. A floating-point expression
	 * always shares the arithmetic of the expression that contains it.</p>
	 *
	 * @param operands every operand of the containing expression, including this one
	 * @return {@code true} if merging this expression leaves the arithmetic unchanged
	 */
	protected boolean sharesArithmeticWith(List<Expression<?>> operands) {
		if (isFP()) return true;

		for (Expression<?> operand : operands) {
			if (operand.isFP()) return false;
			if (!Objects.equals(operand.getType(), getType())) return false;
		}

		return true;
	}

	/**
	 * Returns the given operands of a commutative operation in their canonical order, the order
	 * {@link #operandOrder()} defines, so that an operation over the same operands is always
	 * created with the same operand order whatever order they were written in (apart from
	 * operands the order cannot tell apart, which keep their written order).
	 *
	 * <p>Integer arithmetic gives the same value in any order, so the order of its operands is
	 * free to choose. Without a canonical order, two computations that build the same integer
	 * expression from operands written in a different order produce different trees, which the
	 * expression cache does not share and which render as different kernel source. With it they
	 * produce one tree and identical code. Floating-point operations do not use this order: their
	 * partial results are rounded, so they keep the order their operands were written in (see
	 * {@link #combinationOrder(List, boolean)}).</p>
	 *
	 * @param operands the operands of the expression being created
	 * @param <E>      the type of the operands
	 * @return a new list holding the operands in canonical order
	 */
	protected static <E extends Expression<?>> List<E> orderOperands(List<E> operands) {
		List<E> ordered = new ArrayList<>(operands);
		ordered.sort(operandOrder());
		return ordered;
	}

	/**
	 * Returns the operands of a commutative operation in the order the expression combines them.
	 *
	 * <p>Integer arithmetic gives the same value in any order, so integer operands are put in
	 * the {@link #operandOrder() canonical operand order}, which gives expressions over the same
	 * operands one form. Floating-point arithmetic does not: every partial result is rounded,
	 * so a different order can be a different value. The canonical order depends on the depth
	 * of an operand, which depends on how it is indexed, so the same value inlined twice through
	 * differently shaped index expressions (an element of a fused product read once directly and
	 * once through a {@code repeat}, for example) would be sorted differently and could compare
	 * unequal to itself. Floating-point operands therefore keep the order they were written in.</p>
	 *
	 * @param operands the operands of the expression
	 * @param fp       whether the expression is computed in floating-point arithmetic
	 * @param <E>      the type of the operands
	 * @return the operands in the order the expression combines them
	 */
	protected static <E extends Expression<?>> List<E> combinationOrder(List<E> operands, boolean fp) {
		if (fp) return operands;
		return orderOperands(operands);
	}

	/**
	 * Returns the canonical order of the operands of a commutative operation: deeper operands
	 * first, as in {@link Expression#depthOrder()}, then larger operands, then any operand before
	 * a {@link Constant} (so a folded constant stays last), then by
	 * {@link Expression#compareShape(Expression) shape}, then by the
	 * {@link Expression#compareConstants(Expression) values of their constants}. Operands that
	 * tie on all of these keep the order they were written in, since the sort is stable.
	 *
	 * <p>Nothing in the order reads a generated name or the code an operand renders to. The
	 * code generator numbers the names it creates from global counters ({@code _v12Offset},
	 * {@code ci_3}), and the shape of a reference only reads its name
	 * {@link io.almostrealism.uml.Named#nameShapeHash() without the digits}. An order that read
	 * the numbers would put {@code global_id + _v12Offset} one way and
	 * {@code global_id + _v40Offset} the other, so the same computation would generate
	 * different source each time it is compiled. References whose names differ only in their
	 * numbers therefore tie, and keep their written order.</p>
	 *
	 * <p>Shape is compared before any constant value so that the place of an operand does not
	 * depend on the constants inside it. The terms of a sum over a progression, such as
	 * {@code in[(k + 5) * 3 + (j % 7) * 5]}, {@code in[(k + 6) * 3 + (j % 7) * 5]}, ..., then
	 * order their index operands the same way in every term, and
	 * {@link RepeatingTerms} can see that they repeat.</p>
	 *
	 * <p>Depth and size are cached, and the shape comparison stops at the first node that
	 * differs, so only operands of one shape are walked in full, once for their shape and once
	 * for their constants. That is the cost of reading each operand, which building it already
	 * paid: sorting 4096 terms of thirteen nodes each and of one shape takes less time than
	 * constructing them.</p>
	 *
	 * @return the comparator defining the canonical operand order
	 */
	public static Comparator<Expression<?>> operandOrder() {
		return Comparator.<Expression<?>>comparingInt(Expression::treeDepth).reversed()
				.thenComparing(Comparator.<Expression<?>>comparingInt(Expression::countNodes).reversed())
				.thenComparing(e -> e instanceof Constant)
				.thenComparing(Expression::compareShape)
				.thenComparing(Expression::compareConstants);
	}

	/**
	 * Validates that the given operand array is non-null and contains at least two elements.
	 *
	 * @param values the array of operand expressions to validate
	 * @return the same array after validation
	 * @throws NullPointerException if {@code values} is null
	 * @throws IllegalArgumentException if fewer than two operands are provided
	 */
	private static Expression<?>[] validateExpressions(Expression<?>[] values) {
		Objects.requireNonNull(values);

		if (values.length < 2) {
			throw new IllegalArgumentException("NAryExpression must have at least 2 values");
		}

		for (int i = 0; i < values.length; i++) {
			Objects.requireNonNull(values[i]);
		}

		return values;
	}
}
