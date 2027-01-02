/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.hardware.computations;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.Computation;
import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.expression.Expression;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Provider;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationComputationAdapter;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.Bytes;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * {@link OperationComputationAdapter} that generates counter-based periodic execution
 * in compiled code.
 *
 * <p>{@link Periodic} wraps a {@link Computation} (the atom) and executes it once every
 * {@code period} invocations, using a persistent counter stored in a
 * {@link MemoryData}. In compiled code, this generates an increment-and-check
 * pattern rather than a for-loop.</p>
 *
 * <h2>Basic Usage</h2>
 * <pre>{@code
 * // Create computation to run periodically
 * Computation<Void> renderBatch = createRenderOperation();
 *
 * // Execute renderBatch once every 1024 ticks
 * Periodic periodic = new Periodic(renderBatch, 1024);
 *
 * // Compile to scope
 * Scope<Void> scope = periodic.getScope(context);
 * }</pre>
 *
 * <h2>Generated Code Structure</h2>
 * <p>For a periodic with {@code period = 1024}:</p>
 * <pre>{@code
 * void periodic_1024() {
 *     arg0[0] = arg0[0] + 1;
 *     if (arg0[0] >= 1024) {
 *         // Atom computation body
 *         renderBatch();
 *         arg0[0] = 0;
 *     }
 * }
 * }</pre>
 *
 * <h2>Counter State</h2>
 * <p>The counter is a {@link Bytes} of size 1, passed as argument 0.
 * This persistent memory survives across compiled invocations, allowing the
 * counter to accumulate across multiple calls.</p>
 *
 * <h2>Inside a Loop</h2>
 * <p>When nested inside a {@link Loop}, the common audio processing pattern
 * becomes fully compilable:</p>
 * <pre>{@code
 * for (int i = 1; i < 44100; i += 1) {
 *     arg0[0] = arg0[0] + 1;
 *     if (arg0[0] >= 1024) {
 *         renderBatch();
 *         arg0[0] = 0;
 *     }
 *     // other tick operations
 * }
 * }</pre>
 *
 * <h2>Java Fallback</h2>
 * <p>When the atom is not a compilable {@link Computation} (e.g., it was
 * replaced during process optimization), the {@link #generate(List)} method
 * produces a Java-based fallback that reads and writes the counter via
 * {@link MemoryData} directly.</p>
 *
 * @see Scope
 * @see io.almostrealism.scope.Cases
 * @see Loop
 * @see OperationComputationAdapter
 * @see ExpressionFeatures
 *
 * @author Michael Murray
 */
public class Periodic extends OperationComputationAdapter<MemoryData>
		implements ExpressionFeatures {
	/** The computation to execute once per period. */
	private final Computation atom;
	/** Number of invocations between executions of the atom. */
	private final int period;
	/** Memory data used to track the invocation count between periodic executions. */
	private final Bytes counter;

	/**
	 * Creates a new {@link Periodic} with a fresh counter.
	 *
	 * @param atom   the computation to execute periodically
	 * @param period the number of invocations between executions
	 */
	public Periodic(Computation<Void> atom, int period) {
		this(atom, period, new Bytes(1));
	}

	/**
	 * Creates a new {@link Periodic} with a specified counter.
	 *
	 * <p>Used internally when reconstructing during process optimization to
	 * preserve the existing counter state, and available to callers that
	 * need to own the counter directly so they can reset it in place (e.g.
	 * {@link org.almostrealism.hardware.HardwareFeatures#periodic(Computation, int, Bytes)}).</p>
	 *
	 * @param atom    the computation to execute periodically
	 * @param period  the number of invocations between executions
	 * @param counter the persistent counter memory (size 1)
	 */
	public Periodic(Computation<Void> atom, int period, Bytes counter) {
		super(() -> new Provider(counter));
		this.atom = atom;
		this.period = period;
		this.counter = counter;
		init();
	}

	@Override
	public String getName() {
		return "Periodic /" + period;
	}

	@Override
	protected List<Computation<?>> getDependentComputations() {
		return List.of(atom);
	}

	@Override
	public long getCountLong() {
		return atom instanceof Countable ? ((Countable) atom).getCountLong() : 1;
	}

	/**
	 * Returns the atom computation as the sole child of this periodic.
	 *
	 * <p>This allows the optimization framework to properly traverse and optimize
	 * the contained computation before the periodic scope is generated.</p>
	 *
	 * @return a collection containing the atom computation, if it's a {@link Process}
	 */
	@Override
	public Collection<Process<?, ?>> getChildren() {
		if (atom instanceof Process) {
			return Collections.singletonList((Process<?, ?>) atom);
		}

		return Collections.emptyList();
	}

	/**
	 * Returns no destinations, incomplete: the generated scope reads and writes the counter,
	 * which is an argument of this computation but not one of its
	 * {@link #getChildren() children}, so no walk of the process tree finds it.
	 *
	 * @return an empty, incomplete collection
	 */
	@Override
	public ProcessCollection getDestinations() { return ProcessCollection.empty(false); }

	/**
	 * Generates a replacement for this periodic from optimized children.
	 *
	 * <p>If the child is still a {@link Computation}, a new {@link Periodic} is
	 * created preserving the counter. Otherwise, a Java-based fallback is
	 * generated using direct counter read/write.</p>
	 *
	 * @param children the optimized child processes (must contain exactly one)
	 * @return a new process representing this periodic
	 * @throws IllegalArgumentException if children size is not 1
	 */
	@Override
	public ParallelProcess<Process<?, ?>, Runnable> generate(List<Process<?, ?>> children) {
		if (children.size() != 1) throw new IllegalArgumentException();

		if (children.get(0) instanceof Computation) {
			return new Periodic((Computation) children.get(0), period, counter);
		}

		OperationList op = new OperationList("Periodic /" + period);
		op.add(() -> {
			Runnable r = (Runnable) children.get(0).get();
			return new HostPeriod(r, period, counter);
		});
		return op;
	}


	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		super.prepareScope(manager, context);
		atom.prepareScope(manager, context);
	}

	/**
	 * Generates the compiled scope for this periodic computation.
	 *
	 * <p>Builds a {@link Scope} containing a counter increment
	 * {@link io.almostrealism.code.ExpressionAssignment} and a conditional
	 * (via {@link Scope#addCase}) that executes the atom body and resets
	 * the counter when the period is reached. All assignments use proper
	 * {@link io.almostrealism.code.ExpressionAssignment} statements so
	 * that argument dependencies are automatically tracked.</p>
	 *
	 * @param context the kernel structure context for scope generation
	 * @return a {@link Scope} representing this computation
	 */
	@Override
	public Scope<Void> getScope(KernelStructureContext context) {
		Scope<Void> scope = createScope(Scope::new);
		Expression counter = getArgument(0).valueAt(e(0));

		scope.assign(counter, counter.add(1));

		Scope<Void> bodyScope = new Scope<>();
		bodyScope.add(atom.getScope(context));

		Scope<Void> resetScope = new Scope<>();
		resetScope.assign(counter, e(0));
		bodyScope.add(resetScope);

		scope.addCase(counter.greaterThanOrEqual(period), bodyScope);
		return scope;
	}

	/**
	 * Runs a compiled operation once every {@code period} invocations from Java, for an operation
	 * that cannot be compiled together with its counter into one kernel. It is {@link Memoizing},
	 * so that a holder of it reaches what the operation has memoized.
	 *
	 * @param operation the compiled operation to run periodically
	 * @param period    the number of invocations between runs
	 * @param counter   the persistent count of invocations since the last run
	 */
	public record HostPeriod(Runnable operation, int period, Bytes counter) implements Runnable, Memoizing {
		@Override
		public void run() {
			double count = counter.toDouble(0) + 1;
			if (count >= period) {
				operation.run();
				count = 0;
			}
			counter.setMem(0, count);
		}

		@Override
		public void releaseMemoized() { Memoizing.releaseMemoized(operation); }
	}
}
