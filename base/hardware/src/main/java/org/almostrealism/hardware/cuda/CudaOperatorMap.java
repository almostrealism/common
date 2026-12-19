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

package org.almostrealism.hardware.cuda;

import io.almostrealism.code.InstructionSet;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareOperatorMap;
import org.almostrealism.io.Console;

/**
 * The {@link InstructionSet} for one compiled {@link CudaProgram}.
 *
 * <p>The program is compiled once, when the map is created. Each thread receives its own
 * {@link CudaOperator} per key, since an operator carries per-dispatch state such as its
 * work size.</p>
 */
public class CudaOperatorMap extends HardwareOperatorMap<CudaProgram, CudaOperator> {
	/** The context the program belongs to. */
	private final CudaComputeContext context;

	/**
	 * Compiles the given source and creates the instruction set.
	 *
	 * @param context  the context to compile for
	 * @param metadata metadata describing the operation
	 * @param func     the kernel name
	 * @param src      the CUDA C++ source
	 * @throws org.almostrealism.hardware.HardwareException if compilation fails
	 */
	public CudaOperatorMap(CudaComputeContext context, OperationMetadata metadata, String func, String src) {
		super(func, new CudaProgram(context, metadata, func, src));
		this.context = context;

		if (CudaOperator.enableVerboseLog) {
			log("Source:");
			log(src);
		}

		getProgram().compile();
	}

	@Override
	protected CudaOperator createOperator(CudaProgram program, String key, int argCount) {
		return new CudaOperator(context, program, key, argCount);
	}

	/** Removes this instruction set from the context's cache. */
	@Override
	protected void destroyed() {
		context.destroyed(this);
	}

	@Override
	public Console console() { return Hardware.console; }
}
