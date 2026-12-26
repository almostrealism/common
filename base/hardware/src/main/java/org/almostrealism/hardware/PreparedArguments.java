/*
 * Copyright 2025 Michael Murray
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

import io.almostrealism.relation.Evaluable;

import java.util.Arrays;

/**
 * Immutable snapshot of the argument state prepared for one combination of
 * output and positional arguments.
 *
 * <p>An instance is only created once every argument slot has been fully
 * resolved, so any consumer can rely on the invariant that each slot holds
 * either a pre-resolved {@link MemoryData} in {@link #kernelArgs} or an
 * {@link Evaluable} in {@link #kernelArgEvaluables} (slots whose argument
 * variable is absent hold the pre-resolved null). Because the snapshot is
 * immutable, a construction that overlaps with the preparation of different
 * arguments — from another thread, or from an argument evaluation that
 * reenters the same operation — always observes consistent state.</p>
 */
class PreparedArguments {
	/** The factory that prepared this snapshot, whose arguments the slots are. */
	private final ProcessDetailsFactory<?> factory;
	/** The output {@link MemoryBank} this snapshot was prepared for. */
	private final MemoryBank output;
	/** The positional arguments this snapshot was prepared for. */
	private final Object args[];
	/** Resolved kernel size (number of parallel work items). */
	private final long kernelSize;
	/** Pre-resolved {@link MemoryData} instances for each kernel argument slot. */
	private final MemoryData kernelArgs[];
	/** {@link Evaluable} instances for kernel arguments that could not be statically resolved. */
	private final Evaluable kernelArgEvaluables[];
	/** Arguments evaluated for the invocation by an {@link EvaluationPass}, or null if it is not part of one. */
	private final EvaluationPass.Argument results[];

	/**
	 * Captures an argument snapshot, along with any arguments that have been evaluated for it.
	 *
	 * @param factory Factory whose arguments were resolved
	 * @param output Output {@link MemoryBank} the snapshot was prepared for; may be null
	 * @param args Positional arguments the snapshot was prepared for
	 * @param kernelSize Resolved kernel size for the invocation
	 * @param kernelArgs Pre-resolved {@link MemoryData} for each argument slot
	 * @param kernelArgEvaluables {@link Evaluable} for each argument slot not covered by kernelArgs
	 * @param results Evaluated argument for each slot that has one, or null
	 */
	PreparedArguments(ProcessDetailsFactory<?> factory, MemoryBank output, Object args[],
					  long kernelSize, MemoryData kernelArgs[], Evaluable kernelArgEvaluables[],
					  EvaluationPass.Argument results[]) {
		this.factory = factory;
		this.output = output;
		this.args = args;
		this.kernelSize = kernelSize;
		this.kernelArgs = kernelArgs;
		this.kernelArgEvaluables = kernelArgEvaluables;
		this.results = results;
	}

	/**
	 * Returns this snapshot with the arguments an {@link EvaluationPass} has evaluated for the
	 * one invocation it was prepared for. Such a snapshot must not serve a later invocation.
	 *
	 * @param results the evaluated argument for each slot that has one, or null if there are none
	 * @return a snapshot whose construction reads the results instead of requesting them
	 */
	PreparedArguments withResults(EvaluationPass.Argument results[]) {
		return new PreparedArguments(factory, output, args, kernelSize, kernelArgs, kernelArgEvaluables, results);
	}

	/** Returns the factory that prepared this snapshot, the only one that may construct from it. */
	ProcessDetailsFactory<?> getFactory() { return factory; }

	/** Returns the output the invocation writes into, or null if it supplies none. */
	MemoryBank getOutput() { return output; }

	/** Returns the positional arguments this snapshot was prepared for. */
	Object[] getArgs() { return args; }

	/**
	 * Returns the {@link MemoryData} resolved for an argument slot when this snapshot was prepared.
	 *
	 * @param index the argument slot
	 * @return the resolved value, or null if the slot is left to its {@link #getEvaluable(int) evaluable}
	 */
	MemoryData getResolved(int index) { return kernelArgs[index]; }

	/**
	 * Returns the {@link Evaluable} for an argument slot that was not resolved from the output or
	 * an argument of the invocation.
	 *
	 * @param index the argument slot
	 * @return the slot's evaluable, or null if the slot refers to the output or an argument
	 */
	Evaluable getEvaluable(int index) { return kernelArgEvaluables[index]; }

	/** Returns whether this snapshot carries the arguments an {@link EvaluationPass} evaluated. */
	boolean hasResults() { return results != null; }

	/**
	 * Returns the argument an {@link EvaluationPass} evaluated for a slot.
	 *
	 * @param index the argument slot
	 * @return the evaluated argument, or null if the slot has none
	 * @see #isEvaluated(int)
	 */
	EvaluationPass.Argument getResult(int index) { return results == null ? null : results[index]; }

	/**
	 * Returns whether an argument slot was resolved when this snapshot was prepared.
	 *
	 * @param index the argument slot
	 * @return true if there is nothing to evaluate for the slot
	 */
	boolean isResolved(int index) { return kernelArgs[index] != null; }

	/**
	 * Returns whether an {@link EvaluationPass} has evaluated the argument for a slot.
	 *
	 * @param index the argument slot
	 * @return true if this snapshot holds a result for the slot
	 */
	boolean isEvaluated(int index) { return results != null && results[index] != null; }

	/**
	 * Returns whether the argument for a slot is evaluated into a destination of the kernel
	 * size, as opposed to one whose size its own evaluable determines, as the evaluable reports
	 * with {@link Evaluable#isSizedByReader()}.
	 *
	 * @param index the argument slot
	 * @return true if the destination has the kernel size
	 */
	boolean isSized(int index) { return kernelArgEvaluables[index].isSizedByReader(); }

	/** Returns the kernel size for the invocation. */
	int getKernelSize() { return Math.toIntExact(kernelSize); }

	/**
	 * Returns true if this snapshot was prepared for exactly the given output
	 * and argument identities.
	 *
	 * @param output Output {@link MemoryBank} for the invocation being prepared
	 * @param args Positional arguments for the invocation being prepared
	 * @return True if this snapshot can be reused for the invocation
	 */
	protected boolean matches(MemoryBank output, Object args[]) {
		return output == this.output &&
				Arrays.equals(args, this.args, (a, b) -> a == b ? 0 : 1);
	}

	/**
	 * Returns the value this snapshot evaluated for a constant argument slot: the value of
	 * the slot's evaluable, which every snapshot of the same factory shares until the factory is
	 * {@link ProcessDetailsFactory#reset() reset}. A constant does not depend on the output or the
	 * arguments of an invocation, so a snapshot prepared for a different output or different
	 * arguments reuses it instead of evaluating it again, which would allocate a new copy of
	 * it on every invocation whose output changes.
	 *
	 * @param index the argument slot
	 * @return the constant value, or null if this snapshot resolved the slot without
	 *         evaluating its evaluable
	 */
	protected MemoryData getConstant(int index) {
		// Known limitation: a constant destroyed since it was evaluated (e.g. by a Heap stage exit) is carried over rather than re-evaluated
		return kernelArgEvaluables[index] == null ? null : kernelArgs[index];
	}
}
