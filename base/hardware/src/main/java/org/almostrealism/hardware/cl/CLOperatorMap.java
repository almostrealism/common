/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.hardware.cl;

import io.almostrealism.code.InstructionSet;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.CompilationInterruptedException;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.HardwareOperatorMap;
import org.almostrealism.hardware.profile.RunData;
import org.jocl.CLException;
import org.jocl.cl_program;

import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * {@link InstructionSet} implementation that maps kernel names to {@link CLOperator} instances.
 *
 * <p>{@link CLOperatorMap} wraps a compiled OpenCL {@link cl_program} and provides thread-local
 * access to {@link CLOperator} instances for each kernel function.</p>
 *
 * <h2>Basic Usage</h2>
 *
 * <pre>{@code
 * CLOperatorMap map = new CLOperatorMap(context, metadata, source, profile);
 * // Compiles source to cl_program during construction
 *
 * // Get operator for kernel function
 * CLOperator matmul = map.get("matmul", 3);  // 3 arguments
 * matmul.accept(args);
 *
 * // Thread-local operators
 * // Each thread gets its own CLOperator instance
 * }</pre>
 *
 * <h2>Thread-Local Operators</h2>
 *
 * <p>Operators are stored per-thread to avoid synchronization:</p>
 *
 * <pre>{@code
 * // Thread A
 * CLOperator op1 = map.get("kernel");  // Creates new operator
 * op1.accept(args);
 *
 * // Thread B (concurrent)
 * CLOperator op2 = map.get("kernel");  // Creates separate operator
 * op2.accept(args);  // No synchronization needed
 * }</pre>
 *
 * <h2>Exception Processing</h2>
 *
 * <p>Converts {@link CLException} to {@link HardwareException} with source context:</p>
 *
 * <pre>{@code
 * // When kernel creation fails:
 * throw new HardwareException(
 *     "\"invalidKernel\" is not a valid kernel name",
 *     clException,
 *     prog.getSource());  // Includes full source for debugging
 * }</pre>
 *
 * @see CLOperator
 * @see CLProgram
 * @see InstructionSet
 */
public class CLOperatorMap extends HardwareOperatorMap<CLProgram, CLOperator>
		implements BiFunction<String, CLException, HardwareException> {
	/** The compute context for OpenCL operations. */
	private final CLComputeContext context;

	/** Consumer for recording execution timing data. */
	private final Consumer<RunData> profile;

	/**
	 * Creates a new CLOperatorMap from OpenCL source code.
	 *
	 * @param ctx       the compute context for OpenCL operations
	 * @param metadata  metadata describing the operation
	 * @param src       the OpenCL C source code to compile
	 * @param profile   consumer for recording execution timing, or null to skip profiling
	 */
	public CLOperatorMap(CLComputeContext ctx, OperationMetadata metadata, String src, Consumer<RunData> profile) {
		super(metadata.getDisplayName());
		this.context = ctx;
		this.profile = profile;
		init(metadata, src);
	}

	/**
	 * Compiles the OpenCL source code and creates the program.
	 *
	 * <p>If the calling thread has been interrupted, no {@link cl_program} is created and a
	 * {@link CompilationInterruptedException} is thrown with the interrupt status left set.
	 * If the build fails for any other reason, this map is {@link #destroy() destroyed} before
	 * the failure is rethrown, releasing the program that was created for the build (see
	 * {@link #createProgram(OperationMetadata, String)}), so a failed build does not leak a
	 * native program. This happens only once {@link CLProgram#compile()} has returned, so no
	 * build is outstanding against the program and releasing it cannot race with the
	 * compiler.</p>
	 *
	 * @param metadata  metadata describing the operation
	 * @param src       the OpenCL C source code to compile
	 * @throws CompilationInterruptedException if the calling thread is interrupted
	 * @throws RuntimeException if compilation fails
	 */
	protected void init(OperationMetadata metadata, String src) {
		CompilationInterruptedException.throwIfInterrupted(metadata.getDisplayName());

		if (CLOperator.enableLog) {
			log("HardwareOperatorMap: init " + metadata.getDisplayName());
		}

		if (src.length() > 100000) {
			warn("CLOperatorMap source length is " + src.length() + " characters");
		}

		if (CLOperator.enableVerboseLog) {
			log("Source:");
			log(src);
		}

		setProgram(createProgram(metadata, src));

		try {
			getProgram().compile();
		} catch (RuntimeException e) {
			if (CLOperator.enableLog) {
				log("Error compiling:\n" + src);
			}

			destroy();
			throw e;
		}
	}

	/**
	 * Creates the (not yet built) {@link CLProgram} this map compiles and owns. Called by
	 * {@link #init(OperationMetadata, String)} only after the interrupt check has passed,
	 * so no program is created for a cancelled compilation.
	 *
	 * @param metadata  metadata describing the operation
	 * @param src       the OpenCL C source code of the program
	 * @return the new program, owned by this map
	 */
	protected CLProgram createProgram(OperationMetadata metadata, String src) {
		return CLProgram.create(context, metadata, src);
	}

	/**
	 * Returns the operator for the specified kernel function with the default argument count of 2.
	 *
	 * @param key  the kernel function name
	 * @return the CLOperator for executing the kernel
	 */
	@Override
	public CLOperator get(String key) {
		return get(key, 2);
	}

	/**
	 * Creates the operator that dispatches the specified kernel function. Its OpenCL failures
	 * are converted by {@link #apply(String, CLException)}.
	 *
	 * @param key       the kernel function name
	 * @param argCount  the number of arguments the kernel expects
	 * @return the new operator
	 */
	@Override
	protected CLOperator createOperator(String key, int argCount) {
		return new CLOperator(context, getProgram(), key, argCount, profile, this);
	}

	/**
	 * Converts a CLException to a HardwareException with source context information.
	 *
	 * @param name  the kernel function name that caused the exception
	 * @param e     the original OpenCL exception
	 * @return a HardwareException containing error details and source code for debugging, or one
	 *         that names the destruction of this map as the reason if it has been destroyed
	 */
	@Override
	public HardwareException apply(String name, CLException e) {
		CLProgram program = getProgram();

		if (program == null) {
			return new HardwareException("\"" + name + "\" belongs to a destroyed instruction set", e);
		} else if ("CL_INVALID_KERNEL_NAME".equals(e.getMessage())) {
			return new HardwareException("\"" + name + "\" is not a valid kernel name", e, program.getSource());
		} else {
			return new HardwareException(e.getMessage(), e, program.getSource());
		}
	}

	/**
	 * Releases the kernel of an operator.
	 *
	 * @see CLOperator#destroy()
	 */
	@Override
	protected void destroyOperator(CLOperator operator) {
		operator.destroy();
	}

	/** Removes this instruction set from the context that compiled it. */
	@Override
	protected void destroyed() {
		context.destroyed(this);
	}
}
