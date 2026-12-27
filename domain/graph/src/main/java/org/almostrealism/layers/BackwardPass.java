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

package org.almostrealism.layers;

import io.almostrealism.uml.Named;
import org.almostrealism.hardware.OperationList;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One backward pass while it is being built: the scope within which every consumer of a value
 * reports its gradient, and at whose end the sums of those gradients are sent upstream.
 *
 * <p>A backward pass is built by pushing a gradient into the last block of a model, from which each
 * cell pushes the gradient of its input into the cell before it. Where a value has several consumers,
 * a {@link GradientAccumulationCell} adds up what they report, and the sum may be sent upstream only
 * after the last of them has. Which consumers report, and in what order, is not known until the pass
 * has been built, so no gradient that arrives can be taken as the last one. The pass therefore
 * collects the operations that send each sum upstream (the release of the cell, which is its
 * {@link GradientAccumulationCell#tick() tick}) and places them after every operation that contributes
 * to that sum. Every sum is {@link GradientAccumulationCell#setup() cleared} before the first of the
 * pass's operations, so a pass does not depend on whether the one before it was completed.</p>
 *
 * <p>The release of a cell reads only the cell's buffer, so it can be built as soon as the cell
 * {@link #open(GradientAccumulationCell) receives} its first gradient. Building it may bring gradients
 * to cells further upstream, whose own releases are built at that time if they have not been. So
 * whenever the release of one cell contributes to the sum of another, the release of the other was
 * completed first, and running the releases in the reverse of the order in which they were completed
 * runs each one after all those that contribute to its sum. The order is that of the backward graph
 * itself: it depends neither on the order in which consumers report nor on the forward pass.</p>
 *
 * <p>A block builds its part with {@link #join(String, Function)}, which continues the pass that is
 * being built and starts one only when a gradient is pushed into the block on its own. Everything the
 * pass knows is discarded when it has been built. The pass being built is confined to the thread
 * building it.</p>
 *
 * @see GradientAccumulationCell
 * @author Michael Murray
 */
public class BackwardPass {
	/** The pass each thread is building, if any. */
	private static final ThreadLocal<BackwardPass> current = new ThreadLocal<>();

	/** The cells that have received a gradient in this pass, compared by identity. */
	private final Set<GradientAccumulationCell> opened;

	/** The cells whose release is being built, compared by identity. */
	private final Set<GradientAccumulationCell> releasing;

	/** The operations that clear the sums of the opened cells, in the order the cells were opened. */
	private final List<Supplier<Runnable>> clears;

	/** The releases of the opened cells, in the order in which they must run. */
	private final Deque<Supplier<Runnable>> releases;

	/** Creates a pass that no gradient has been pushed into; passes begin with {@link #join}. */
	private BackwardPass() {
		this.opened = Collections.newSetFromMap(new IdentityHashMap<>());
		this.releasing = Collections.newSetFromMap(new IdentityHashMap<>());
		this.clears = new ArrayList<>();
		this.releases = new ArrayDeque<>();
	}

	/**
	 * Continues the backward pass this thread is building or, when it is not building one, builds a
	 * pass that starts from the given gradients.
	 *
	 * @param name      a label for the operations of the pass, if one is started
	 * @param gradients pushes the gradients, given the pass, and returns the resulting operations
	 * @return the operations returned by {@code gradients}; if the pass was started here, they are
	 *         preceded by those that clear the sum of every cell that received a gradient and followed
	 *         by the release of each of those cells
	 */
	public static Supplier<Runnable> join(String name, Function<BackwardPass, Supplier<Runnable>> gradients) {
		BackwardPass open = current.get();
		if (open != null) return gradients.apply(open);

		BackwardPass pass = new BackwardPass();
		current.set(pass);

		try {
			OperationList op = new OperationList(name);
			Supplier<Runnable> pushed = gradients.apply(pass);
			pass.clears.forEach(op::add);
			op.add(pushed);
			pass.releases.forEach(op::add);
			return op;
		} finally {
			current.remove();
		}
	}

	/**
	 * Records that a cell receives gradients in this pass, so that their sum is sent upstream when all
	 * of them have been added. Only the first call for a cell has an effect.
	 *
	 * @param cell the cell that receives a gradient
	 * @throws IllegalStateException if the gradient is computed from the sum the cell sends upstream
	 */
	public void open(GradientAccumulationCell cell) {
		if (releasing.contains(cell)) {
			throw new IllegalStateException("The gradient accumulated by " + Named.nameOf(cell)
					+ " contributes to itself");
		} else if (!opened.add(cell)) {
			return;
		}

		clears.add(cell.setup());
		releasing.add(cell);
		Supplier<Runnable> release = cell.tick();
		releasing.remove(cell);
		releases.addFirst(release);
	}
}
