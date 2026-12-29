/*
 * Copyright 2020 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.almostrealism.code;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;

import java.util.stream.Stream;

/**
 * The {@link AdaptEvaluable} provides a way for an {@link Evaluable}
 * to accept {@link Evaluable}s of its arguments instead of the arguments
 * directly. The resulting {@link Evaluable} instead accepts whatever
 * arguments those supplied {@link Evaluable}s accept. This only works
 * if all the supplied producers accept the exact same arguments in
 * the same order.
 *
 * <p>It memoizes nothing itself, and {@link #releaseMemoized() releasing} it releases what the
 * {@link Evaluable}s it combines have memoized.</p>
 *
 * @author  Michael Murray
 */
public class AdaptEvaluable<T> implements Evaluable<T>, Memoizing {
	/** The primary evaluable whose result type is produced. */
	private Evaluable<T> p;

	/** The evaluables that compute argument values for the primary evaluable. */
	private Evaluable args[];

	/**
	 * Creates an adapted evaluable that computes its arguments from other evaluables.
	 *
	 * @param p    the primary evaluable to adapt
	 * @param args the evaluables that compute argument values for {@code p}
	 */
	public AdaptEvaluable(Evaluable<T> p, Evaluable... args) {
		this.p = p;
		this.args = args;
	}

	@Override
	public T evaluate(Object... arguments) {
		Object values[] = new Object[args.length];
		for (int i = 0; i < args.length; i++) {
			values[i] = args[i].evaluate(arguments);
		}

		return p.evaluate(values);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Applies to the primary evaluable and to every argument evaluable.</p>
	 */
	@Override
	public void releaseMemoized() {
		Memoizing.releaseMemoized(Stream.concat(Stream.of(p), Stream.of(args)).toList());
	}
}
