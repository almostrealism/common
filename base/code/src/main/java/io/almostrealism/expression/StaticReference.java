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

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.Variable;

import io.almostrealism.uml.Named;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * An expression that renders as a pre-formed code string or variable reference.
 *
 * <p>Holds a raw expression string that is emitted verbatim by the code generator.
 * Optionally tracks a {@link Variable} referent so that variable dependencies are
 * correctly reported during scope building.</p>
 *
 * @param <T> the type of the referenced value
 */
public class StaticReference<T> extends Expression<T> implements Named {
	/** The raw code string emitted for this reference. */
	private String expression;

	/**
	 * The variable this reference points to, or {@code null} if it is a free-form
	 * code string rather than a scoped variable reference.
	 */
	private Variable referent;

	/**
	 * Constructs a static reference that renders as the given expression string.
	 *
	 * @param type       the type of the referenced value
	 * @param expression the raw code string to emit
	 */
	public StaticReference(Class<T> type, String expression) {
		super(type);
		this.expression = expression;
		init();
	}

	/**
	 * Constructs a static reference that renders as the given expression string and
	 * tracks the given variable as a dependency.
	 *
	 * @param type       the type of the referenced value
	 * @param expression the raw code string to emit
	 * @param referent   the variable this reference depends on
	 */
	public StaticReference(Class<T> type, String expression, Variable referent) {
		super(type);
		this.expression = expression;
		this.referent = referent;
		init();
	}

	@Override
	public String getName() { return expression; }

	protected Variable getReferent() { return referent; }

	@Override
	public boolean containsReference(Set<String> names) {
		return (getName() != null && names.contains(getName())) || super.containsReference(names);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A static reference refers to its own name, in addition to the names of its
	 * referent and indices.</p>
	 */
	@Override
	public void appendReferencedNames(Set<String> names) {
		if (getName() != null) names.add(getName());
		super.appendReferencedNames(names);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An assignment to a static reference changes the value it names, in addition to any
	 * variable it depends on.</p>
	 */
	@Override
	public void appendAssignedNames(Set<String> names) {
		if (getName() != null) names.add(getName());
		super.appendAssignedNames(names);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A static reference names the value it refers to, so a declaration of it declares that
	 * name.</p>
	 */
	@Override
	public String getDeclaredName() { return getName(); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>A static reference names no element, so when it refers to {@code array} at all it may
	 * read any element of it: it reads the range when its referent
	 * {@link Variable#hasSameRoot(Variable) shares a root} with {@code array}, or when its code
	 * mentions the name of {@code array}, since the code is emitted verbatim and cannot be
	 * inspected any further. A reference with neither reads nothing of {@code array}.</p>
	 */
	@Override
	public void appendReadPositions(ReadPositions reads) {
		if (reads.isOf(referent) || reads.isNamedIn(expression)) {
			reads.addEverything();
			return;
		}

		super.appendReadPositions(reads);
	}

	@Override
	public Expression<T> withValue(String name, Number value) {
		if (!Objects.equals(name, expression)) return this;

		if (value instanceof Integer) {
			return (Expression) new IntegerConstant((Integer) value);
		} else if (value != null) {
			return (Expression) new DoubleConstant(value.doubleValue());
		} else {
			return null;
		}
	}

	@Override
	public String getExpression(LanguageOperations lang) { return expression; }

	@Override
	public String getWrappedExpression(LanguageOperations lang) { return getExpression(lang); }

	@Override
	public List<Variable<?, ?>> getDependencies() {
		if (referent == null) return super.getDependencies();

		ArrayList<Variable<?, ?>> dependencies = new ArrayList<>();
		dependencies.add(referent);
		dependencies.addAll(super.getDependencies());
		return dependencies;
	}

	@Override
	public ExpressionAssignment<T> assign(Expression exp) {
		return new ExpressionAssignment<>(this, exp);
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		if (children.size() > 0) throw new UnsupportedOperationException();
		return this;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Two static references are equal when they apply the
	 * {@link #isSameOperation(Expression) same operation}, which includes having the same
	 * result type, and render the same code.</p>
	 */
	@Override
	public boolean compare(Expression expression) {
		if (!isSameOperation(expression)) return false;

		if (((StaticReference) expression).expression == null || this.expression == null) {
			return Objects.equals(expression.getExpression(lang), getExpression(lang));
		}

		return Objects.equals(((StaticReference) expression).expression, this.expression);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>References to different names, such as two indices, are different shapes, so the order
	 * of {@code (k + c) * 3} against {@code (j + 5) * 3} does not depend on {@code c}. The name
	 * cannot be part of the {@link #nodeHash() node hash}, which runs before a subclass has
	 * assigned it, but it is in place whenever the shape is compared. Only the
	 * {@link #nameShapeHash() shape of the name} is used, so the
	 * numbers the code generator puts into names do not decide the order.</p>
	 */
	@Override
	protected int shapeHash() {
		return 31 * nodeHash() + nameShapeHash();
	}

	@Override
	public String toString() {
		return expression;
	}
}
