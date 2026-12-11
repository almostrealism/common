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
import java.util.OptionalDouble;
import java.util.function.DoublePredicate;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;

/**
 * A single-operand mathematical function expression, rendered as a library call of the
 * form {@code name(operand)} — for example {@code sin(x)}, {@code exp(x)}, or {@code log(x)}.
 *
 * <p>This base captures the structure shared by every such function: the rendering shape,
 * single-operand {@link #evaluate(Number...) evaluation} delegating to a {@link Math} call,
 * and the {@code recreate} contract. Concrete functions supply only what distinguishes
 * them — the function name, the backing {@link Math} operation, and how a node of their
 * own type is constructed — through {@link #getFunctionName()}, {@link #applyToDouble(double)}
 * and {@link #createNode(Expression)}. Behavior that genuinely varies between functions (the
 * compute cost, the upper bound, and the derivative) remains a per-function override of the
 * corresponding {@link Expression} method.</p>
 *
 * @see Sine
 * @see Cosine
 * @see ArcCosine
 * @see Tangent
 * @see Exp
 * @see Logarithm
 * @see Absolute
 */
public abstract class UnaryMathFunction extends Expression<Double> {
	/**
	 * Constructs a math-function expression over the given operand.
	 *
	 * @param input the operand the function is applied to
	 */
	protected UnaryMathFunction(Expression<Double> input) {
		super(Double.class, input);
	}

	/**
	 * Returns the name of the library function emitted by {@link #getExpression(LanguageOperations)},
	 * such as {@code "sin"} or {@code "log"}.
	 *
	 * @return the function name used in the rendered call
	 */
	protected abstract String getFunctionName();

	/**
	 * Applies the backing mathematical function to a single operand value, as used by
	 * {@link #evaluate(Number...)}.
	 *
	 * @param operand the operand value
	 * @return the function's value at {@code operand}
	 */
	protected abstract double applyToDouble(double operand);

	/**
	 * Builds a new node of this function's type around the given operand, as used by
	 * {@link #recreate(List)}.
	 *
	 * @param input the operand for the new node
	 * @return a new expression of this function's type
	 */
	protected abstract Expression<Double> createNode(Expression<?> input);

	@Override
	public String getExpression(LanguageOperations lang) {
		return getFunctionName() + "(" + getChildren().get(0).getExpression(lang) + ")";
	}

	@Override
	public Number evaluate(Number... children) {
		return applyToDouble(children[0].doubleValue());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The new node is {@link Expression#process() processed}, as the node built by
	 * {@link #of(DoubleUnaryOperator, Expression, Function)} is, so that a function
	 * recreated while a kernel is simplified is counted by the active expression cache.</p>
	 */
	@Override
	public Expression<Double> recreate(List<Expression<?>> children) {
		if (children.size() != 1) {
			throw new UnsupportedOperationException();
		}

		return createNode(children.get(0)).process();
	}

	/**
	 * Creates a math-function expression, folding a constant operand to a {@link DoubleConstant}.
	 *
	 * <p>When the operand has a known double value the result is the function applied to it as a
	 * constant and no node is built; otherwise {@code node} builds the expression. The operand is
	 * widened with {@link Expression#toDouble()} before being handed to {@code node} so the emitted
	 * call always has a floating-point argument — Metal's math overloads are FP-only and an integer
	 * operand triggers a compile ambiguity.</p>
	 *
	 * @param fold  the {@link Math} operation applied when the operand is a compile-time constant
	 * @param input the operand
	 * @param node  builds the function node from the widened operand when folding does not apply
	 * @return a {@link DoubleConstant} when the operand is constant, otherwise {@code node}'s result
	 */
	protected static Expression<Double> of(DoubleUnaryOperator fold, Expression<?> input,
										   Function<Expression<Double>, ? extends Expression<Double>> node) {
		return foldOrBuild(fold, v -> true, input, node);
	}

	/**
	 * Creates a math-function expression like
	 * {@link #of(DoubleUnaryOperator, Expression, Function)}, but folds a constant operand only
	 * when the function's value at it is finite.
	 *
	 * <p>A fold that would yield a non-finite value ({@code NaN} or an infinity) is skipped and
	 * {@code node} builds the expression instead, so the device emits a real function call. This
	 * matters because {@link DoubleConstant} rendering masks non-finite literals (an infinity
	 * becomes the largest finite value, a {@code NaN} becomes {@code 0.0}; see
	 * {@link io.almostrealism.code.NumberSystem#rawStringForDouble(double)}), so folding such a
	 * value would silently change the result the kernel computes. For a finite operand the
	 * retained call reproduces the IEEE-754 result; a non-finite operand is itself a masked
	 * {@link DoubleConstant}, so this guard cannot restore its value — it only ensures the fold
	 * introduces no masking of its own.</p>
	 *
	 * @param fold  the {@link Math} operation applied when the operand is a compile-time constant
	 * @param input the operand
	 * @param node  builds the function node from the widened operand when folding does not apply
	 * @return a {@link DoubleConstant} when the operand is constant and its folded value is finite,
	 *         otherwise {@code node}'s result
	 */
	protected static Expression<Double> ofFinite(DoubleUnaryOperator fold, Expression<?> input,
												 Function<Expression<Double>, ? extends Expression<Double>> node) {
		return foldOrBuild(fold, Double::isFinite, input, node);
	}

	/**
	 * Shared implementation behind {@link #of(DoubleUnaryOperator, Expression, Function)} and
	 * {@link #ofFinite(DoubleUnaryOperator, Expression, Function)}: folds a constant operand to a
	 * {@link DoubleConstant} when {@code accept} admits the folded value, and otherwise widens the
	 * operand and lets {@code node} build the expression.
	 *
	 * <p>{@link #of} passes an {@code accept} that admits every value, so it always folds a constant
	 * operand; {@link #ofFinite} passes {@link Double#isFinite} so a non-finite fold result is built
	 * as a node instead. The operand is widened with {@link Expression#toDouble()} before being handed
	 * to {@code node} so the emitted call always has a floating-point argument — Metal's math overloads
	 * are FP-only and an integer operand triggers a compile ambiguity.</p>
	 *
	 * <p>A built node is {@link Expression#process() processed}, as {@link Sum}, {@link Product}
	 * and {@link Exponent} nodes are, so the active {@link io.almostrealism.scope.ExpressionCache}
	 * counts every occurrence of it. A transcendental function is the costliest kind of node, and a
	 * kernel that evaluates the same one in many statements (one for each element an unrolled
	 * assignment writes, for example) can declare it once only if the cache has seen it that often;
	 * the statements around it differ, so their own occurrences cannot stand in for it.</p>
	 *
	 * @param fold   the {@link Math} operation applied when the operand is a compile-time constant
	 * @param accept decides which folded values are kept as a constant rather than built as a node
	 * @param input  the operand
	 * @param node   builds the function node from the widened operand when folding does not apply
	 * @return a {@link DoubleConstant} when the operand is constant and {@code accept} admits its folded
	 *         value, otherwise {@code node}'s result
	 */
	private static Expression<Double> foldOrBuild(DoubleUnaryOperator fold, DoublePredicate accept,
												  Expression<?> input,
												  Function<Expression<Double>, ? extends Expression<Double>> node) {
		OptionalDouble d = input.doubleValue();

		if (d.isPresent()) {
			double folded = fold.applyAsDouble(d.getAsDouble());
			if (accept.test(folded)) {
				return new DoubleConstant(folded);
			}
		}

		return node.apply(input.toDouble()).process();
	}
}
