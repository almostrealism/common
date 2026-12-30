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

package org.almostrealism.hardware;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

/**
 * Immutable snapshot of the argument state prepared for one combination of
 * output and positional arguments.
 *
 * <p>A snapshot is either <em>complete</em> or <em>released</em>. A complete snapshot,
 * the only kind a preparation returns and an invocation is constructed from, has every
 * argument slot fully resolved: each slot holds either a pre-resolved {@link MemoryData}
 * in {@link #kernelArgs} or an {@link Evaluable} in {@link #kernelArgEvaluables} (slots
 * whose argument variable is absent hold the pre-resolved null). A released snapshot,
 * which {@link #withoutConstants()} returns once the constant values of a complete one are
 * released, keeps only the evaluables; it never {@link #matches matches} an invocation, so
 * the next preparation starts from it, carrying its evaluables over and resolving every
 * value again. Because the snapshot is immutable, a construction that overlaps with the
 * preparation of different arguments — from another thread, or from an argument
 * evaluation that reenters the same operation — always observes consistent state.</p>
 */
class PreparedArguments {
	/** The output {@link MemoryBank} this snapshot was prepared for. */
	final MemoryBank output;
	/** The positional arguments this snapshot was prepared for. */
	final Object args[];
	/** Resolved kernel size (number of parallel work items). */
	final long kernelSize;
	/** Pre-resolved {@link MemoryData} instances for each kernel argument slot. */
	final MemoryData kernelArgs[];
	/** {@link Evaluable} instances for kernel arguments that could not be statically resolved. */
	final Evaluable kernelArgEvaluables[];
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
	 * @param kernelArgEvaluables {@link Evaluable} for each argument slot not covered by kernelArgs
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
	 * @param kernelArgEvaluables {@link Evaluable} for each argument slot not covered by kernelArgs
	 * @param complete whether every slot is resolved, so that an invocation may use it
	 */
	PreparedArguments(MemoryBank output, Object args[], long kernelSize,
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
	protected PreparedArguments withoutConstants() {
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
	protected boolean isComplete() {
		return complete;
	}

	/**
	 * Returns true if this snapshot was prepared for exactly the given output
	 * and argument identities.
	 *
	 * @param output Output {@link MemoryBank} for the invocation being prepared
	 * @param args Positional arguments for the invocation being prepared
	 * @return True if this snapshot can be reused for the invocation
	 */
	protected boolean matches(MemoryBank output, Object args[]) {
		return complete && output == this.output &&
				Arrays.equals(args, this.args, (a, b) -> a == b ? 0 : 1);
	}

	/**
	 * Returns the {@link Evaluable} this snapshot resolved an argument slot with. It does not
	 * depend on the output or the arguments of an invocation, so a snapshot prepared for a
	 * different output or different arguments carries it over instead of resolving it again.
	 *
	 * @param index the argument slot
	 * @return the evaluable, or null if the slot was resolved without one
	 */
	protected Evaluable getEvaluable(int index) {
		return kernelArgEvaluables[index];
	}

	/**
	 * Returns the value this snapshot evaluated for a constant argument slot: the value of
	 * the slot's {@link #getEvaluable(int) evaluable}, which a snapshot carrying that
	 * evaluable over also carries over. A constant does not depend on the output or the
	 * arguments of an invocation, so a snapshot prepared for a different output or different
	 * arguments reuses it instead of evaluating it again, which would allocate a new copy of
	 * it on every invocation whose output changes.
	 *
	 * <p>The value is returned even when a release on another thread has destroyed it since
	 * it was evaluated: {@link ProcessDetailsFactory#prepare} evaluates a value the factory no
	 * longer {@link io.almostrealism.lifecycle.SharedResources#holds holds} again instead of
	 * carrying it over, and an invocation does not bind it (see
	 * {@link io.almostrealism.lifecycle.SharedResources#holdsAll}).</p>
	 *
	 * @param index the argument slot
	 * @return the constant value, or null if this snapshot resolved the slot without
	 *         evaluating its evaluable
	 */
	protected MemoryData getConstant(int index) {
		return kernelArgEvaluables[index] == null ? null : kernelArgs[index];
	}

	/**
	 * Returns the values of every slot this snapshot resolved by evaluating a constant
	 * (see {@link #getConstant(int)}), which an invocation built from it reads.
	 *
	 * @return the constant values, in slot order
	 */
	protected List<MemoryData> getConstants() {
		return IntStream.range(0, kernelArgs.length).mapToObj(this::getConstant)
				.filter(Objects::nonNull).toList();
	}

	/**
	 * Asks the evaluable of every slot to {@link Memoizing#releaseMemoized() release} what
	 * it memoized while producing the slot's value, if it is {@link Memoizing}. This includes the
	 * slots evaluated anew for each invocation: such an argument is not constant itself, but
	 * the operation that computes it may have memoized constant arguments of its own. Every
	 * evaluable is asked even when releasing an earlier one fails, as by
	 * {@link Memoizing#releaseMemoized(Iterable)}.
	 */
	protected void releaseEvaluables() {
		Memoizing.releaseMemoized(Arrays.asList(kernelArgEvaluables));
	}
}
