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

import io.almostrealism.compute.Process;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;

import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The {@link AdaptProducer} provides a way for a {@link Producer}
 * to accept {@link Producer}s of its arguments instead of the arguments
 * directly. The resulting {@link Producer} instead accepts whatever
 * arguments those supplied {@link Producer}s accept. This only works
 * if all the supplied producers accept the exact same arguments in
 * the same order.
 *
 * @author  Michael Murray
 */
public class AdaptProducer<T> implements Producer<T>, ScopeLifecycle {
	/** The primary producer whose result type is produced. */
	private Producer<T> p;

	/** The producers that compute argument values for the primary producer. */
	private Producer args[];

	/**
	 * Creates an adapted producer that computes its arguments from other producers.
	 *
	 * @param p    the primary producer to adapt
	 * @param args the producers that compute argument values for {@code p}
	 */
	public AdaptProducer(Producer<T> p, Producer... args) {
		this.p = p;
		this.args = args;
	}

	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		ScopeLifecycle.prepareScope(Stream.of(p), manager, context);
		ScopeLifecycle.prepareScope(Stream.of(args), manager, context);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Preparing this producer prepares the adapted producer and every argument producer,
	 * none of which is a position of the process tree this producer is a leaf of, so every
	 * argument preparing them obtains, as
	 * {@link ScopeLifecycle#getPreparedArgumentBound(Stream, int)} counts it, is reported
	 * here.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		return ScopeLifecycle.getPreparedArgumentBound(Stream.concat(Stream.of(p), Stream.of(args)), cap);
	}

	@Override
	public void resetArguments() {
		ScopeLifecycle.resetArguments(this);
	}

	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		ScopeLifecycle.resetArguments(Stream.of(p), visited);
		ScopeLifecycle.resetArguments(Stream.of(args), visited);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Neither the adapted producer nor any argument producer is a position of the process tree
	 * this producer is a leaf of, so optimizing that tree does not reach them. Each is compiled
	 * here as the root of its own tree, and is optimized first so that {@link Process#optimize()}
	 * decides its kernel boundaries.</p>
	 */
	@Override
	public Evaluable<T> get() {
		Evaluable<T> ev = (Evaluable<T>) Process.optimized(p).get();
		Evaluable ar[] = new Evaluable[args.length];

		IntStream.range(0, ar.length).forEach(i -> ar[i] = (Evaluable) Process.optimized(args[i]).get());

		return new AdaptEvaluable<>(ev, ar);
	}
}
