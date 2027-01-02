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
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Countable;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.HardwareFeatures;
import org.almostrealism.hardware.OperationComputationAdapter;
import org.almostrealism.hardware.OperationList;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * {@link OperationComputationAdapter} that generates a fixed-iteration for-loop in compiled code.
 *
 * <p>{@link Loop} wraps a {@link Computation} and repeats it a fixed number of times,
 * generating a for-loop structure in the compiled {@link Scope}.</p>
 *
 * <h2>Basic Usage</h2>
 *
 * <pre>{@code
 * // Create computation to repeat
 * Computation<Void> update = updateWeights();
 *
 * // Loop 10 times
 * Loop loop = new Loop(update, 10);
 *
 * // Compile to scope
 * Scope<Void> scope = loop.getScope(context);
 * }</pre>
 *
 * <h2>Generated Code Structure</h2>
 *
 * <p>For a loop with {@code iterations = 5}:</p>
 *
 * <pre>{@code
 * void loop_x5() {
 *     for (int loop_i = 1; loop_i < 5; loop_i += 1) {
 *         // Atom computation body
 *         update();
 *     }
 * }
 * }</pre>
 *
 * <h2>Loop Configuration</h2>
 *
 * <ul>
 *   <li><strong>Index variable:</strong> Named using the function-name prefix + "_i"</li>
 *   <li><strong>Start value:</strong> 1 (not 0)</li>
 *   <li><strong>Condition:</strong> {@code i < iterations}</li>
 *   <li><strong>Increment:</strong> 1 per iteration</li>
 * </ul>
 *
 * <h2>Nested Loops</h2>
 *
 * <pre>{@code
 * // Inner loop (j)
 * Computation<Void> innerOp = matrixUpdate(i, j);
 * Loop innerLoop = new Loop(innerOp, colCount);
 *
 * // Outer loop (i)
 * Loop outerLoop = new Loop(innerLoop, rowCount);
 *
 * // Generates:
 * // for (int i = 1; i < rowCount; i++) {
 * //     for (int j = 1; j < colCount; j++) {
 * //         matrixUpdate(i, j);
 * //     }
 * // }
 * }</pre>
 *
 * <h2>Argument and Scope Preparation</h2>
 *
 * <p>The atom is prepared along with the loop, once for each {@link ArgumentProvider}:</p>
 *
 * <pre>{@code
 * @Override
 * protected void prepareDependents(ArgumentProvider manager, KernelStructureContext context) {
 *     atom.prepareScope(manager, context);  // Forward to atom
 * }
 * }</pre>
 *
 * <h2>Count Propagation</h2>
 *
 * <p>Loop count is derived from the atom computation:</p>
 *
 * <pre>{@code
 * @Override
 * public long getCountLong() {
 *     return atom instanceof Countable ?
 *         ((Countable) atom).getCountLong() : 1;
 * }
 * }</pre>
 *
 * <h2>Future Enhancement</h2>
 *
 * <p><strong>TODO:</strong> This class should extend {@link io.almostrealism.scope.Repeated}
 * to better integrate with the scope hierarchy.</p>
 *
 * <h2>Use Cases</h2>
 *
 * <ul>
 *   <li><strong>Training iterations:</strong> Repeat gradient descent steps</li>
 *   <li><strong>Time steps:</strong> Simulate multiple time increments</li>
 *   <li><strong>Refinement:</strong> Iterative improvement algorithms</li>
 *   <li><strong>Unrolled recursion:</strong> Fixed-depth recursive computations</li>
 * </ul>
 *
 * @see OperationComputationAdapter
 * @see io.almostrealism.scope.Repeated
 * @see ExpressionFeatures
 */
// TODO  Should extend Repeated
public class Loop extends OperationComputationAdapter<Void> implements ExpressionFeatures {
	/** The computation to execute on each iteration. */
	private final Computation atom;
	/** Number of times to execute the atom computation. */
	private final int iterations;

	/**
	 * Creates a loop that executes the given computation the specified number of times.
	 *
	 * @param atom       The computation to execute repeatedly
	 * @param iterations Number of times to execute the computation
	 */
	public Loop(Computation<Void> atom, int iterations) {
		this.atom = atom;
		this.iterations = iterations;
		init();
	}

	@Override
	public String getName() {
		return "Loop x" + iterations;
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
	 * Returns the atom computation as the sole child of this loop.
	 *
	 * <p>This allows the optimization framework to properly traverse and optimize
	 * the contained computation before the loop scope is generated.</p>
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
	 * Returns no destinations, incomplete when the atom is not a {@link Process}: the generated
	 * scope then touches the atom's memory, but the atom is not one of the
	 * {@link #getChildren() children}, so no walk of the process tree finds it. When the atom is
	 * a child, whether the memory beneath it is complete is a question for the atom.
	 *
	 * @return an empty collection, complete when the atom is part of the process tree
	 */
	@Override
	public ProcessCollection getDestinations() { return ProcessCollection.empty(atom instanceof Process); }

	@Override
	public ParallelProcess<Process<?, ?>, Runnable> generate(List<Process<?, ?>> children) {
		if (children.size() != 1) throw new IllegalArgumentException();

		if (children.get(0) instanceof Computation) {
			return new Loop((Computation) children.get(0), iterations);
		}

		OperationList op = new OperationList("Loop x" + iterations);
		op.add(() -> {
			Runnable r = (Runnable) children.get(0).get();
			return () -> IntStream.range(0, iterations).forEach(i -> r.run());
		});
		return op;
	}

	/**
	 * Compiles this loop into a single kernel, unless that kernel would compute any of its
	 * arguments before it is dispatched, in which case the atom is compiled on its own and
	 * repeated from Java.
	 *
	 * <p>An argument computed before dispatch is computed once for the whole kernel, and so
	 * once for all of its iterations (see {@link
	 * org.almostrealism.hardware.ProcessDetailsFactory#hasComputedArguments()}). When the atom
	 * writes memory that such an argument reads, every iteration after the first would read a
	 * stale value without any error. Dispatching the atom once per iteration computes its
	 * arguments for each iteration instead, which is correct whatever the atom writes.</p>
	 *
	 * <p>An atom that cannot be compiled into a kernel at all ({@link #isCompilable(Object)})
	 * runs as it runs on its own, as an {@link OperationList} that is not a computation does,
	 * once per iteration. This loop stays a {@link Loop} over it, rather than {@link
	 * #generate(List) generating} something else, because optimizing a computation must give
	 * a computation.</p>
	 *
	 * @return the runnable that performs every iteration of this loop
	 */
	@Override
	public Runnable get() {
		if (!isCompilable(atom)) return repeat(((Supplier<Runnable>) atom).get());

		AcceleratedComputationOperation<Void> operation = compileRunnable(this);
		operation.load();
		if (!operation.getDetailsFactory().hasComputedArguments()) return operation;

		// Known limitation, tracked in the backlog: the discarded loop kernel is not destroyed,
		// and a nested Loop atom is compiled directly rather than through its own get().
		AcceleratedComputationOperation<Void> step = compileRunnable((Computation<Void>) atom);
		step.load();
		return repeat(step);
	}

	/**
	 * Returns a runnable that runs one iteration's step once for each iteration of this loop.
	 *
	 * @param step the step that performs one iteration
	 * @return the runnable that performs every iteration
	 */
	private Runnable repeat(Runnable step) {
		return () -> IntStream.range(0, iterations).forEach(i -> step.run());
	}

	/**
	 * Returns whether the given atom can be compiled into the kernel of a {@link Loop}: it is a
	 * {@link Computation}, and not an {@link OperationList} that holds operations that are not
	 * computations. Optimization produces such a list when it isolates the operations of a deep
	 * atom (see {@link io.almostrealism.compute.TraversableDepthTargetOptimization}), because an
	 * isolated operation is a {@link Process} but not a computation. A loop over an atom that
	 * cannot be compiled repeats it from Java instead (see {@link #get()}).
	 *
	 * @param atom the operation a loop would repeat
	 * @return true if a {@link Loop} can compile the atom
	 */
	public static boolean isCompilable(Object atom) {
		if (atom instanceof OperationList list) return list.isComputation();
		return atom instanceof Computation;
	}

	/**
	 * Prepares the atom along with this loop.
	 *
	 * @param manager the scope input manager
	 * @param context the kernel structure context
	 */
	@Override
	protected void prepareDependents(ArgumentProvider manager, KernelStructureContext context) {
		atom.prepareScope(manager, context);
	}

	@Override
	public Scope<Void> getScope(KernelStructureContext context) {
		Repeated<Void> scope = createScope(Repeated::new);
		Variable<Integer, ?> i = Variable.integer(getVariablePrefix() + "_i");
		scope.setInterval(e(1));
		scope.setIndex(i);
		scope.setCondition(i.ref().lessThan(e(iterations)));
		scope.add(atom.getScope(context));
		return scope;
	}
}
