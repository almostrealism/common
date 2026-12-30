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
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;

import java.util.Arrays;
import java.util.stream.IntStream;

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

	/**
	 * Returns the compiled kernel an {@link EvaluationPass} evaluates to provide an argument slot:
	 * the {@link ProcessDetailsFactory#getArgumentKernel(int) kernel} of the argument, unless the
	 * slot was resolved when this snapshot was prepared.
	 *
	 * @param index the argument slot
	 * @return the kernel, or null if a pass does not provide the slot
	 */
	AcceleratedComputationEvaluable<?> getKernel(int index) {
		return getResolved(index) == null ? factory.getArgumentKernel(index) : null;
	}

	/** Returns whether this snapshot carries the arguments an {@link EvaluationPass} evaluated. */
	boolean hasResults() { return results != null; }

	/**
	 * Delivers the arguments an {@link EvaluationPass} evaluated, if there are any, to the
	 * invocation this snapshot was prepared for, in the order of their slots.
	 *
	 * @param details the invocation
	 */
	void deliverResults(AcceleratedProcessDetails details) {
		if (results == null) return;

		for (int i = 0; i < results.length; i++) {
			if (results[i] != null) results[i].deliver(i, details);
		}
	}

	/** Returns the kernel size for the invocation. */
	int getKernelSize() { return Math.toIntExact(kernelSize); }

	/**
	 * Returns true if this snapshot was prepared for exactly the given output
	 * and argument identities, and every constant it evaluated still has its memory. A constant
	 * evaluated within a {@link org.almostrealism.hardware.mem.Heap} stage is destroyed with the
	 * stage, after which the arguments must be prepared again.
	 *
	 * @param output Output {@link MemoryBank} for the invocation being prepared
	 * @param args Positional arguments for the invocation being prepared
	 * @return True if this snapshot can be reused for the invocation
	 */
	protected boolean matches(MemoryBank output, Object args[]) {
		return output == this.output &&
				Arrays.equals(args, this.args, (a, b) -> a == b ? 0 : 1) &&
				IntStream.range(0, kernelArgs.length).noneMatch(this::isConstantDestroyed);
	}

	/**
	 * Returns the value this snapshot evaluated for a constant argument slot: the value of
	 * the slot's evaluable, which every snapshot of the same factory shares until the factory is
	 * {@link ProcessDetailsFactory#reset() reset}. A constant does not depend on the output or the
	 * arguments of an invocation, so a snapshot prepared for a different output or different
	 * arguments reuses it instead of evaluating it again, which would allocate a new copy of
	 * it on every invocation whose output changes. A constant that has been destroyed since it was
	 * evaluated is not returned, so that it is evaluated again.
	 *
	 * @param index the argument slot
	 * @return the constant value, or null if this snapshot resolved the slot without
	 *         evaluating its evaluable, or if the value has been destroyed
	 */
	protected MemoryData getConstant(int index) {
		return kernelArgEvaluables[index] == null || isConstantDestroyed(index) ? null : kernelArgs[index];
	}

	/**
	 * Returns whether an argument slot holds a constant this snapshot evaluated whose memory has
	 * been released since.
	 *
	 * @param index the argument slot
	 * @return true if the slot holds a destroyed constant
	 */
	private boolean isConstantDestroyed(int index) {
		return kernelArgEvaluables[index] != null && kernelArgs[index] != null && kernelArgs[index].isDestroyed();
	}
}
