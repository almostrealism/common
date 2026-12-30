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

import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.RepeatingTerms;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.KernelStructure;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.DefaultIndex;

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
 * statement of the same kind from the results, through {@link #create(Expression, Expression)}.
 * A write of a very wide sum, of whatever kind, simplifies into a {@link Scope} that accumulates
 * the sum ahead of the write ({@link #simplify(KernelStructureContext, int)}).</p>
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
 * @param <S> the concrete statement type, which {@link #replace(Expression, Expression)} returns
 *
 * @see ExpressionAssignment
 * @see AtomicAccumulation
 */
public abstract class WriteStatement<T, S extends WriteStatement<T, S>> implements Statement<KernelStructure<?>> {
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
	 * <p>It is the variable the destination {@link Expression#getDeclaredName() names}, whose
	 * whole value the write replaces. An element of an array names no variable, so a write to it
	 * replaces none.</p>
	 */
	@Override
	public void appendReplacedNames(Set<String> names) {
		String name = destination == null ? null : destination.getDeclaredName();
		if (name != null) names.add(name);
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
	 * <p>A write simplifies into a statement of the same kind whose destination and value are
	 * simplified, each reviewed by
	 * {@link ScopeSettings#reviewSimplification(Expression, Expression)}, unless its value then
	 * contains a floating-point sum of more than {@link ScopeSettings#maxSumTerms} terms that it
	 * always evaluates ({@link Expression#findWideSum(int)}). Such a write, of whatever kind,
	 * simplifies into a {@link Scope} that does the same thing, which {@link #accumulate(Expression)} describes. When
	 * the write is a declaration, it is made last in that scope, which runs where the declaration
	 * ran, ahead of the code that reads the variable it declares, and
	 * {@link Scope#collectDeclarations()} finds it there.</p>
	 */
	@Override
	public KernelStructure<?> simplify(KernelStructureContext context, int depth) {
		WriteStatement<T, S> simplified = create(
				ScopeSettings.reviewSimplification(destination, destination.simplify(context, depth + 1)),
				ScopeSettings.reviewSimplification(value, value.simplify(context, depth + 1)));

		Expression<?> sum = simplified.getValue().findWideSum(ScopeSettings.maxSumTerms).orElse(null);
		if (sum == null) return simplified;

		return simplified.accumulate(sum).simplify(context, depth + 1);
	}

	/**
	 * Returns a scope that does what this write does, with the given sum, which is part of its
	 * value, accumulated in a local variable that starts at zero.
	 *
	 * <p>When the {@link RepeatingTerms terms repeat}, a {@link Repeated loop} adds one group of them
	 * in each iteration, so that the generated code does not grow with the number of terms. The
	 * terms before and after the repetition, or all of them when there is none, are added by
	 * statements of at most {@link ScopeSettings#maxSumTerms} terms. Those left out of a repetition
	 * are limited to half of that many, so that they add no more than a bounded amount of code to
	 * the loop. The terms are added in the order the sum lists them, except that each {@link Sum}
	 * created on the way combines equal terms among its first few, as the sum itself did.</p>
	 *
	 * <p>The destination is written last, by a write of the same kind whose value has the sum
	 * replaced by the variable. A sum that reads its own destination therefore reads the value from
	 * before the write, and an atomic accumulation is still one indivisible update. If that value
	 * contains another wide sum, the final write simplifies into a scope of its own in turn. The
	 * write has a scope to itself, in which the total no longer changes, so that an expression of
	 * the total that the value uses several times can be declared once.</p>
	 *
	 * <p>Every name the scope introduces into the kernel is formed from one
	 * {@link OperationAdapter#functionName(Class) unique name}, the name of the scope, by appending
	 * a distinct suffix, as a computation names its variables from its function name.</p>
	 *
	 * @param sum the sum to accumulate
	 * @param <R> the return type of the scope
	 * @return the scope that does what this write does
	 */
	private <R> Scope<R> accumulate(Expression<?> sum) {
		String name = OperationAdapter.functionName(getClass());
		List<Expression<?>> terms = sum.getChildren();
		RepeatingTerms repeating = RepeatingTerms.of(terms, ScopeSettings.maxSumTerms / 2).orElse(null);
		StaticReference<?> total = new StaticReference<>((Class) sum.getType(), name + "_sum");

		Scope<R> scope = new Scope<>(name);
		scope.getStatements().add(new ExpressionAssignment(true, total, new DoubleConstant(0.0)));
		appendAdditions(total, repeating == null ? terms : repeating.getLeading(), scope);

		if (repeating != null) {
			DefaultIndex iteration = new DefaultIndex(name + "_i", repeating.getCount());
			Repeated<R> loop = new Repeated<>(name + "_loop",
					new OperationMetadata(name + "_loop", "Sum (Loop)"), iteration);
			Scope<R> body = new Scope<>(name + "_body");
			appendAdditions(total, repeating.getTerms(iteration), body);
			loop.add(body);
			scope.add(loop);

			Scope<R> trailing = new Scope<>(name + "_trailing");
			appendAdditions(total, repeating.getTrailing(), trailing);
			if (!trailing.getStatements().isEmpty()) scope.add(trailing);
		}

		Scope<R> store = new Scope<>(name + "_store");
		store.getStatements().add(create(destination, value.replace(sum, total)));
		scope.add(store);
		return scope;
	}

	/**
	 * Appends statements to a scope that add terms to a total, in order, none of them with a sum of
	 * more than {@link ScopeSettings#maxSumTerms} terms counting the total itself.
	 *
	 * @param total the variable the terms are added to
	 * @param terms the terms, possibly none
	 * @param scope the scope the statements are appended to
	 */
	private static void appendAdditions(StaticReference<?> total, List<Expression<?>> terms, Scope<?> scope) {
		int step = ScopeSettings.maxSumTerms - 1;

		for (int i = 0; i < terms.size(); i += step) {
			List<Expression<?>> operands = new ArrayList<>();
			operands.add(total);
			operands.addAll(terms.subList(i, Math.min(i + step, terms.size())));
			scope.getStatements().add(
					new ExpressionAssignment(total, Sum.of(operands.toArray(new Expression[0]))));
		}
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
