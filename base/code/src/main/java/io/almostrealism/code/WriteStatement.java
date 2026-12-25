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

package io.almostrealism.code;

import io.almostrealism.expression.Expression;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.scope.Variable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A {@link Statement} that writes a value to a destination: the state and the behaviour that
 * every such statement shares, whatever the kind of write it performs.
 *
 * <p>The statement holds a {@link #getDestination() destination}, the expression that names the
 * memory written, and a {@link #getValue() value}, the expression whose result is written there.
 * Its dependencies are those of both; whatever it writes or changes it writes through its
 * destination; simplifying or rewriting it simplifies or rewrites both expressions and builds a
 * statement of the same kind from the results, through {@link #create(Expression, Expression)}.</p>
 *
 * <p>A subclass decides only what differs between kinds of write: how the statement is rendered,
 * which destinations it accepts, and what locating the destination reads
 * ({@link #appendDestinationReadPositions(ReadPositions)}). {@link ExpressionAssignment} replaces
 * the content of its destination; {@link AtomicAccumulation} adds to it as one indivisible update.
 * The two are deliberately not interchangeable: an analysis that applies to assignments only, such
 * as one that assumes a thread owns the element it writes, asks for an {@link ExpressionAssignment}
 * rather than for this type.</p>
 *
 * @param <T> the type of the written value
 * @param <S> the concrete statement type, which {@link #simplify(KernelStructureContext, int)} and
 *            {@link #replace(Expression, Expression)} return
 *
 * @see ExpressionAssignment
 * @see AtomicAccumulation
 */
public abstract class WriteStatement<T, S extends WriteStatement<T, S>> implements Statement<S> {
	/** The expression naming the memory that receives the value. */
	private final Expression<T> destination;

	/** The expression whose result is written to the destination. */
	private final Expression<T> value;

	/**
	 * Creates a statement writing {@code value} to {@code destination}. Each subclass validates the
	 * pair it accepts.
	 *
	 * @param destination the expression naming the memory written
	 * @param value       the expression whose result is written
	 */
	protected WriteStatement(Expression<T> destination, Expression<T> value) {
		this.destination = destination;
		this.value = value;
	}

	/**
	 * Returns the expression naming the memory that receives the value.
	 *
	 * @return the destination expression
	 */
	public Expression<T> getDestination() { return destination; }

	/**
	 * Returns the expression whose result is written to the destination.
	 *
	 * @return the value expression
	 */
	public Expression<T> getValue() { return value; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>The expressions of a write are its destination and its value.</p>
	 */
	@Override
	public boolean containsNonFiniteLiteral() {
		return (destination != null && destination.containsNonFiniteLiteral())
				|| (value != null && value.containsNonFiniteLiteral());
	}

	/**
	 * Returns a statement of the same kind as this one, writing {@code value} to
	 * {@code destination}, with every other property of this statement unchanged.
	 *
	 * @param destination the destination of the new statement
	 * @param value       the value of the new statement
	 * @return the new statement
	 */
	protected abstract S create(Expression<T> destination, Expression<T> value);

	/**
	 * Adds to {@code reads} what locating the {@link #getDestination() destination} reads, as
	 * part of {@link #appendReadPositions(ReadPositions)}; called only when there is a destination.
	 *
	 * @param reads the read positions to add to
	 */
	protected abstract void appendDestinationReadPositions(ReadPositions reads);

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns the union of the destination's and the value's dependencies.</p>
	 *
	 * @return a mutable list of all variable dependencies
	 */
	@Override
	public List<Variable<?, ?>> getDependencies() {
		List<Variable<?, ?>> deps = new ArrayList<>();
		if (destination != null) deps.addAll(destination.getDependencies());
		if (value != null) deps.addAll(value.getDependencies());
		return deps;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Whatever this statement writes, it writes through its destination, so the destination
	 * {@link Expression#containsAssignment(ArrayVariable, long, long) answers}.</p>
	 */
	@Override
	public boolean containsAssignment(ArrayVariable<?> array, long start, long end) {
		return destination != null && destination.containsAssignment(array, start, end);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Whatever this statement changes, it changes through its destination, so the
	 * destination {@link Expression#appendAssignedNames(Set) answers}.</p>
	 */
	@Override
	public void appendAssignedNames(Set<String> names) {
		if (destination != null) destination.appendAssignedNames(names);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A write adds its destination, when it has one, and then its value. This holds for every
	 * kind of write, so an atomic accumulation contributes its expressions exactly as an ordinary
	 * assignment does.</p>
	 */
	@Override
	public void appendExpressionRoots(List<Expression<?>> roots) {
		if (destination != null) roots.add(destination);
		roots.add(value);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The statement reads what its value reads, and then what its subclass says locating the
	 * destination reads ({@link #appendDestinationReadPositions(ReadPositions)}).</p>
	 */
	@Override
	public void appendReadPositions(ReadPositions reads) {
		if (value != null && reads.visit(value)) value.appendReadPositions(reads);
		if (destination != null) appendDestinationReadPositions(reads);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Simplifies the destination and the value, each reviewed by
	 * {@link ScopeSettings#reviewSimplification(Expression, Expression)}, and
	 * {@link #create(Expression, Expression) creates} a statement of the same kind from them.</p>
	 */
	@Override
	public S simplify(KernelStructureContext context, int depth) {
		return create(
				ScopeSettings.reviewSimplification(destination, destination.simplify(context, depth + 1)),
				ScopeSettings.reviewSimplification(value, value.simplify(context, depth + 1)));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Rewrites the destination and the value, and returns this statement itself when neither
	 * changes.</p>
	 */
	@Override
	public S replace(Expression target, Expression replacement) {
		Expression<T> newDestination = destination == null ? null : destination.replace(target, replacement);
		Expression<T> newValue = value.replace(target, replacement);

		if (newDestination == destination && newValue == value) return self();
		return create(newDestination, newValue);
	}

	/**
	 * Returns this statement as its concrete type.
	 *
	 * @return this statement
	 */
	protected abstract S self();
}
