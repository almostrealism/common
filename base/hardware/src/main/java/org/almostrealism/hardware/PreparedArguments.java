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

import io.almostrealism.relation.Evaluable;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Immutable snapshot of the argument state a {@link ProcessDetailsFactory} prepared for one
 * combination of output and positional arguments.
 *
 * <p>A snapshot is either <em>complete</em> or <em>released</em>. A complete snapshot, the only
 * kind a preparation returns and an invocation is constructed from, has every argument slot fully
 * resolved: each slot holds either a pre-resolved {@link MemoryData}
 * ({@link #copyKernelArguments()}) or an {@link Evaluable} ({@link #getEvaluable(int)}); slots
 * whose argument variable is absent hold neither. A released snapshot, which
 * {@link #withoutConstants()} returns once the constant values of a complete one are released,
 * keeps only the evaluables; it never {@link #matches matches} an invocation, so the next
 * preparation starts from it, carrying its evaluables over and resolving every value again.
 * Because the snapshot is immutable, a construction that overlaps with the preparation of
 * different arguments (from another thread, or from an argument evaluation that reenters the same
 * operation) always observes consistent state.</p>
 *
 * <p>The snapshot refers to memory but owns none of it. The output and the values bound to the
 * arguments of the invocation belong to the caller. The values of constant arguments
 * ({@link #getConstants()}) belong to the factory, which evaluated them and destroys them once no
 * invocation reads them (see {@link io.almostrealism.lifecycle.SharedResources}).</p>
 *
 * @see ProcessDetailsFactory
 */
public class PreparedArguments {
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
	 * Whether an invocation can use this snapshot as it is. A snapshot whose constant values
	 * were released only carries its evaluables over to the next preparation.
	 */
	private final boolean complete;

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
		this(output, args, kernelSize, kernelArgs, kernelArgEvaluables, true);
	}

	/**
	 * Captures an argument snapshot.
	 *
	 * @param output Output {@link MemoryBank} the snapshot was prepared for; may be null
	 * @param args Positional arguments the snapshot was prepared for
	 * @param kernelSize Resolved kernel size for the invocation
	 * @param kernelArgs Pre-resolved {@link MemoryData} for each argument slot
	 * @param kernelArgEvaluables {@link Evaluable} for each argument slot that is not bound to the
	 *                            output or a positional argument, including those of constants
	 * @param complete whether every slot is resolved, so that an invocation may use it
	 */
	private PreparedArguments(MemoryBank output, Object args[], long kernelSize,
							  MemoryData kernelArgs[], Evaluable kernelArgEvaluables[],
							  boolean complete) {
		this.output = output;
		this.args = args;
		this.kernelSize = kernelSize;
		this.kernelArgs = kernelArgs;
		this.kernelArgEvaluables = kernelArgEvaluables;
		this.complete = complete;
	}

	/**
	 * Returns a snapshot that keeps the {@link #getEvaluable(int) evaluable} of every slot
	 * and no value: the start of the next preparation once the constant values of this one
	 * are released. It never {@link #matches matches} an invocation, so the next preparation
	 * binds every value again, carrying the evaluables over and evaluating each constant anew.
	 *
	 * @return the snapshot without values
	 */
	PreparedArguments withoutConstants() {
		return new PreparedArguments(output, args, kernelSize,
				new MemoryData[kernelArgs.length], kernelArgEvaluables, false);
	}

	/**
	 * Returns whether every slot of this snapshot is resolved, so that an invocation can be
	 * constructed from it as it is; a snapshot {@link #withoutConstants() without its constant
	 * values} must be prepared again first.
	 *
	 * @return false once the constant values of this snapshot have been released
	 */
	boolean isComplete() { return complete; }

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
	 * Returns true if this snapshot is {@link #isComplete() complete}, was prepared for exactly
	 * the given output and argument identities, and every constant it evaluated can still be
	 * read. A snapshot whose constant was released since has to be prepared again.
	 *
	 * @param output Output {@link MemoryBank} for the invocation being prepared
	 * @param args Positional arguments for the invocation being prepared
	 * @return True if this snapshot can be reused for the invocation
	 */
	boolean matches(MemoryBank output, Object args[]) {
		return complete && output == this.output &&
				Arrays.equals(args, this.args, (a, b) -> a == b ? 0 : 1) &&
				IntStream.range(0, kernelArgs.length)
						.allMatch(i -> getEvaluatedConstant(i) == null || getConstant(i) != null);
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
	 * Returns the value of a constant argument slot (see {@link #getEvaluatedConstant(int)}),
	 * provided it can still be read.
	 *
	 * @param index the argument slot
	 * @return the constant value, or null if this snapshot resolved the slot without
	 *         evaluating its evaluable, or the value has been released since
	 */
	MemoryData getConstant(int index) {
		MemoryData constant = getEvaluatedConstant(index);
		return constant == null || !constant.isAvailable() ? null : constant;
	}

	/**
	 * Returns the value this snapshot evaluated for a constant argument slot: the value of
	 * the slot's {@link #getEvaluable(int) evaluable}, which a snapshot carrying that
	 * evaluable over also carries over. A constant does not depend on the output or the
	 * arguments of an invocation, so a snapshot prepared for a different output or different
	 * arguments reuses it instead of evaluating it again, which would allocate a new copy of
	 * it on every invocation whose output changes.
	 *
	 * <p>The value is returned even when it has been destroyed since it was evaluated, so that
	 * the factory can tell one it released, which it evaluates again, from one that other code
	 * destroyed, which it reports (see
	 * {@link io.almostrealism.lifecycle.SharedResources#holdsAll}).</p>
	 *
	 * @param index the argument slot
	 * @return the value, or null if this snapshot resolved the slot without evaluating its evaluable
	 */
	MemoryData getEvaluatedConstant(int index) {
		return kernelArgEvaluables[index] == null ? null : kernelArgs[index];
	}

	/**
	 * Returns the values of every slot this snapshot resolved by evaluating a constant
	 * (see {@link #getEvaluatedConstant(int)}), which an invocation built from it reads.
	 *
	 * @return the constant values, in slot order
	 */
	List<MemoryData> getConstants() {
		return IntStream.range(0, kernelArgs.length).mapToObj(this::getEvaluatedConstant)
				.filter(Objects::nonNull).toList();
	}

	/**
	 * Returns the evaluable of every slot that has one (see {@link #getEvaluable(int)}),
	 * including the slots evaluated anew for each invocation.
	 *
	 * @return the evaluables, in slot order
	 */
	List<Evaluable> getEvaluables() {
		return Stream.of(kernelArgEvaluables).filter(Objects::nonNull).toList();
	}
}
