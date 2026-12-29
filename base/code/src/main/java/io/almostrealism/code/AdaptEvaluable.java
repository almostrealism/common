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

import io.almostrealism.relation.CompositeEvaluable;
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
 * <p>It is a {@link CompositeEvaluable} whose components are the primary evaluable and the
 * argument evaluables, so releasing it releases what each of them has memoized.</p>
 *
 * @author  Michael Murray
 */
public class AdaptEvaluable<T> extends CompositeEvaluable<T> {
	/**
	 * Creates an adapted evaluable that computes its arguments from other evaluables.
	 *
	 * @param p    the primary evaluable to adapt
	 * @param args the evaluables that compute argument values for {@code p}
	 */
	public AdaptEvaluable(Evaluable<T> p, Evaluable... args) {
		super(adapt(p, args), Stream.concat(Stream.of(p), Stream.of(args)).toList());
	}

	/**
	 * Returns the evaluation of {@code p} applied to the values of {@code args}.
	 *
	 * @param p    the primary evaluable
	 * @param args the evaluables that compute argument values for {@code p}
	 * @param <T>  the type of the result
	 * @return an evaluable that evaluates every argument and then {@code p}
	 */
	private static <T> Evaluable<T> adapt(Evaluable<T> p, Evaluable... args) {
		return arguments -> {
			Object values[] = new Object[args.length];
			for (int i = 0; i < args.length; i++) {
				values[i] = args[i].evaluate(arguments);
			}

			return p.evaluate(values);
		};
	}
}
