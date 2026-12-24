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

package org.almostrealism.hardware.jvm;

import io.almostrealism.code.Execution;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.profile.OperationMetadata;

/**
 * The {@link InstructionSet} the {@link JavaComputeContext} delivers for a scope: the function
 * the kernel enters, with every function it calls already built, and the memory provider whose
 * storage the kernel reads and writes. Each {@link #get(String, int) execution} it hands out
 * runs that function over the kernel's parallel index.
 */
class JavaInstructionSet implements InstructionSet {
	/** The context that delivered this program. */
	private final JavaComputeContext context;

	/** The function the kernel enters. */
	private final JavaFunction function;

	/** The metadata of the scope this program was built from. */
	private final OperationMetadata metadata;

	/** The number of workers a dispatch is split across, at most. */
	private final int parallelism;

	/**
	 * Creates the program for a delivered scope.
	 *
	 * @param context     the context that delivered it
	 * @param function    the function the kernel enters
	 * @param metadata    the metadata of the scope
	 * @param parallelism the number of workers a dispatch is split across, at most
	 */
	JavaInstructionSet(JavaComputeContext context, JavaFunction function,
					   OperationMetadata metadata, int parallelism) {
		this.context = context;
		this.function = function;
		this.metadata = metadata;
		this.parallelism = parallelism;
	}

	/**
	 * Returns the memory provider whose storage this program reads and writes: that of the data
	 * context of the compute context that delivered it.
	 *
	 * @return the memory provider
	 */
	JVMMemoryProvider getMemoryProvider() { return context.getDataContext().getMemoryProvider(); }

	/**
	 * Returns the function the kernel enters.
	 *
	 * @return the entry function
	 */
	JavaFunction getFunction() { return function; }

	/**
	 * Returns the metadata of the scope this program was built from.
	 *
	 * @return the metadata
	 */
	OperationMetadata getMetadata() { return metadata; }

	/**
	 * Returns the number of workers a dispatch is split across, at most.
	 *
	 * @return the parallelism
	 */
	int getParallelism() { return parallelism; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>A delivered scope has a single entry point, so the function name is not consulted.</p>
	 */
	@Override
	public Execution get(String function, int argCount) {
		return new JavaExecution(this, argCount);
	}

	/** Returns {@code false}; the program holds no native resources. */
	@Override
	public boolean isDestroyed() { return false; }
}
