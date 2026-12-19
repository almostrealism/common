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
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
public class MetalOperatorMap implements InstructionSet, ConsoleFeatures {
	/** The compute context providing the Metal device and command runner for kernel execution. */
	private MetalComputeContext context;
	/** The name of the kernel function this instruction set was compiled for. */
	private final String name;
	/** The compiled Metal program (MSL) containing the kernel function used by all operators in this map. */
	private MetalProgram prog;

	/** Thread-local map from function name to operator, one per thread to avoid contention. */
	private ThreadLocal<Map<String, MetalOperator>> operators;
	/** Master list of all operators ever created by this instruction set, used for cleanup. */
	private List<MetalOperator> allOperators;

	/**
	 * Creates a Metal operator map and compiles the Metal Shading Language source.
	 *
	 * @param ctx The {@link MetalComputeContext} for compilation and execution
	 * @param metadata Operation metadata for profiling and identification
	 * @param func Name of the kernel function in the source
	 * @param src Metal Shading Language source code
	 * @param laneCount The lanes the kernel assigns to each work item (see
	 *                  {@link io.almostrealism.scope.Scope#getLaneCount()}), the number the
	 *                  source was rendered for, at least 1
	 */
	public MetalOperatorMap(MetalComputeContext ctx, OperationMetadata metadata, String func, String src,
							int laneCount) {
		this.context = ctx;
		this.name = func;
		this.operators = new ThreadLocal<>();
		this.allOperators = new ArrayList<>();
		init(metadata, func, src, laneCount);
	}

	/**
	 * Initializes and compiles the Metal program.
	 *
	 * @param metadata Operation metadata
	 * @param func Kernel function name
	 * @param src Metal Shading Language source code
	 * @param laneCount The lanes the kernel assigns to each work item, recorded by the
	 *                  {@link MetalProgram} (see {@link MetalProgram#getLaneCount()})
	 * @throws RuntimeException if compilation fails
	 */
	protected void init(OperationMetadata metadata, String func, String src, int laneCount) {
		if (MetalOperator.enableLog) {
			log("MetalOperatorMap: init " + metadata.getDisplayName());
		}

		if (MetalOperator.enableVerboseLog) {
			log("Source:");
			log(src);
		}

		prog = new MetalProgram(context, metadata, func, src, laneCount);

		RuntimeException ex = null;

		try {
			prog.compile();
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
	 * Returns a thread-local {@link MetalOperator} for the specified kernel and argument count.
	 *
	 * <p>Each thread gets its own operator instance for thread-safe execution. Operators
	 * are cached per thread.</p>
	 *
	 * @param key Operator key (typically the kernel name)
	 * @param argCount Number of buffer arguments expected by the kernel
	 * @return Thread-local {@link MetalOperator} instance
	 */
	@Override
	public MetalOperator get(String key, int argCount) {
		Map<String, MetalOperator> ops = operators.get();

		if (ops == null) {
			ops = new HashMap<>();
			operators.set(ops);
		}

		if (!ops.containsKey(key)) {
			MetalOperator op = new MetalOperator(context, prog, key, argCount);
			ops.put(key, op);
			allOperators.add(op);
		}

		return ops.get(key);
	}

	/**
	 * Checks if this operator map has been destroyed.
	 *
	 * @return True if {@link #destroy()} has been called
	 */
	@Override
	public boolean isDestroyed() {
		return operators == null;
	}

	/**
	 * Release the {@link MetalProgram} and the {@link ThreadLocal}
	 * that stores the {@link MetalOperator}s, destroying all
	 * {@link MetalOperator}s in the process.
	 *
	 * @see  MetalProgram#destroy()
	 * @see  MetalOperator#destroy()
	 */
	@Override
	public synchronized void destroy() {
		boolean released = prog != null;

		if (released) {
			prog.destroy();
			prog = null;
		}

		if (operators != null) {
			operators.remove();
			operators = null;
		}

		if (allOperators != null) {
			allOperators.forEach(MetalOperator::destroy);
			allOperators = null;
		}

		if (released) {
			context.destroyed(this);
		}
	}

	/** Returns the name of the kernel function this instruction set was compiled for. */
	public String getName() { return name; }
}
