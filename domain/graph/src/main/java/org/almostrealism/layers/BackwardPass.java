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

import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Named;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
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
 * runs each one after all those that contribute to its sum. The result does not depend on the order
 * in which consumers report.</p>
 *
 * <p>A value may also be read from the memory it was captured in, without any cell between its producer
 * and the layers that read it. Such values are declared when the pass is started, and the backward pass
 * of each layer looks up the ones it {@link #capturesReadBy(Producer) reads}.</p>
 *
 * <p>The start of a pass is explicit: {@link #start(String, Collection, Function)} begins a new one,
 * whatever was built before it, and everything the pass knows is discarded when it has been built. A
 * composite block builds its part with {@link #join(String, Function)}, which continues the pass that is being
 * built and starts one only when a gradient is pushed into the block on its own. The pass being
 * built is confined to the thread building it.</p>
 *
 * @see GradientAccumulationCell
 * @see org.almostrealism.model.CompiledModel
 */
public class BackwardPass {
	/** The pass each thread is building, if any. */
	private static final ThreadLocal<BackwardPass> current = new ThreadLocal<>();

	/** The cells of the captured values layers may read in this pass. */
	private final Collection<CapturedGradientCell> captures;

	/** The cells that have received a gradient in this pass, compared by identity. */
	private final Set<GradientAccumulationCell> opened;

	/** The cells whose release is being built, compared by identity. */
	private final Set<GradientAccumulationCell> releasing;

	/** The operations that clear the sums of the opened cells, in the order the cells were opened. */
	private final List<Supplier<Runnable>> clears;

	/** The releases of the opened cells, in the order in which they must run. */
	private final Deque<Supplier<Runnable>> releases;

	/**
	 * Creates a pass that no gradient has been pushed into.
	 *
	 * @param captures the cells of the captured values layers may read
	 */
	private BackwardPass(Collection<CapturedGradientCell> captures) {
		this.captures = captures;
		this.opened = Collections.newSetFromMap(new IdentityHashMap<>());
		this.releasing = Collections.newSetFromMap(new IdentityHashMap<>());
		this.clears = new ArrayList<>();
		this.releases = new ArrayDeque<>();
	}

	/**
	 * Builds a new backward pass. If this thread is already building one, that pass is set aside
	 * and is continued when this method returns.
	 *
	 * @param name      a label for the operations of the pass
	 * @param captures  the cells of the captured values that layers may read, each of which receives the
	 *                  gradients of all the layers that do
	 * @param gradients pushes the gradients the pass starts from, given the pass, and returns the
	 *                  resulting operations
	 * @return the operations that clear the sum of every cell that received a gradient, followed by those
	 *         returned by {@code gradients} and the release of each of those cells
	 */
	public static Supplier<Runnable> start(String name, Collection<CapturedGradientCell> captures,
										   Function<BackwardPass, Supplier<Runnable>> gradients) {
		BackwardPass previous = current.get();
		BackwardPass pass = new BackwardPass(captures);
		current.set(pass);

		try {
			OperationList op = new OperationList(name);
			Supplier<Runnable> pushed = gradients.apply(pass);
			pass.clears.forEach(op::add);
			op.add(pushed);
			pass.releases.forEach(op::add);
			return op;
		} finally {
			if (previous == null) {
				current.remove();
			} else {
				current.set(previous);
			}
		}
	}

	/**
	 * Continues the backward pass this thread is building or, when it is not building one, builds a
	 * pass that starts from the given gradients.
	 *
	 * @param name      a label for the operations of the pass, if one is started
	 * @param gradients pushes the gradients, given the pass, and returns the resulting operations
	 * @return the operations returned by {@code gradients}, which are followed by the releases of the
	 *         pass only if the pass was started here
	 */
	public static Supplier<Runnable> join(String name, Function<BackwardPass, Supplier<Runnable>> gradients) {
		BackwardPass pass = current.get();
		return pass == null ? start(name, List.of(), gradients) : gradients.apply(pass);
	}

	/**
	 * Returns the cells of the captured values a computation reads, among those declared when the pass
	 * this thread is building was started. There are none when it is not building a pass.
	 *
	 * @param result the computation, usually the output of a layer
	 * @return the cells that must receive the gradients of {@code result}
	 */
	public static List<CapturedGradientCell> capturesReadBy(Producer<PackedCollection> result) {
		BackwardPass pass = current.get();
		return pass == null ? List.of() :
				pass.captures.stream().filter(capture -> capture.isReadBy(result)).toList();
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
