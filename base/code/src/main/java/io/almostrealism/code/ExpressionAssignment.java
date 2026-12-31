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
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.Variable;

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
	 * Returns the position of the element of {@code array} this assignment writes: the position its
	 * {@link #getDestination() destination} names, when that is an element of {@code array}. A
	 * destination that names no element of it has no position, even if it refers to the array.
	 *
	 * @param array the array in question
	 * @return a list of the one position written, or an empty list
	 */
	public List<Expression<?>> getAssignedPositions(ArrayVariable<?> array) {
		return getDestination() instanceof InstanceReference<?, ?> element && element.getReferent().hasSameRoot(array) ?
				element.getChildren() : List.of();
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
