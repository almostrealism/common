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

package io.almostrealism.relation;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.uml.Multiple;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.IntFunction;

/**
 * An {@link Evaluable} whose evaluation is carried out by another evaluable (typically a lambda)
 * using a set of <em>components</em> it holds: the evaluables, operations or functions the
 * evaluation combines, wraps or selects between. Nothing other than this evaluable refers to
 * those components, so it is {@link Memoizing} on their behalf: releasing it releases what the
 * evaluation and every component have memoized, and leaves all of them usable.
 *
 * <p>This is the one place where an evaluable built from other evaluables forwards the release,
 * so that a wrapper never silently drops it. It is not a way to compute on the host: a result
 * that a composition of producers can express is computed by that composition, compiled as one
 * graph. It serves an evaluable that is a host function by definition, such as that of a
 * {@link DynamicProducer}, or that adapts or selects between evaluables, such as one that
 * supplies the evaluation of one evaluable as the argument of another. Such an evaluable names
 * what it uses as components instead of declaring its own wrapper, as {@link DynamicProducer}
 * does for the host function it applies:</p>
 * <pre>{@code
 * Function<Object[], T> function = getFunction();
 * return new CompositeEvaluable<>(function::apply, function);
 * }</pre>
 *
 * <p>Destinations are created by an optional destination factory and otherwise by the
 * evaluation itself.</p>
 *
 * @param <T> the type of the result
 * @see Memoizing
 */
public class CompositeEvaluable<T> implements Evaluable<T>, Memoizing {
	/** Computes the result of each evaluation. */
	private final Evaluable<T> evaluation;

	/** Creates destinations, or {@code null} to delegate to {@link #evaluation}. */
	private final IntFunction<? extends Multiple<T>> destinations;

	/** The objects the evaluation uses, released with it; {@code null} elements are ignored. */
	private final List<Object> components;

	/**
	 * Creates an evaluable that evaluates with {@code evaluation} and releases it and the given
	 * components.
	 *
	 * @param evaluation computes the result of each evaluation
	 * @param components the objects the evaluation uses, any of which may be {@code null}
	 */
	public CompositeEvaluable(Evaluable<T> evaluation, Object... components) {
		this(evaluation, null, Arrays.asList(components));
	}

	/**
	 * Creates an evaluable that evaluates with {@code evaluation} and releases it and the given
	 * components.
	 *
	 * @param evaluation computes the result of each evaluation
	 * @param components the objects the evaluation uses, any of which may be {@code null}
	 */
	public CompositeEvaluable(Evaluable<T> evaluation, Collection<?> components) {
		this(evaluation, null, components);
	}

	/**
	 * Creates an evaluable that evaluates with {@code evaluation}, creates destinations with
	 * {@code destinations}, and releases the evaluation and the given components.
	 *
	 * @param evaluation   computes the result of each evaluation
	 * @param destinations creates a destination of a given size, or {@code null} to let the
	 *                     evaluation create it
	 * @param components   the objects the evaluation uses, any of which may be {@code null}
	 */
	public CompositeEvaluable(Evaluable<T> evaluation, IntFunction<? extends Multiple<T>> destinations,
							  Collection<?> components) {
		this.evaluation = evaluation;
		this.destinations = destinations;
		this.components = Collections.unmodifiableList(new ArrayList<>(components));
	}

	/**
	 * Returns the evaluable that computes the result of each evaluation, for a subclass that
	 * evaluates it in another way (for example into a given destination).
	 *
	 * @return the evaluation
	 */
	protected Evaluable<T> getEvaluation() { return evaluation; }

	/** {@inheritDoc} Uses the destination factory, or the evaluation when there is none. */
	@Override
	public Multiple<T> createDestination(int size) {
		return destinations == null ? evaluation.createDestination(size) : destinations.apply(size);
	}

	/** {@inheritDoc} Delegates to the evaluation. */
	@Override
	public T evaluate(Object... args) {
		return evaluation.evaluate(args);
	}

	/**
	 * Releases what the evaluation and every component have memoized. Each is attempted even
	 * when an earlier one fails, as by {@link Memoizing#releaseMemoized(Iterable)}.
	 */
	@Override
	public void releaseMemoized() {
		List<Object> all = new ArrayList<>(components.size() + 1);
		all.add(evaluation);
		all.addAll(components);
		Memoizing.releaseMemoized(all);
	}
}
