/*
 * Copyright 2024 Michael Murray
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

package io.almostrealism.code;

import io.almostrealism.compute.PhysicalScope;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.RepeatingTerms;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.KernelStructure;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.DefaultIndex;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A statement that assigns an expression value to a destination expression.
 *
 * <p>An {@code ExpressionAssignment} represents either a simple assignment ({@code dest = expr})
 * or a declaration-plus-assignment ({@code type dest = expr}) in the generated code. It implements
 * {@link Statement} so it can be included directly in a {@link io.almostrealism.scope.Scope}.
 * The destination and the value it writes, and what follows from them alone, are handled by
 * {@link WriteStatement}, which it shares with {@link AtomicAccumulation}.</p>
 *
 * <p>The destination must be a reference expression (such as an {@link io.almostrealism.expression.InstanceReference}
 * or {@link io.almostrealism.expression.StaticReference}), and the expression must be non-null.</p>
 *
 * @param <T> the type of the assigned value
 *
 * @see Statement
 * @see WriteStatement
 * @see io.almostrealism.scope.Scope
 */
public class ExpressionAssignment<T> extends WriteStatement<T, ExpressionAssignment<T>> {
	/** Whether this assignment also declares the destination variable. */
	private final boolean declaration;

	/**
	 * Creates a simple assignment (without variable declaration).
	 *
	 * @param destination the destination expression
	 * @param expression the source expression (must not be {@code null})
	 * @throws IllegalArgumentException if {@code expression} is {@code null}
	 */
	public ExpressionAssignment(Expression<T> destination, Expression<T> expression) {
		this(false, destination, expression);
	}

	/**
	 * Creates an assignment, optionally also declaring the destination variable.
	 *
	 * @param declaration {@code true} to emit a declaration; {@code false} for a plain assignment
	 * @param destination the destination expression
	 * @param expression the source expression (must not be {@code null})
	 * @throws IllegalArgumentException if {@code expression} is {@code null}
	 */
	public ExpressionAssignment(boolean declaration, Expression<T> destination, Expression<T> expression) {
		super(destination, expression);

		if (expression == null) {
			throw new IllegalArgumentException();
		}

		this.declaration = declaration;
	}

	/**
	 * Returns whether this assignment also declares the destination variable.
	 *
	 * @return {@code true} if this is a declaration-assignment, {@code false} if plain assignment
	 */
	public boolean isDeclaration() { return declaration; }

	/**
	 * Returns the source expression whose value is assigned to the destination: the
	 * {@link #getValue() value} this statement writes.
	 *
	 * @return the source expression
	 */
	public Expression<T> getExpression() { return getValue(); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>An assignment declares such a variable when it is a {@link #isDeclaration() declaration}
	 * and its {@link #getExpression() expression} equals {@code e}.</p>
	 */
	@Override
	public boolean isDeclarationOf(Expression<?> e) {
		return declaration && getExpression().equals(e);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The value an assignment computes is its {@link #getExpression() expression}; its
	 * {@link #getDestination() destination} only says where that value is stored.</p>
	 */
	@Override
	public boolean computes(Expression<?> e) {
		return getExpression().contains(e);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Only the {@link #getExpression() expression} is rewritten; the
	 * {@link #getDestination() destination} is kept as it is.</p>
	 */
	@Override
	public ExpressionAssignment<T> replaceComputed(Expression<?> target, Expression<?> replacement) {
		if (!computes(target)) return this;
		return create(getDestination(), getExpression().replace(target, replacement));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An assignment simplifies into an assignment whose destination and value are simplified,
	 * unless its value then contains a floating-point sum of more than
	 * {@link ScopeSettings#maxSumTerms} terms ({@link Sum#findWide(Expression, int)}). Such an
	 * assignment simplifies into a {@link Scope} that does the same thing, which
	 * {@link #accumulate(Expression)} describes. This holds for a {@link #isDeclaration() declaration}
	 * as for any other assignment: the declaration is made last in that scope, which runs
	 * where the declaration ran, ahead of the code that reads the variable it declares, and
	 * {@link Scope#collectDeclarations()} finds it there.</p>
	 */
	@Override
	public KernelStructure<?> simplify(KernelStructureContext context, int depth) {
		ExpressionAssignment<T> simplified = simplifyOperands(context, depth);

		Expression<?> sum = Sum.findWide(simplified.getExpression(), ScopeSettings.maxSumTerms).orElse(null);
		if (sum == null) return simplified;

		return simplified.accumulate(sum).simplify(context, depth + 1);
	}

	/**
	 * Returns a scope that does what this assignment does, with the given sum, one of the terms of
	 * its value, accumulated in a local variable that starts at zero.
	 *
	 * <p>When the {@link RepeatingTerms terms repeat}, a {@link Repeated loop} adds one group of them
	 * in each iteration, so that the generated code does not grow with the number of terms. The
	 * terms before and after the repetition, or all of them when there is none, are added by
	 * statements of at most {@link ScopeSettings#maxSumTerms} terms. The terms are added in the
	 * order the sum lists them, except that each {@link Sum} created on the way combines equal terms
	 * among its first few, as the sum itself did.</p>
	 *
	 * <p>The destination is assigned last, from the value with the sum replaced by the variable, so
	 * a sum that reads its own destination reads the value from before the assignment. If that value
	 * contains another wide sum, the final assignment simplifies into a scope of its own in turn.</p>
	 *
	 * <p>Every name the scope introduces into the kernel is formed from one
	 * {@link OperationAdapter#functionName(Class) unique name}, the name of the scope, by appending
	 * a distinct suffix, as a computation names its variables from its function name.</p>
	 *
	 * @param sum the sum to accumulate
	 * @param <S> the return type of the scope
	 * @return the scope that does what this assignment does
	 */
	private <S> Scope<S> accumulate(Expression<?> sum) {
		String name = OperationAdapter.functionName(getClass());
		List<Expression<?>> terms = sum.getChildren();
		RepeatingTerms repeating = RepeatingTerms.of(terms, ScopeSettings.maxSumTerms / 2).orElse(null);
		StaticReference<?> total = new StaticReference<>((Class) sum.getType(), name + "_sum");

		Scope<S> scope = new Scope<>(name);
		scope.getStatements().add(new ExpressionAssignment(true, total, new DoubleConstant(0.0)));
		appendAdditions(name + "_leading", total, repeating == null ? terms : repeating.getLeading(), scope);

		if (repeating != null) {
			DefaultIndex iteration = new DefaultIndex(name + "_i", repeating.getCount());
			Repeated<S> loop = new Repeated<>(name + "_loop",
					new OperationMetadata(name + "_loop", "Sum (Loop)"), iteration);
			appendAdditions(name + "_body", total, repeating.getTerms(iteration), loop);
			scope.add(loop);
			appendAdditions(name + "_trailing", total, repeating.getTrailing(), scope);
		}

		Scope<S> store = new Scope<>(name + "_store");
		store.getStatements().add(replaceComputed(sum, total));
		scope.add(store);
		return scope;
	}

	/**
	 * Appends children to a scope that add terms to a total, in order, none of them with a sum of
	 * more than {@link ScopeSettings#maxSumTerms} terms counting the total itself.
	 *
	 * <p>Each child holds one statement, because the common sub-expressions of a scope are declared
	 * ahead of all of its statements ({@link io.almostrealism.scope.CommonSubexpressions}), so one that
	 * reads the total can be declared only where no statement of the same scope changes it first.</p>
	 *
	 * @param name  the prefix of the names of the children, itself unique within the kernel
	 * @param total the variable the terms are added to
	 * @param terms the terms, possibly none
	 * @param scope the scope the children are appended to
	 * @param <S>   the return type of the scope
	 */
	private static <S> void appendAdditions(String name, StaticReference<?> total,
											List<Expression<?>> terms, Scope<S> scope) {
		int step = ScopeSettings.maxSumTerms - 1;

		for (int i = 0; i < terms.size(); i += step) {
			List<Expression<?>> operands = new ArrayList<>();
			operands.add(total);
			operands.addAll(terms.subList(i, Math.min(i + step, terms.size())));

			Scope<S> addition = new Scope<>(name + "_" + (i / step));
			addition.getStatements().add(
					new ExpressionAssignment(total, Sum.of(operands.toArray(new Expression[0]))));
			scope.add(addition);
		}
	}

	/**
	 * Returns the physical scope of the destination variable, if any.
	 *
	 * @return the physical scope, or {@code null} if the destination has no physical scope
	 */
	public PhysicalScope getPhysicalScope() {
		if (getDestination() == null) return null;

		return getDestination().getDependencies()
				.stream().map(Variable::getPhysicalScope).filter(Objects::nonNull)
				.findFirst().orElse(null);
	}

	/**
	 * Returns the name this assignment declares, by which the expressions that follow it refer to
	 * the declared value. The destination {@link Expression#getDeclaredName() answers}, since it is
	 * the destination that a declaration names.
	 *
	 * @return the declared name, or {@code null} if this assignment is not a declaration or its
	 *         destination does not name a value
	 */
	public String getDeclaredName() {
		if (!declaration || getDestination() == null) return null;
		return getDestination().getDeclaredName();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The destination of an assignment is written, not read, when it is a
	 * {@link Expression#isVariableReference() variable reference}, so only what locating the
	 * element reads (its position) counts; a destination of any other kind cannot be told apart
	 * from an expression that is evaluated, so all of it counts.</p>
	 */
	@Override
	protected void appendDestinationReadPositions(ReadPositions reads) {
		Expression<T> destination = getDestination();

		if (!destination.isVariableReference()) {
			if (reads.visit(destination)) destination.appendReadPositions(reads);
			return;
		}

		for (Expression<?> child : destination.getChildren()) {
			if (reads.visit(child)) child.appendReadPositions(reads);
		}
	}

	@Override
	public String getStatement(LanguageOperations lang) {
		Expression<T> destination = getDestination();

		if (declaration) {
			return lang.declaration(destination.getType(), destination.getExpression(lang), getExpression().getExpression(lang));
		} else {
			return lang.assignment(destination.getExpression(lang), getExpression().getExpression(lang));
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The new assignment is a declaration exactly when this one is.</p>
	 */
	@Override
	protected ExpressionAssignment<T> create(Expression<T> destination, Expression<T> expression) {
		return new ExpressionAssignment<>(declaration, destination, expression);
	}

	@Override
	protected ExpressionAssignment<T> self() { return this; }

	/**
	 * Returns whether this assignment references {@code array} through an element other than
	 * the promoted ones. Each promoted element is replaced by its accumulator; if a reference
	 * to {@code array} survives in the destination or the expression, it addresses an element
	 * that is not being promoted.
	 *
	 * @param array        the array being considered for accumulator promotion
	 * @param elements     the promoted element references, replaced in order
	 * @param accumulators the accumulator that replaces each promoted element
	 * @return true if a reference to the array remains after substitution
	 */
	public boolean referencesArrayBeyond(Variable<?, ?> array, List<InstanceReference<?, ?>> elements,
										 List<StaticReference<?>> accumulators) {
		ExpressionAssignment<?> rewritten = this;
		for (int i = 0; i < elements.size(); i++) {
			rewritten = rewritten.replace(elements.get(i), accumulators.get(i));
		}

		Expression<?> dest = rewritten.getDestination();
		if (dest != null && dest.containsReference(array)) return true;
		return rewritten.getExpression().containsReference(array);
	}
}
