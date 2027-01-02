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

import io.almostrealism.code.Accessibility;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.code.Memory;
import io.almostrealism.code.Precision;
import io.almostrealism.error.Try;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.ScopeEncoder;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.hardware.profile.ProfileData;
import org.almostrealism.hardware.profile.RunData;
import org.almostrealism.io.ConsoleFeatures;
import org.jocl.CL;
import org.jocl.CLException;
import org.jocl.Pointer;
import org.jocl.Sizeof;
import org.jocl.cl_command_queue;
import org.jocl.cl_context;
import org.jocl.cl_device_id;
import org.jocl.cl_event;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * {@link io.almostrealism.code.ComputeContext} implementation for OpenCL kernel compilation and execution.
 *
 * <p>{@link CLComputeContext} manages OpenCL resources including command queues, kernel compilation,
 * and execution profiling. It compiles {@link Scope} instances into OpenCL kernels and manages their
 * execution lifecycle.</p>
 *
 * <h2>Basic Usage</h2>
 *
 * <pre>{@code
 * CLDataContext dataContext = ...;
 * cl_context ctx = ...;
 * CLComputeContext computeContext = new CLComputeContext(dataContext, ctx);
 * computeContext.init(mainDevice, kernelDevice, true);  // Enable profiling
 *
 * // Compile scope to OpenCL kernels
 * Scope<Matrix> scope = operation.getScope(computeContext);
 * InstructionSet instructions = computeContext.deliver(scope);
 *
 * // Execute compiled kernel
 * Operator op = instructions.get("functionName");
 * op.accept(args);
 * }</pre>
 *
 * <h2>Command Queue Management</h2>
 *
 * <p>Maintains multiple command queues for different operations:</p>
 *
 * <pre>{@code
 * // Main queue: General operations and memory transfers
 * cl_command_queue main = computeContext.getClQueue();
 *
 * // Fast queue: Specialized fast path (if enabled)
 * cl_command_queue fast = computeContext.getFastClQueue();
 *
 * // Kernel queue: Dedicated GPU kernel execution (if available)
 * cl_command_queue kernel = computeContext.getKernelClQueue();
 *
 * // Dynamic queue selection based on work size
 * cl_command_queue selected = computeContext.getClQueue(isKernelOp);
 * }</pre>
 *
 * <h2>Scope Compilation</h2>
 *
 * <p>Compiles {@link Scope} to OpenCL C code:</p>
 *
 * <pre>{@code
 * @Override
 * public InstructionSet deliver(Scope scope) {
 *     StringBuilder buf = new StringBuilder();
 *
 *     // Add FP64 pragma if needed
 *     if (enableFp64) buf.append("#pragma OPENCL EXTENSION cl_khr_fp64 : enable\n");
 *
 *     // Encode scope to OpenCL C
 *     ScopeEncoder enc = new ScopeEncoder(
 *         p -> new OpenCLPrintWriter(p, precision),
 *         Accessibility.EXTERNAL);
 *     buf.append(enc.apply(scope));
 *
 *     // Compile to an operator map this context owns
 *     return compile(scope.getMetadata(), buf.toString(), scope.getName());
 * }
 * }</pre>
 *
 * <h2>Profiling Support</h2>
 *
 * <p>Tracks kernel execution time when profiling is enabled:</p>
 *
 * <pre>{@code
 * // Initialize with profiling
 * computeContext.init(device, null, true);  // profiling = true
 *
 * // Execution automatically records timing
 * op.accept(args);  // Timing added to ProfileData
 *
 * // View profiling results
 * computeContext.logProfiles();
 * // Output:
 * //   Top Total Durations:
 * //     - matmul: 45.2ms (1000 runs, avg 45.2us)
 * //     - add: 12.3ms (5000 runs, avg 2.46us)
 * }</pre>
 *
 * <h2>Event Processing</h2>
 *
 * <p>Waits for OpenCL events and extracts profiling data:</p>
 *
 * <pre>{@code
 * cl_event event = new cl_event();
 * CL.clEnqueueNDRangeKernel(..., event);
 *
 * processEvent(event, profile);
 * // -> clWaitForEvents(event)
 * // -> Extract CL_PROFILING_COMMAND_START/END
 * // -> profile.accept(new RunData(duration))
 * // -> clReleaseEvent(event)
 * }</pre>
 *
 * <h2>Multi-Queue Mode</h2>
 *
 * <p>Optional fast queue for performance optimization (experimental):</p>
 *
 * <pre>{@code
 * // Enable fast queue (off by default due to consistency issues)
 * CLComputeContext.enableFastQueue = true;
 *
 * // Creates separate queue for certain operations
 * if (enableFastQueue) {
 *     fastQueue = CL.clCreateCommandQueue(ctx, device, flags, null);
 * }
 *
 * // WARNING: kernels may behave differently depending on whether their arguments
 * // were read back first; see enableFastQueue
 * }</pre>
 *
 * <h2>FP64 Extension</h2>
 *
 * <p>Automatically adds OpenCL FP64 extension pragma:</p>
 *
 * <pre>{@code
 * // When precision is FP64
 * String code = computeContext.deliver(scope);
 * // Prepends: #pragma OPENCL EXTENSION cl_khr_fp64 : enable
 * }</pre>
 *
 * <h2>Profile Reporting</h2>
 *
 * <p>Detailed profiling statistics:</p>
 *
 * <pre>{@code
 * computeContext.logProfiles();
 * // Output:
 * // Profiler Results:
 * //   Top Total Durations:
 * //     - conv2d: 1.23s (100 runs, avg 12.3ms, stddev 2.1ms)
 * //     - matmul: 450ms (500 runs, avg 900us, stddev 150us)
 * //   Top Execution Count:
 * //     - add: 10000 runs, total 50ms
 * //     - multiply: 8000 runs, total 40ms
 * }</pre>
 *
 * <h2>Lifecycle Management</h2>
 *
 * <pre>{@code
 * CLComputeContext context = new CLComputeContext(dc, ctx);
 * context.init(mainDevice, kernelDevice, profiling);
 *
 * try {
 *     // Compile and execute kernels
 * } finally {
 *     context.destroy();
 *     // -> Logs profiling results (if enabled)
 *     // -> Destroys all instruction sets
 *     // -> Releases command queues
 * }
 * }</pre>
 *
 * @see CLDataContext
 * @see CLOperatorMap
 * @see CLOperator
 */
public class CLComputeContext extends AbstractComputeContext<CLDataContext> implements ConsoleFeatures {
	/**
	 * Enables creation of a separate fast command queue for certain operations.
	 *
	 * <p><strong>Warning:</strong> Using multiple queues by enabling this flag appears to cause
	 * hard-to-identify issues wherein kernel functions behave totally differently depending
	 * on whether kernel arguments have been retrieved using {@link CLMemoryProvider#toArray(Memory, int)}
	 * before the kernel is invoked. Disabled by default due to these consistency issues.</p>
	 */
	public static boolean enableFastQueue = false;

	/** OpenCL pragma enabling the {@code cl_khr_fp64} extension every FP64 program needs. */
	public static final String FP64_PRAGMA = "#pragma OPENCL EXTENSION cl_khr_fp64 : enable\n";

	/**
	 * OpenCL pragma enabling {@code cl_khr_int64_base_atomics}, for the 64-bit compare-and-swap
	 * that {@link OpenCLLanguageOperations#atomicAccumulation(String, String)} renders at FP64.
	 * It is added only to an FP64 program whose scope {@link Scope#containsAtomicUpdate()
	 * contains an atomic update}, so a device without the extension still compiles every other
	 * FP64 program and rejects only the kernels that need it.
	 */
	public static final String INT64_ATOMICS_PRAGMA = "#pragma OPENCL EXTENSION cl_khr_int64_base_atomics : enable\n";

	/** Whether FP64 double precision is enabled for this context. */
	private boolean enableFp64;

	/** The underlying OpenCL context handle. */
	private cl_context ctx;

	/** The main OpenCL command queue for general operations. */
	private cl_command_queue queue;

	/** Optional fast command queue for performance optimization (experimental). */
	private cl_command_queue fastQueue;

	/** Optional dedicated command queue for kernel execution on GPU. */
	private cl_command_queue kernelQueue;

	/** Whether profiling is enabled for timing measurements. */
	private boolean profiling;

	/**
	 * Map of profile names to their collected profiling data. Concurrent, because compilations on
	 * several threads may add to it while {@link #destroy()} logs it.
	 */
	private final Map<String, ProfileData> profiles;

	/**
	 * Loader for manually-authored .cl kernel source files (deprecated). Its instruction sets
	 * belong to this context, and {@link #destroy()} drops it so that they do not stay reachable
	 * through a destroyed context.
	 */
	private volatile CLOperatorSources functions;

	/**
	 * The instruction sets created by this context and not yet destroyed, for cleanup. One may be
	 * destroyed by a thread other than the one that compiled it, so access is synchronized on
	 * the list.
	 */
	private final List<CLOperatorMap> instructionSets;

	/**
	 * Creates a new OpenCL compute context for kernel compilation and execution.
	 *
	 * @param dc   the data context providing memory management and precision settings
	 * @param ctx  the OpenCL context handle for resource allocation
	 */
	public CLComputeContext(CLDataContext dc, cl_context ctx) {
		super(dc);
		this.enableFp64 = dc.getPrecision() == Precision.FP64;
		this.ctx = ctx;
		this.instructionSets = new ArrayList<>();
		this.profiles = new ConcurrentHashMap<>();
	}

	/**
	 * Initializes the OpenCL command queues for this compute context.
	 * Creates the main queue, and optionally creates fast and kernel queues
	 * if enabled or if a separate kernel device is provided.
	 *
	 * @param mainDevice    the primary OpenCL device for general operations
	 * @param kernelDevice  optional dedicated device for kernel execution, or null to use main device
	 * @param profiling     true to enable profiling on command queues for timing information
	 */
	protected void init(cl_device_id mainDevice, cl_device_id kernelDevice, boolean profiling) {
		if (queue != null) return;

		this.profiling = profiling;

		queue = CL.clCreateCommandQueue(ctx, mainDevice, profiling ? CL.CL_QUEUE_PROFILING_ENABLE : 0, null);
		if (Hardware.enableVerbose) log("Hardware[CL]: OpenCL command queue initialized");

		if (enableFastQueue) {
			fastQueue = CL.clCreateCommandQueue(ctx, mainDevice, profiling ? CL.CL_QUEUE_PROFILING_ENABLE : 0, null);
			if (Hardware.enableVerbose)
				log("Hardware[CL]: OpenCL fast command queue initialized");
		}

		if (kernelDevice != null) {
			kernelQueue = CL.clCreateCommandQueue(ctx, kernelDevice, profiling ? CL.CL_QUEUE_PROFILING_ENABLE : 0, null);
			if (Hardware.enableVerbose)
				log("Hardware[CL]: OpenCL kernel command queue initialized");
		}
	}

	/** Returns the OpenCL language operations for code generation. */
	@Override
	public LanguageOperations getLanguage() {
		return new OpenCLLanguageOperations(getDataContext().getPrecision());
	}

	/**
	 * Returns the shared operator sources for this context, initializing if needed.
	 *
	 * <p>The loader's programs are compiled by {@link #compile(OperationMetadata, String, String)},
	 * so they belong to this context. {@link #destroy()} marks this context destroyed before it
	 * destroys the loader's programs and drops the loader, so a destroyed context never hands out
	 * a loader: one published concurrently with destruction is dropped here, and the call fails
	 * instead of returning a loader whose programs have been released.</p>
	 *
	 * <p>The data context is kept alive from before this context's monitor is taken, so a thread
	 * that holds the monitor never waits for {@link CLDataContext#destroy()}. Were the monitor taken
	 * first, a thread already inside a compute-context scope could wait here for a thread that waits
	 * for a destruction that waits for that scope.</p>
	 *
	 * @return the CLOperatorSources instance
	 * @throws IllegalStateException if this context or its data context is destroyed before the
	 *                               loader is returned
	 * @deprecated Use {@link #deliver(Scope)} instead for scope compilation
	 */
	@Deprecated
	public CLOperatorSources getFunctions() {
		return getDataContext().whileAlive("load kernel sources with", () -> {
			synchronized (this) {
				CLOperatorSources sources = functions;

				if (sources == null) {
					sources = new CLOperatorSources();
					sources.init(this);
					functions = sources;
				}

				if (isDestroyed()) {
					functions = null;
					throw refused("load kernel sources");
				}

				return sources;
			}
		});
	}

	/**
	 * Compiles a scope to OpenCL C code and creates an instruction set for execution.
	 * Adds the {@link #programPragmas(Scope, boolean) pragmas} the program needs.
	 *
	 * <p>Rendering the source uses no OpenCL resource; the program is created by
	 * {@link #compile(OperationMetadata, String, String)}, which refuses when this context or
	 * its data context has been destroyed.</p>
	 *
	 * @param scope  the scope containing the computation graph to compile
	 * @return an instruction set containing the compiled OpenCL kernels
	 * @throws IllegalStateException if this context or its data context is destroyed before
	 *                               the program is compiled
	 */
	@Override
	public InstructionSet deliver(Scope scope) {
		long start = System.nanoTime();
		StringBuilder buf = new StringBuilder();

		try {
			buf.append(programPragmas(scope, enableFp64));

			ScopeEncoder enc = new ScopeEncoder(
					p -> new OpenCLPrintWriter(p, getDataContext().getPrecision()),
					Accessibility.EXTERNAL);
			buf.append(enc.apply(scope));

			return compile(scope.getMetadata(), buf.toString(), scope.getName());
		} finally {
			recordCompilation(scope, buf::toString, System.nanoTime() - start);
		}
	}

	/**
	 * Compiles OpenCL C source to an instruction set that this context owns: {@link #destroy()}
	 * releases it, unless it is destroyed first. Every instruction set of this context is created
	 * here, whether its source was generated from a {@link Scope} or loaded by
	 * {@link CLOperatorSources}.
	 *
	 * <p>A destroyed context creates no program. Compilation runs while the {@link CLDataContext}
	 * is kept alive by {@code CLDataContext.whileAlive}, so the
	 * OpenCL context it compiles against is not released underneath it: the destruction of the
	 * data context waits for it, and then destroys this context with the new instruction set.
	 * This context itself may still be destroyed directly during compilation, so it is marked
	 * destroyed before {@link #destroy()} copies the list of instruction sets, and a new one is
	 * either in that copy or destroyed here.</p>
	 *
	 * <p>{@link #destroy()} takes no lock that a caller of this method may hold while it
	 * compiles: {@link CLDataContext#destroy()} destroys its compute contexts while it holds the
	 * write side of the lock compilation holds the read side of, so such a lock would make the
	 * two wait for each other.</p>
	 *
	 * @param metadata    metadata describing the operation
	 * @param src         the OpenCL C source code
	 * @param profileName the {@link #profileFor(String) profile} to record execution timing
	 *                    under, or null to skip profiling
	 * @return the compiled instruction set
	 * @throws IllegalStateException if this context or its data context was destroyed, in which
	 *                               case any new instruction set has been destroyed
	 */
	CLOperatorMap compile(OperationMetadata metadata, String src, String profileName) {
		String name = metadata.getDisplayName();

		return getDataContext().whileAlive("compile " + name + " with", () -> {
			if (isDestroyed()) throw refused("compile " + name);

			Consumer<RunData> profile = profileName == null ? null : profileFor(profileName);
			CLOperatorMap instructions = new CLOperatorMap(this, metadata, src, profile);

			synchronized (instructionSets) {
				if (!isDestroyed()) {
					instructionSets.add(instructions);
					return instructions;
				}
			}

			instructions.destroy();
			throw refused("compile " + name);
		});
	}

	/**
	 * Returns the failure to report when this context is asked to do something that needs it
	 * alive after its destruction.
	 *
	 * @param action what was asked, as it reads in "Cannot <i>action</i>"
	 * @return the failure to throw
	 */
	private IllegalStateException refused(String action) {
		return new IllegalStateException("Cannot " + action +
				" because the compute context has been destroyed");
	}

	/**
	 * Returns the extension pragmas an OpenCL program compiled from the given scope needs: none
	 * at single precision; at double precision the {@link #FP64_PRAGMA FP64 pragma}, followed by
	 * the {@link #INT64_ATOMICS_PRAGMA 64-bit atomics pragma} when the scope
	 * {@link Scope#containsAtomicUpdate() contains an atomic update}.
	 *
	 * @param scope the scope the program is compiled from
	 * @param fp64  whether the program computes in double precision
	 * @return the pragmas to place at the start of the program, possibly empty
	 */
	public static String programPragmas(Scope<?> scope, boolean fp64) {
		if (!fp64) return "";
		return scope.containsAtomicUpdate() ? FP64_PRAGMA + INT64_ATOMICS_PRAGMA : FP64_PRAGMA;
	}

	/** Returns true if the underlying OpenCL device is a CPU. */
	@Override
	public boolean isCPU() { return getDataContext().isCPU(); }

	/** Returns true if profiling is enabled on the command queues. */
	@Override
	public boolean isProfiling() { return profiling; }

	/**
	 * Returns the underlying OpenCL context handle.
	 *
	 * @return the OpenCL context
	 */
	protected cl_context getCLContext() {
		return ctx;
	}

	/**
	 * Returns the main OpenCL command queue.
	 *
	 * @return the main command queue
	 */
	public cl_command_queue getClQueue() { return queue; }

	/**
	 * Returns the appropriate command queue based on the operation type.
	 *
	 * @param kernel  true to use the kernel queue, false for the main queue
	 * @return the kernel queue if requested and available, otherwise the main queue
	 */
	public cl_command_queue getClQueue(boolean kernel) { return kernel ? getKernelClQueue() : getClQueue(); }

	/**
	 * Returns the fast command queue if enabled, otherwise returns the main queue.
	 *
	 * @return the fast queue or main queue
	 */
	public cl_command_queue getFastClQueue() { return fastQueue == null ? getClQueue() : fastQueue; }

	/**
	 * Returns the dedicated kernel queue if available, otherwise returns the main queue.
	 *
	 * @return the kernel queue or main queue
	 */
	public cl_command_queue getKernelClQueue() { return kernelQueue == null ? getClQueue() : kernelQueue; }

	/**
	 * Returns a consumer that records run data for the given profile name.
	 * Creates a new profile entry if one does not exist.
	 *
	 * @param name  the profile name to record data under
	 * @return a consumer that adds run data to the named profile
	 */
	protected Consumer<RunData> profileFor(String name) {
		return profiles.computeIfAbsent(name, n -> new ProfileData())::addRun;
	}

	/**
	 * Waits for an OpenCL event to complete and releases it.
	 *
	 * @param event  the OpenCL event to process
	 */
	protected void processEvent(cl_event event) { processEvent(event, null); }

	/**
	 * Waits for an OpenCL event to complete, verifies that its command executed, optionally records
	 * profiling data, and releases the event.
	 *
	 * <p>{@code clWaitForEvents} returns for a command that failed as well as for one that executed,
	 * so the event's {@code CL_EVENT_COMMAND_EXECUTION_STATUS} is read after the wait: a negative
	 * status means the command did not execute, and is reported as a {@link HardwareException} (see
	 * {@link #requireExecuted(int)}). OpenCL fails a command whose wait list contains a failed event
	 * the same way, so a dependent ordered after a failed command through its wait list reports the
	 * failure through its own event. The event is released whether or not the wait or the status
	 * check fails.</p>
	 *
	 * @param event    the OpenCL event to process
	 * @param profile  optional consumer to receive timing data, or null to skip profiling
	 * @throws HardwareException if the event's command did not execute
	 */
	protected void processEvent(cl_event event, Consumer<RunData> profile) {
		try {
			int waited;

			try {
				waited = CL.clWaitForEvents(1, new cl_event[] { event });
			} catch (CLException e) {
				throw new HardwareException("Waiting for an OpenCL command failed: " + e.getMessage(), e);
			}

			// With JOCL exceptions disabled a failed wait is reported by its return code instead
			if (waited != CL.CL_SUCCESS && waited != CL.CL_EXEC_STATUS_ERROR_FOR_EVENTS_IN_WAIT_LIST) {
				throw new HardwareException("Waiting for an OpenCL command failed: " + CL.stringFor_errorCode(waited));
			}

			int[] status = { 0 };
			CL.clGetEventInfo(event, CL.CL_EVENT_COMMAND_EXECUTION_STATUS, Sizeof.cl_int, Pointer.to(status), null);
			requireExecuted(status[0]);

			if (profiling && profile != null) {
				long startTime[] = { 0 };
				long endTime[] = { 0 };
				CL.clGetEventProfilingInfo(event, CL.CL_PROFILING_COMMAND_START, Sizeof.cl_ulong, Pointer.to(startTime), null);
				CL.clGetEventProfilingInfo(event, CL.CL_PROFILING_COMMAND_END, Sizeof.cl_ulong, Pointer.to(endTime), null);
				profile.accept(new RunData(endTime[0] - startTime[0]));
			}
		} finally {
			CL.clReleaseEvent(event);
		}
	}

	/**
	 * Throws if an OpenCL command execution status reports that the command did not execute. A
	 * completed command has the status {@code CL_COMPLETE} (zero); a negative status is the error
	 * code the command was terminated with, which OpenCL also gives a command whose wait list
	 * contained a failed event.
	 *
	 * @param executionStatus the event's {@code CL_EVENT_COMMAND_EXECUTION_STATUS}
	 * @throws HardwareException if the status is negative
	 */
	public static void requireExecuted(int executionStatus) {
		if (executionStatus < 0) {
			throw new HardwareException("OpenCL command did not execute (execution status " +
					executionStatus + ")");
		}
	}

	/**
	 * Logs profiling results to standard output, showing top and bottom durations
	 * as well as execution counts. Does nothing if no profiling data has been collected.
	 */
	public void logProfiles() {
		if (profiles.size() <= 0) {
			log("No profiling results");
			return;
		}

		List<String> names = new ArrayList<>();
		names.addAll(profiles.keySet());

		Comparator<String> totalDuration = (a, b) -> (int) (profiles.get(b).getTotalRuntimeNanos() - profiles.get(a).getTotalRuntimeNanos());
		Comparator<String> totalCount = (a, b) -> (int) (profiles.get(b).getTotalRuns() - profiles.get(a).getTotalRuns());

		int include = 4;

		log("Profiler Results:");

		names.sort(totalDuration);

		log("\tTop Total Durations:");
		for (int i = 0; i < Math.min(include, names.size()); i++) {
			log("\t\t-" + names.get(i) + ": " + profiles.get(names.get(i)).getSummaryString());
		}

		log("\tBottom Total Durations:");
		for (int i = 0; i < Math.min(include, names.size()); i++) {
			log("\t\t-" + names.get(names.size() - i - 1) + ": " + profiles.get(names.get(names.size() - i - 1)).getSummaryString());
		}

		names.sort(totalCount.thenComparing(totalDuration));

		log("\tTop Execution Count:");
		for (int i = 0; i < Math.min(include, names.size()); i++) {
			log("\t\t-" + names.get(i) + ": " + profiles.get(names.get(i)).getSummaryString());
		}
	}

	/**
	 * Forgets a destroyed instruction set, so that its source and metadata do not stay reachable
	 * for as long as this context. An instruction set this context does not hold is ignored.
	 *
	 * @param instructions the destroyed instruction set
	 */
	protected void destroyed(CLOperatorMap instructions) {
		synchronized (instructionSets) {
			instructionSets.remove(instructions);
		}
	}

	/**
	 * Releases all OpenCL resources held by this context.
	 * Logs profiling results if profiling was enabled, destroys all instruction sets,
	 * and releases all command queues. Each of these is attempted even when an earlier one fails,
	 * because a destroyed context is never destroyed again; the first failure is rethrown
	 * afterwards, with any later ones suppressed.
	 *
	 * <p>Destroying a context that is already destroyed, or that another thread is destroying,
	 * does nothing, so no command queue is released twice. The thread that performs the
	 * destruction is the one that marks this context destroyed, which is decided under the lock
	 * of {@link #instructionSets} rather than this context's monitor, which
	 * {@link #getFunctions()} holds while it compiles. The lock is not held while resources are
	 * released.</p>
	 */
	@Override
	public void destroy() {
		List<CLOperatorMap> toDestroy;

		synchronized (instructionSets) {
			if (isDestroyed()) return;

			super.destroy();
			toDestroy = new ArrayList<>(instructionSets);
		}

		List<Runnable> releases = new ArrayList<>();
		if (profiling) releases.add(this::logProfiles);
		toDestroy.forEach(instructions -> releases.add(instructions::destroy));
		Stream.of(queue, fastQueue, kernelQueue).filter(Objects::nonNull)
				.forEach(released -> releases.add(() -> CL.clReleaseCommandQueue(released)));

		try {
			Try.runAll(releases);
		} finally {
			functions = null;
			queue = null;
			fastQueue = null;
			kernelQueue = null;
		}
	}
}
