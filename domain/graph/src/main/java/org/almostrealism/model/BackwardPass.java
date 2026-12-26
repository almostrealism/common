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

import org.almostrealism.hardware.OperationList;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * One backward pass while it is being built: it decides when each {@link GradientAccumulator} sends
 * the sum of its gradients upstream.
 *
 * <p>A value that several consumers read receives one gradient from each of them, in whatever order
 * the pass happens to reach the consumers, and some consumers (one that only captures the value, for
 * example) never deliver any. No single arrival can therefore be known to be the last while the
 * gradients are being pushed. Instead, a push into a backward cell only adds to the accumulators it
 * reaches, and they are released once nothing else is left to push. They are released in the reverse
 * of the order in which the forward pass reached them: every consumer of a value is reached after the
 * value itself, so when an accumulator is released, everything that could still contribute to it has
 * been released before.</p>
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

	/** The accumulators that have received a gradient and not yet been released, in order of arrival. */
	private final List<GradientAccumulator> pending = new ArrayList<>();

	/** Passes are opened only by {@link #build(Supplier)}. */
	private BackwardPass() { }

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
			while (!pass.pending.isEmpty()) {
				ops.add(pass.next().release());
			}
			return ops;
		} finally {
			current.remove();
		}
	}

	/**
	 * Records that the accumulator has a sum to send upstream before the pass open on this thread
	 * ends. It must be called within {@link #build(Supplier)}.
	 *
	 * @param accumulator the accumulator to release
	 */
	static void defer(GradientAccumulator accumulator) {
		List<GradientAccumulator> pending = current.get().pending;
		if (!pending.contains(accumulator)) pending.add(accumulator);
	}

	/**
	 * Removes and returns the pending accumulator that the forward pass reached last. Among
	 * accumulators that no forward pass has reached, the one deferred last is taken, since a block
	 * defers its own accumulator before it pushes into the blocks within it.
	 *
	 * @return the accumulator to release next
	 */
	private GradientAccumulator next() {
		int selected = 0;
		for (int i = 1; i < pending.size(); i++) {
			if (pending.get(i).getForwardPosition() >= pending.get(selected).getForwardPosition()) {
				selected = i;
			}
		}

		return pending.remove(selected);
	}
}
