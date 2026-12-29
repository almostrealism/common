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

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * An {@link Evaluable} that computes its result with other objects, its components: it may
 * combine several {@link Evaluable}s, choose between them, run an operation before evaluating
 * one, or only stand in front of a single one.
 *
 * <p>A lambda is enough to express such an evaluation, but it hides the objects the evaluation
 * uses, and whoever holds the result usually has no other reference to them. This keeps them, so
 * that what applies to an evaluable as a whole reaches each of its parts: it memoizes nothing
 * itself, and {@link #releaseMemoized() releasing} it releases every component that is
 * {@link Memoizing}.</p>
 *
 * <pre>{@code
 * Evaluable<Double> sum = new CompositeEvaluable<>(
 *         args -> left.evaluate(args) + right.evaluate(args), left, right);
 * }</pre>
 *
 * <p>Only {@link #evaluate(Object...)} is defined by the function. An evaluable that also
 * provides destinations for its results extends this and overrides
 * {@link #createDestination(int)} or {@link #into(Object)}.</p>
 *
 * @param <T> the type of the result
 *
 * @see Evaluable
 * @see Memoizing
 *
 * @author Michael Murray
 */
public class CompositeEvaluable<T> implements Evaluable<T>, Memoizing {
	/** Computes the result from the arguments of an evaluation. */
	private final Function<Object[], ? extends T> evaluation;

	/** The objects {@link #evaluation} computes the result with. */
	private final List<Object> components;

	/**
	 * Creates an evaluable from the function that computes its result and the objects that
	 * function uses.
	 *
	 * @param evaluation computes the result from the arguments of an evaluation
	 * @param components the objects {@code evaluation} uses, of any type; a {@code null}
	 *                   component is ignored
	 */
	public CompositeEvaluable(Function<Object[], ? extends T> evaluation, Object... components) {
		this.evaluation = evaluation;
		this.components = Arrays.asList(components.clone());
	}

	@Override
	public T evaluate(Object... args) { return evaluation.apply(args); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Applies to every component.</p>
	 */
	@Override
	public void releaseMemoized() { Memoizing.releaseMemoized(components); }
}
