/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.model;

import io.almostrealism.uml.Named;
import org.almostrealism.hardware.OperationList;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Supplier;

/**
 * One backward pass while it is being built: it decides when each {@link GradientAccumulator} sends
 * the sum of its gradients upstream.
 *
 * <p>A value that several consumers read receives one gradient from each of them, in whatever order
 * the pass happens to reach the consumers, and some consumers (one that only captures the value, for
 * example) never deliver any. No single arrival can therefore be known to be the last while the
 * gradients are being pushed. Instead, a push into a backward cell only adds to the accumulators it
 * reaches, and the operations that send each sum upstream (its {@link GradientAccumulator#release()
 * release}) run after everything the pass pushes.</p>
 *
 * <p>The order of the releases is taken from the structure of the backward graph itself. The release
 * of an accumulator reads only the accumulator's buffer, so it is built as soon as the accumulator is
 * {@link #open(GradientAccumulator) opened} by its first contribution. Building it pushes the sum into
 * the cells upstream, which may open further accumulators, whose releases are then completed first. So
 * whenever the release of one accumulator contributes to another, the release of the other was
 * completed before it, and running the releases in the reverse of the order in which they were
 * completed runs each one after every release that contributes to it. The result depends neither on the
 * order in which consumers report nor on when, or how often, any forward pass was built.</p>
 *
 * <p>The outermost push into a block opens the pass and releases its accumulators; a push made
 * while a pass is open on the same thread belongs to that pass.</p>
 *
 * @see GradientAccumulator
 * @see BranchBlock
 * @see ParallelBlock
 * @author Michael Murray
 */
final class BackwardPass {
	/** The pass being built on each thread, if any. */
	private static final ThreadLocal<BackwardPass> current = new ThreadLocal<>();

	/** The accumulators that have received a gradient in this pass, compared by identity. */
	private final Set<GradientAccumulator> opened;

	/** The accumulators whose release is being built, compared by identity. */
	private final Set<GradientAccumulator> releasing;

	/** The releases of the opened accumulators, in the order in which they must run. */
	private final Deque<Supplier<Runnable>> releases;

	/** Passes are opened only by {@link #build(Supplier)}. */
	private BackwardPass() {
		this.opened = Collections.newSetFromMap(new IdentityHashMap<>());
		this.releasing = Collections.newSetFromMap(new IdentityHashMap<>());
		this.releases = new ArrayDeque<>();
	}

	/**
	 * Builds the operations of a push of gradients. If no pass is open on this thread, one is opened
	 * for the push, and the operations returned also release every accumulator the push reached,
	 * directly or through the release of another.
	 *
	 * @param push pushes the gradients and returns the resulting operations
	 * @return the operations of the push, followed by those of the releases this call performed
	 */
	static Supplier<Runnable> build(Supplier<Supplier<Runnable>> push) {
		if (current.get() != null) return push.get();

		BackwardPass pass = new BackwardPass();
		current.set(pass);

		try {
			OperationList ops = new OperationList("Backward Pass");
			ops.add(push.get());
			pass.releases.forEach(ops::add);
			return ops;
		} finally {
			current.remove();
		}
	}

	/**
	 * Records that the accumulator receives a gradient in the pass open on this thread, so that its sum
	 * is sent upstream after every contribution to it. Only the first call for an accumulator has an
	 * effect: it builds the accumulator's release and places it before the releases completed earlier.
	 * It must be called within {@link #build(Supplier)}.
	 *
	 * @param accumulator the accumulator that receives a gradient
	 * @throws IllegalStateException if the gradient is computed from the sum the accumulator sends
	 *                               upstream, which only a cycle in the backward graph can cause
	 */
	static void open(GradientAccumulator accumulator) {
		BackwardPass pass = current.get();
		if (pass.releasing.contains(accumulator)) {
			throw new IllegalStateException("The gradient accumulated by " + Named.nameOf(accumulator)
					+ " contributes to itself");
		} else if (!pass.opened.add(accumulator)) {
			return;
		}

		pass.releasing.add(accumulator);
		Supplier<Runnable> release = accumulator.release();
		pass.releasing.remove(accumulator);
		pass.releases.addFirst(release);
	}
}
