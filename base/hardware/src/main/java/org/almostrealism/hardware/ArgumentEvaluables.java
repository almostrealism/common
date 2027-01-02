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

package org.almostrealism.hardware;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.FixedEvaluable;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.hardware.arguments.ProcessArgumentEvaluator;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.mem.MemoryDataDestination;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The {@link Evaluable}s of the arguments of one operation, obtained from a
 * {@link ProcessArgumentEvaluator}.
 *
 * <p>The evaluable of an argument depends on neither the output nor the arguments of an
 * invocation, so all of them can be resolved ahead of time by {@link #prepare()}; {@link #get(int)}
 * then returns the resolved one for every invocation. Without that, or after a {@link #reset()}
 * or a change of evaluator, {@link #get(int)} asks the evaluator each time. An argument that
 * refers to an argument of the invocation is bound to it directly and is never resolved ahead of
 * time.</p>
 *
 * <p>This resolves evaluables only. The values they produce, and the snapshot of an invocation
 * that binds them, belong to {@link ProcessDetailsFactory}.</p>
 *
 * @param <T> the type of the array elements of the arguments
 * @see ProcessDetailsFactory
 * @see PreparedArguments
 */
class ArgumentEvaluables<T> {
	/** The arguments of the operation, in order; an element may be {@code null}. */
	private final List<ArrayVariable<? extends T>> arguments;

	/** Obtains the {@link Evaluable} of an argument. */
	private ProcessArgumentEvaluator evaluator;

	/**
	 * The evaluables of the arguments that are not bound to an invocation, indexed like
	 * {@link #arguments}, once {@link #prepare()} has resolved them; {@code null} before that,
	 * or after the evaluator changed or this was {@link #reset()}.
	 */
	private volatile Evaluable[] resolved;

	/**
	 * Creates the evaluables of the given arguments, each obtained from the argument's own
	 * producer until another evaluator is {@link #setEvaluator set}. Nothing is resolved yet.
	 *
	 * @param arguments the arguments of the operation, in order
	 */
	ArgumentEvaluables(List<ArrayVariable<? extends T>> arguments) {
		this.arguments = arguments;
		this.evaluator = new ProcessArgumentEvaluator() {
			@Override
			public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
				return argument.getProducer().get();
			}
		};
	}

	/**
	 * Returns the evaluator that evaluables are obtained from.
	 *
	 * @return the evaluator
	 */
	ProcessArgumentEvaluator getEvaluator() { return evaluator; }

	/**
	 * Sets the evaluator that evaluables are obtained from, and discards those that were
	 * resolved with the previous one.
	 *
	 * @param evaluator the evaluator
	 */
	void setEvaluator(ProcessArgumentEvaluator evaluator) {
		reset();
		this.evaluator = evaluator;
	}

	/**
	 * Resolves, once, the evaluable of every argument that does not refer to an argument of an
	 * invocation, and compiles the kernels of those that are computations.
	 */
	void prepare() {
		if (resolved == null) resolve();
	}

	/** Resolves the evaluables for {@link #prepare()}, unless another thread did. */
	private synchronized void resolve() {
		if (resolved != null) return;

		Evaluable[] evaluables = new Evaluable[arguments.size()];
		for (int i = 0; i < arguments.size(); i++) {
			ArrayVariable<? extends T> argument = arguments.get(i);
			if (argument == null || argument.getProducerArgumentReference() != null) continue;

			evaluables[i] = evaluator.getEvaluable(argument);

			// The kernel of a computation is created on first use otherwise, at every level
			// of wrapping
			Evaluable kernel = evaluables[i];
			while (kernel instanceof HardwareEvaluable<?>) {
				kernel = ((HardwareEvaluable<?>) kernel).getKernel().getValue();
			}
		}

		resolved = evaluables;
	}

	/** Discards the resolved evaluables, so that each is obtained from the evaluator again. */
	void reset() { resolved = null; }

	/**
	 * Returns the {@link Evaluable} of an argument: the one {@link #prepare()} resolved, when it
	 * has, otherwise a new one from the evaluator.
	 *
	 * @param index the index of the argument
	 * @return the argument's evaluable
	 */
	Evaluable get(int index) {
		Evaluable[] evaluables = resolved;
		Evaluable evaluable = evaluables == null ? null : evaluables[index];
		return evaluable != null ? evaluable : evaluator.getEvaluable(arguments.get(index));
	}

	/**
	 * Asks every evaluable of these arguments that is {@link Memoizing} to
	 * {@link Memoizing#releaseMemoized() release} what it memoized while producing a value: the
	 * ones {@link #prepare()} resolved, and the ones a snapshot obtained from {@link #get(int)}.
	 * The two overlap without either containing the other. A snapshot can outlast a resolution,
	 * and a preparation that fails partway publishes no snapshot although the resolved evaluables
	 * it had already evaluated memoized constant arguments of their own. Each evaluable is asked
	 * once, and every one is asked even when releasing an earlier one fails, as by
	 * {@link Memoizing#releaseMemoized(Iterable)}.
	 *
	 * @param bound the evaluables the current snapshot holds
	 */
	void releaseMemoized(Collection<Evaluable> bound) {
		Set<Evaluable> all = Collections.newSetFromMap(new IdentityHashMap<>());
		all.addAll(bound);

		Evaluable[] evaluables = resolved;
		if (evaluables != null) Stream.of(evaluables).filter(Objects::nonNull).forEach(all::add);

		Memoizing.releaseMemoized(all);
	}

	/**
	 * Returns whether any argument is computed for each invocation rather than bound to memory
	 * that already exists; see {@link ProcessDetailsFactory#hasComputedArguments()}.
	 *
	 * @return true if at least one argument is computed for each invocation
	 */
	boolean hasComputed() {
		for (int i = 0; i < arguments.size(); i++) {
			ArrayVariable<? extends T> argument = arguments.get(i);
			if (argument == null || argument.getProducerArgumentReference() != null) continue;

			Evaluable evaluable = get(i);
			if (evaluable == null || evaluable instanceof FixedEvaluable
					|| evaluable instanceof MemoryDataDestination || evaluable.isConstant()) {
				continue;
			}

			return true;
		}

		return false;
	}
}
