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

/**
 * The {@link AdaptEvaluable} provides a way for an {@link Evaluable}
 * to accept {@link Evaluable}s of its arguments instead of the arguments
 * directly. The resulting {@link Evaluable} instead accepts whatever
 * arguments those supplied {@link Evaluable}s accept. This only works
 * if all the supplied producers accept the exact same arguments in
 * the same order.
 *
 * <p>It is a {@link CompositeEvaluable} whose evaluation is the primary evaluable and whose
 * components are the argument evaluables, so its destinations are those of the primary
 * evaluable, and releasing it releases what each of them has memoized.</p>
 *
 * @author  Michael Murray
 */
public class AdaptEvaluable<T> extends CompositeEvaluable<T> {
	/** The evaluables that compute argument values for the primary evaluable. */
	private final Evaluable[] args;

	/**
	 * Creates an adapted evaluable that computes its arguments from other evaluables.
	 *
	 * @param p    the primary evaluable to adapt
	 * @param args the evaluables that compute argument values for {@code p}
	 */
	public AdaptEvaluable(Evaluable<T> p, Evaluable... args) {
		super(p, (Object[]) args);
		this.args = args;
	}

	/** {@inheritDoc} Evaluates the primary evaluable with the value of each argument evaluable. */
	@Override
	public T evaluate(Object... arguments) {
		Object[] values = new Object[args.length];
		for (int i = 0; i < args.length; i++) {
			values[i] = args[i].evaluate(arguments);
		}

		return super.evaluate(values);
	}
}
