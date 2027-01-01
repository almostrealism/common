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

package org.almostrealism.hardware;

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Immutable snapshot of the argument state a {@link ProcessDetailsFactory} prepared for one
 * combination of output and positional arguments.
 *
 * <p>An instance is only created once every argument slot has been fully resolved, so any
 * consumer can rely on the invariant that each slot holds either a pre-resolved
 * {@link MemoryData} ({@link #copyKernelArguments()}) or an {@link Evaluable}
 * ({@link #getEvaluable(int)}); slots whose argument variable is absent hold neither. Because
 * the snapshot is immutable, a construction that overlaps with the preparation of different
 * arguments (from another thread, or from an argument evaluation that reenters the same
 * operation) always observes consistent state.</p>
 *
 * <p>The snapshot holds two kinds of memory. The output and the values bound to the arguments of
 * the invocation belong to the caller. The values of constant arguments ({@link #getConstant(int)})
 * were allocated by evaluations requested without a destination, so nothing else owns them, and
 * {@link #destroy()} releases exactly those. A later snapshot of the same factory may carry them
 * over, so a snapshot that has been replaced must not be destroyed.</p>
 *
 * @see ProcessDetailsFactory
 */
public class PreparedArguments implements Destroyable {
	/** The output {@link MemoryBank} this snapshot was prepared for. */
	private final MemoryBank output;
	/** The positional arguments this snapshot was prepared for. */
	private final Object args[];
	/** Resolved kernel size (number of parallel work items). */
	private final long kernelSize;
	/** Pre-resolved {@link MemoryData} instances for each kernel argument slot. */
	private final MemoryData kernelArgs[];
	/** {@link Evaluable} instances for the slots not bound to the output or a positional argument. */
	private final Evaluable kernelArgEvaluables[];

	/**
	 * Captures a fully resolved argument snapshot.
	 *
	 * @param output Output {@link MemoryBank} the snapshot was prepared for; may be null
	 * @param args Positional arguments the snapshot was prepared for
	 * @param kernelSize Resolved kernel size for the invocation
	 * @param kernelArgs Pre-resolved {@link MemoryData} for each argument slot
	 * @param kernelArgEvaluables {@link Evaluable} for each argument slot that is not bound to the
	 *                            output or a positional argument, including those of constants
	 */
	PreparedArguments(MemoryBank output, Object args[], long kernelSize,
					  MemoryData kernelArgs[], Evaluable kernelArgEvaluables[]) {
		this.output = output;
		this.args = args;
		this.kernelSize = kernelSize;
		this.kernelArgs = kernelArgs;
		this.kernelArgEvaluables = kernelArgEvaluables;
	}

	/** Returns the output this snapshot was prepared for, or null if the caller supplied none. */
	MemoryBank getOutput() { return output; }

	/** Returns the positional arguments this snapshot was prepared for. */
	Object[] getArguments() { return args; }

	/** Returns the resolved kernel size (number of parallel work items). */
	long getKernelSize() { return kernelSize; }

	/**
	 * Returns a new array of the pre-resolved value of each argument slot, with null for each slot
	 * that has to be evaluated by the invocation. The caller may fill in the rest of the array.
	 *
	 * @return the pre-resolved kernel arguments
	 */
	MemoryData[] copyKernelArguments() { return kernelArgs.clone(); }

	/**
	 * Returns true if this snapshot was prepared for exactly the given output
	 * and argument identities, and every constant it evaluated can still be read. A
	 * snapshot whose constant was released since, as by the exit of the
	 * {@link org.almostrealism.hardware.mem.Heap} stage it was evaluated in, has to be
	 * prepared again.
	 *
	 * @param output Output {@link MemoryBank} for the invocation being prepared
	 * @param args Positional arguments for the invocation being prepared
	 * @return True if this snapshot can be reused for the invocation
	 */
	boolean matches(MemoryBank output, Object args[]) {
		return output == this.output &&
				Arrays.equals(args, this.args, (a, b) -> a == b ? 0 : 1) &&
				IntStream.range(0, kernelArgs.length)
						.allMatch(i -> evaluatedConstant(i) == null || getConstant(i) != null);
	}

	/**
	 * Returns the {@link Evaluable} this snapshot resolved an argument slot with. It does not
	 * depend on the output or the arguments of an invocation, so a snapshot prepared for a
	 * different output or different arguments carries it over instead of resolving it again.
	 *
	 * @param index the argument slot
	 * @return the evaluable, or null if the slot was resolved without one
	 */
	Evaluable getEvaluable(int index) { return kernelArgEvaluables[index]; }

	/**
	 * Returns the value this snapshot evaluated for a constant argument slot: the value of
	 * the slot's {@link #getEvaluable(int) evaluable}, which a snapshot carrying that
	 * evaluable over also carries over. A constant does not depend on the output or the
	 * arguments of an invocation, so a snapshot prepared for a different output or different
	 * arguments reuses it instead of evaluating it again, which would allocate a new copy of
	 * it on every invocation whose output changes.
	 *
	 * <p>A constant evaluated while a {@link org.almostrealism.hardware.mem.Heap} stage is active
	 * is released when that stage exits. It can no longer be read, so it is not reported, and the
	 * snapshot being prepared evaluates it again.</p>
	 *
	 * @param index the argument slot
	 * @return the constant value, or null if this snapshot resolved the slot without
	 *         evaluating its evaluable, or the value has been released since
	 */
	MemoryData getConstant(int index) {
		MemoryData constant = evaluatedConstant(index);
		return constant == null || !constant.isAvailable() ? null : constant;
	}

	/**
	 * Returns the value this snapshot evaluated for a constant argument slot, whether or not it
	 * has been released since.
	 *
	 * @param index the argument slot
	 * @return the value, or null if this snapshot resolved the slot without evaluating its evaluable
	 */
	private MemoryData evaluatedConstant(int index) {
		return kernelArgEvaluables[index] == null ? null : kernelArgs[index];
	}

	/**
	 * Destroys the values of the constant arguments, which this snapshot owns. The output and the
	 * values bound to positional arguments belong to the caller and are left alone. Every constant
	 * is attempted even if destroying an earlier one fails, as by {@link Try#runAll(Iterable)}.
	 */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>();

		for (int i = 0; i < kernelArgs.length; i++) {
			MemoryData constant = evaluatedConstant(i);
			if (constant != null) releases.add(constant::destroy);
		}

		Try.runAll(releases, Destroyable.super::destroy);
	}
}
