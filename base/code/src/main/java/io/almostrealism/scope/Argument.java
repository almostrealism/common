/*
 * Copyright 2021 Michael Murray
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

package io.almostrealism.scope;

import io.almostrealism.relation.Delegated;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Named;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Represents an argument to a {@link Scope}, wrapping a {@link Variable} with metadata
 * about how the argument is expected to be used during scope execution.
 *
 * <p>{@link Argument} is used during scope compilation to track which variables are
 * inputs to a computation and what operations will be performed on them. The
 * {@link Expectation} indicates whether the argument will be evaluated, altered,
 * or simply passed through.</p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * Variable<Double, ?> inputVar = new ArrayVariable<>(...);
 * Argument<Double> arg = new Argument<>(inputVar, Expectation.EVALUATE_AHEAD);
 * scope.getArguments().add(arg);
 * }</pre>
 *
 * @param <T> the type of value held by the underlying variable
 * @see Variable
 * @see Scope
 * @see Expectation
 */
public class Argument<T> implements Named, Delegated<Argument<T>> {
	/**
	 * Indicates how an argument is expected to be used during scope execution.
	 */
	public enum Expectation {
		/** The argument will be evaluated before scope execution. */
		EVALUATE_AHEAD,
		/** The argument will be evaluated during scope execution. */
		WILL_EVALUATE,
		/** The argument's value will be modified during scope execution. */
		WILL_ALTER,
		/** The argument will not be modified during scope execution. */
		NOT_ALTERED
	}

	/** The underlying variable being passed as an argument. */
	private final Variable<T, ?> variable;

	/** The expectation for how this argument will be used. */
	private final Expectation expect;

	/**
	 * Creates a new argument wrapping the specified variable with the given expectation.
	 *
	 * @param variable    the variable to wrap as an argument
	 * @param expectation how the argument is expected to be used
	 * @throws IllegalArgumentException if variable or expectation is null
	 */
	public Argument(Variable<T, ?> variable, Expectation expectation) {
		if (variable == null || expectation == null) throw new IllegalArgumentException();

		this.variable = variable;
		this.expect = expectation;
	}

	/**
	 * Returns the name of the underlying variable.
	 *
	 * @return the variable name
	 */
	@Override
	public String getName() { return getVariable().getName(); }

	/**
	 * Returns the sort hint from the underlying variable for ordering arguments.
	 *
	 * @return the sort hint value
	 */
	public int getSortHint() { return getVariable().getSortHint(); }

	/**
	 * Returns the underlying variable wrapped by this argument.
	 *
	 * @return the variable
	 */
	public Variable<T, ?> getVariable() { return variable; }

	/**
	 * Returns the expectation for how this argument will be used during scope execution.
	 *
	 * @return the usage expectation
	 */
	public Expectation getExpectation() { return expect; }

	/**
	 * Returns the producer supplier from the underlying variable, if any.
	 *
	 * @return the producer supplier, or null if the variable has no producer
	 */
	public Supplier<Evaluable<? extends T>> getProducer() { return getVariable().getProducer(); }

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof Argument)) return false;
		Argument<?> argument = (Argument<?>) o;
		return Objects.equals(variable, argument.variable) && expect == argument.expect;
	}

	@Override
	public int hashCode() {
		return Objects.hash(variable);
	}

	/**
	 * Returns a delegate argument based on the delegate of the underlying variable.
	 *
	 * <p>If the underlying variable has a delegate, returns a new Argument wrapping
	 * that delegate variable with {@link Expectation#EVALUATE_AHEAD}. Returns null
	 * if there is no delegate.</p>
	 *
	 * @return the delegate argument, or null if no delegate exists
	 */
	@Override
	public Argument<T> getDelegate() {
		Variable<T, ?> delegate = getVariable().getDelegate();
		return delegate == null ? null : new Argument<>(delegate, Expectation.EVALUATE_AHEAD);
	}

	/**
	 * Sorts a list of arguments by their sort hints, then by name.
	 * <p>Arguments without sort hints are placed at the end. Arguments with
	 * null or empty names are sorted before named arguments when hints are equal.</p>
	 *
	 * <p>Names are compared with {@link Named#compareNames(Named, Named)}, which reads their
	 * numbers as numbers, so arguments named from one counter keep the order they were named
	 * in, whatever the counter had reached. Comparing them as text would put {@code _v100}
	 * before {@code _v99}, and the argument order of a program would depend on how many names
	 * had been generated before it.</p>
	 *
	 * @param <T>       the type of argument
	 * @param arguments the list of arguments to sort (modified in place)
	 * @return true if the list was sorted, false if the list was null
	 */
	public static <T extends Argument<?>> boolean sort(List<T> arguments) {
		if (arguments != null) {
			Comparator<T> c = Comparator.comparing(v -> Optional.ofNullable(v)
					.map(Argument::getSortHint).orElse(Integer.MAX_VALUE));
			arguments.sort(c.thenComparing(Named::compareNames));
			return true;
		}

		return false;
	}

	/**
	 * Removes duplicate arguments from a list, preferring arguments with {@code WILL_EVALUATE} expectation.
	 * <p>When duplicates are found (by name), the argument with {@code WILL_EVALUATE} expectation
	 * is preferred if present; otherwise, the first argument is kept.</p>
	 *
	 * @param <T>  the type of value held by the arguments
	 * @param args the list of arguments potentially containing duplicates
	 * @return a new list with duplicates removed
	 */
	public static <T> List<Argument<? extends T>> removeDuplicates(List<Argument<? extends T>> args) {
		return Named.removeDuplicates(args, (a, b) -> {
			if (a.getExpectation() == Expectation.WILL_EVALUATE) {
				return a;
			} else if (b.getExpectation() == Expectation.WILL_EVALUATE) {
				return b;
			}

			return a;
		});
	}

	/**
	 * Returns the arguments that code depending on {@code vars} requires: an argument for each of
	 * the variables, which the code {@link Expectation#WILL_EVALUATE evaluates}, each followed by
	 * an argument for every variable it depends on, recursively, which must be
	 * {@link Expectation#EVALUATE_AHEAD evaluated ahead} of the code. Each variable
	 * {@link Variable#appendArguments(Expectation, List) contributes} its own arguments. Null
	 * variables are skipped, and an argument already present is not added again.
	 *
	 * @param vars the variables the code depends on directly
	 * @return the arguments for the variables and everything they depend on
	 */
	public static List<Argument<?>> dependencies(Collection<Variable<?, ?>> vars) {
		List<Argument<?>> args = new ArrayList<>();

		for (Variable<?, ?> var : vars) {
			if (var != null) var.appendArguments(Expectation.WILL_EVALUATE, args);
		}

		return args;
	}
}
