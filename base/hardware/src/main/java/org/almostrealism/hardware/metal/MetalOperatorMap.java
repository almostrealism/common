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

package org.almostrealism.hardware.metal;

import io.almostrealism.code.InstructionSet;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.HardwareOperatorMap;

/**
 * {@link InstructionSet} that maps kernel names to thread-local {@link MetalOperator} instances.
 *
 * <p>Wraps a compiled {@link MetalProgram} and provides thread-safe access to Metal kernel operators.</p>
 *
 * <h2>Basic Usage</h2>
 *
 * <pre>{@code
 * MetalOperatorMap map = new MetalOperatorMap(context, metadata, funcName, source, 1);
 * // Compiles Metal source during construction
 *
 * MetalOperator op = map.get("matmul", 3);  // 3 arguments
 * op.accept(args);
 *
 * // Thread-local: Each thread gets its own operator instance
 * }</pre>
 *
 * @see MetalOperator
 * @see MetalProgram
 * @see InstructionSet
 */
public class MetalOperatorMap extends HardwareOperatorMap<MetalProgram, MetalOperator> {
	/** The compute context providing the Metal device and command runner for kernel execution. */
	private final MetalComputeContext context;

	/**
	 * Creates a Metal operator map and compiles the Metal Shading Language source.
	 *
	 * @param ctx The {@link MetalComputeContext} for compilation and execution
	 * @param metadata Operation metadata for profiling and identification
	 * @param func Name of the kernel function in the source
	 * @param src Metal Shading Language source code
	 * @param laneCount The lanes the kernel assigns to each work item (see
	 *                  {@link io.almostrealism.scope.Scope#getLaneCount()}), the number the
	 *                  source was rendered for, at least 1; recorded by the
	 *                  {@link MetalProgram} (see {@link MetalProgram#getLaneCount()})
	 */
	public MetalOperatorMap(MetalComputeContext ctx, OperationMetadata metadata, String func, String src,
							int laneCount) {
		super(func, new MetalProgram(ctx, metadata, func, src, laneCount));
		this.context = ctx;
		init(metadata, src);
	}

	/**
	 * Compiles the Metal program.
	 *
	 * @param metadata Operation metadata
	 * @param src Metal Shading Language source code
	 * @throws RuntimeException if compilation fails
	 */
	protected void init(OperationMetadata metadata, String src) {
		if (MetalOperator.enableLog) {
			log("MetalOperatorMap: init " + metadata.getDisplayName());
		}

		if (MetalOperator.enableVerboseLog) {
			log("Source:");
			log(src);
		}

		RuntimeException ex = null;

		try {
			getProgram().compile();
		} catch (RuntimeException e) {
			ex = e;
		}

		if (ex != null) {
			if (MetalOperator.enableLog) {
				log("Error compiling:\n" + src);
			}

			throw ex;
		}
	}

	/**
	 * Creates a {@link MetalOperator} for the specified kernel and argument count. Each
	 * thread gets its own operator instance, cached per thread by {@link #get(String, int)}.
	 *
	 * @param program The compiled program
	 * @param key Operator key (typically the kernel name)
	 * @param argCount Number of buffer arguments expected by the kernel
	 * @return the new {@link MetalOperator}
	 */
	@Override
	protected MetalOperator createOperator(MetalProgram program, String key, int argCount) {
		return new MetalOperator(context, program, key, argCount);
	}

	/**
	 * Releases the compute pipeline state of an operator.
	 *
	 * @see MetalOperator#destroy()
	 */
	@Override
	protected void destroyOperator(MetalOperator operator) {
		operator.destroy();
	}

	/** Removes this instruction set from the context's cache. */
	@Override
	protected void destroyed() {
		context.destroyed(this);
	}
}
