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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.HostKernelExecution;
import org.almostrealism.hardware.MemoryData;

import java.util.List;

/**
 * One dispatchable use of a {@link JavaInstructionSet}. It is a peer of the JNI backend's
 * execution: {@link HostKernelExecution} splits a dispatch across workers in the same way for
 * both, and each worker here runs the interpreted entry function for its share of the kernel's
 * parallel index, in a {@link JavaFrame} of its own.
 *
 * <p>Arguments are accepted only in the memory of the context's {@link JVMMemoryProvider}; the
 * framework moves any argument held elsewhere into that memory before the kernel runs, and
 * back again afterwards when the argument is written.</p>
 */
public class JavaExecution extends HostKernelExecution {
	/** The program this execution runs. */
	private final JavaInstructionSet instructions;

	/** The number of arguments the kernel receives. */
	private final int argCount;

	/**
	 * Creates an execution of a program.
	 *
	 * @param instructions the program
	 * @param argCount     the number of arguments the kernel receives
	 */
	JavaExecution(JavaInstructionSet instructions, int argCount) {
		this.instructions = instructions;
		this.argCount = argCount;
	}

	@Override
	protected String getHardwareName() { return "JAVA"; }

	@Override
	public String getName() {
		return instructions.getFunction().getName() + "(execution " + getId() + ")";
	}

	@Override
	public OperationMetadata getMetadata() { return instructions.getMetadata(); }

	/** Returns {@code false}; the kernel runs on the host. */
	@Override
	public boolean isGPU() { return false; }

	@Override
	protected int getArgCount() { return argCount; }

	@Override
	protected int getParallelism() { return instructions.getParallelism(); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>The arguments are bound to a new frame of the entry function (see
	 * {@link JavaFunction#newFrame(MemoryData[], JVMMemoryProvider)}); the function then runs
	 * once for each index of this worker.</p>
	 */
	@Override
	protected void apply(long globalId, long workSize, MemoryData[] data) {
		JavaFunction function = instructions.getFunction();
		JavaFrame frame = function.newFrame(data, instructions.getMemoryProvider());

		int step = getParallelism();
		for (long id = globalId; id < workSize; id += step) {
			frame.start(id);
			function.run(frame);
		}
	}

	@Override
	public List<MemoryProvider<? extends Memory>> getSupportedMemory() {
		return List.of(instructions.getMemoryProvider());
	}
}
