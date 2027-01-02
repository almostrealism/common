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

package org.almostrealism.hardware.ctx;

import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.DataContext;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.kernel.KernelPreferences;
import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.KernelMemoryGuard;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Base class for compute contexts that manages asynchronous execution and compilation timing.
 *
 * <p>{@link AbstractComputeContext} provides the foundation for backend-specific compute contexts
 * (OpenCL, Metal, JNI) by managing a thread pool for asynchronous kernel compilation and execution,
 * and optionally recording compilation timing data for profiling.</p>
 *
 * <h2>Thread Pool Management</h2>
 *
 * <p>Each compute context maintains a fixed-size thread pool for asynchronous operations. The pool
 * size is determined by {@link KernelPreferences#getEvaluationParallelism()}, which defaults to the
 * number of available CPU cores:</p>
 * <pre>{@code
 * // Context automatically creates thread pool
 * ComputeContext<?> context = new OpenCLComputeContext(dataContext);
 *
 * // Execute compilation asynchronously on thread pool
 * context.runLater(() -> {
 *     compileKernel(operation);
 * });
 *
 * // Check if current thread is from the executor pool
 * if (context.isExecutorThread()) {
 *     // Running on context's thread pool
 * }
 * }</pre>
 *
 * <h2>Thread Identification</h2>
 *
 * <p>All threads created by compute contexts are organized in a {@link ThreadGroup} named
 * "ComputeContext" and individually named "ComputeContext-N" where N is a unique incrementing
 * ID. This aids debugging and profiling. The group does not identify the pool: a thread that is
 * started by a pool thread, to do work which must not occupy the pool, joins the same group.
 * {@link #isExecutorThread()} and {@link #isAnyExecutorThread()} recognize the threads of the pool
 * alone.</p>
 *
 * <h2>Compilation Timing</h2>
 *
 * <p>If a {@link CompilationTimingListener} is registered via the static {@code compilationTimingListener}
 * field, compilation events are recorded for profiling:</p>
 * <pre>{@code
 * // Enable compilation timing
 * AbstractComputeContext.compilationTimingListener = new CompilationTimingListener() {
 *     @Override
 *     public void recordCompilation(Scope<?> scope, String source, long nanos) {
 *         System.out.println("Compiled " + scope + " in " + (nanos / 1_000_000) + "ms");
 *     }
 * };
 *
 * // Compilations will now be recorded
 * context.compile(operation);  // Triggers recordCompilation callback
 * }</pre>
 *
 * <h2>Subclass Responsibilities</h2>
 *
 * <p>Concrete implementations must provide:</p>
 * <ul>
 *   <li><b>Kernel compilation</b>: Implement methods to compile operations into executable kernels
 *       for the specific backend (OpenCL programs, Metal shaders, native code, etc.)</li>
 *   <li><b>Kernel execution</b>: Implement methods to execute compiled kernels with arguments</li>
 *   <li><b>Resource cleanup</b>: Override cleanup methods to release backend-specific resources</li>
 * </ul>
 *
 * <h2>Integration with DataContext</h2>
 *
 * <p>Each {@link AbstractComputeContext} wraps a {@link DataContext} (typically a subclass of
 * {@link HardwareDataContext}) that handles memory allocation and management for the same backend:</p>
 * <pre>{@code
 * DataContext<MemoryData> dataContext = new OpenCLDataContext(...);
 * ComputeContext<MemoryData> computeContext = new OpenCLComputeContext(dataContext);
 *
 * // Data context handles memory
 * MemoryData data = dataContext.allocate(1024);
 *
 * // Compute context handles operations
 * Evaluable<?> operation = computeContext.compile(producer);
 * }</pre>
 *
 * @param <T> The type of {@link DataContext} this compute context wraps
 * @see HardwareDataContext
 * @see ComputeContext
 * @see KernelPreferences
 */
public abstract class AbstractComputeContext<T extends DataContext<MemoryData>> implements ComputeContext<MemoryData> {
	/**
	 * Global compilation timing listener for profiling kernel compilation.
	 *
	 * <p>If set, all compute contexts will report compilation events to this listener.</p>
	 */
	public static CompilationTimingListener compilationTimingListener;

	/**
	 * Runs a workload with the given listener receiving the compilations it causes, and restores
	 * the previously registered {@link #compilationTimingListener} afterwards, whether or not the
	 * workload completes normally. The listener only observes compilation; it does not change what
	 * is compiled.
	 *
	 * @param <R>      the type of the workload's result
	 * @param listener the listener to receive the compilations while the workload runs
	 * @param workload the workload to run
	 * @return the result of the workload
	 */
	public static <R> R observeCompilations(CompilationTimingListener listener, Supplier<R> workload) {
		CompilationTimingListener previous = compilationTimingListener;
		compilationTimingListener = listener;

		try {
			return workload.get();
		} finally {
			compilationTimingListener = previous;
		}
	}

	/**
	 * Global counter for assigning unique IDs to executor threads.
	 */
	public static int threadId = 0;

	/** The data context for memory operations. */
	private final T dc;
	/** Thread pool for asynchronous kernel operations. */
	private final ExecutorService executor;

	/** Set as soon as {@link #destroy()} begins; see {@link #isDestroyed()}. */
	private volatile boolean destroyed;

	/**
	 * Constructs a compute context wrapping the given data context.
	 *
	 * <p>Creates a fixed-size thread pool for asynchronous operations with size determined by
	 * {@link KernelPreferences#getEvaluationParallelism()}.</p>
	 *
	 * @param dc Data context to use for memory operations
	 */
	protected AbstractComputeContext(T dc) {
		this.dc = dc;

		ThreadGroup group = new ThreadGroup("ComputeContext");
		this.executor = Executors.newFixedThreadPool(KernelPreferences.getEvaluationParallelism(),
				r -> new ExecutorThread(this, group, r, "ComputeContext-" + (threadId++)));
	}

	/**
	 * Executes the given runnable asynchronously on this context's thread pool.
	 *
	 * <p>Typically used for kernel compilation and other potentially long-running operations
	 * that should not block the calling thread.</p>
	 *
	 * @param runnable Operation to execute asynchronously
	 */
	@Override
	public void runLater(Runnable runnable) {
		executor.execute(runnable);
	}

	/**
	 * Marks this context destroyed, stops accepting new asynchronous work, and shuts down
	 * this context's executor thread pool, whose threads {@link #isAnyExecutorThread()} no
	 * longer recognizes.
	 *
	 * <p>Subclasses that hold backend resources override this to call {@code super.destroy()}
	 * first &mdash; so that nothing observes the context as alive, and no further work is
	 * accepted, while those resources are going away &mdash; and then release their own
	 * resources.</p>
	 *
	 * <p>Shutting down the executor is an unconditional part of destruction, not an
	 * independently invokable operation: a context created for the lifetime of a single {@code
	 * computeContext(...)} scope (see {@code
	 * HardwareDataContext#computeContext(Callable, ComputeRequirement...)}) is destroyed when
	 * that scope ends, and without this its idle worker threads, and the context they belong
	 * to, would remain reachable even though nothing can use them again &mdash; a leak that
	 * accumulates with every scoped context created over the process lifetime.</p>
	 */
	@Override
	public void destroy() {
		destroyed = true;
		executor.shutdown();
	}

	@Override
	public boolean isDestroyed() { return destroyed; }

	/**
	 * Copies all of {@code source} into {@code destination} with a direct host-mediated
	 * {@link MemoryData#setMem}, ordered after {@code dependsOn}.
	 *
	 * <p>This is the fallback for a backend with no asynchronous copy of its own. With no
	 * dependency the copy happens now and {@code null} is returned. Otherwise the copy is
	 * scheduled to run once the dependency completes, through {@link Semaphore#then}, and the
	 * completion of that scheduled copy is returned: the calling thread is not held up, since
	 * blocking belongs only where a caller demands a result, never inside internal machinery
	 * like this. A backend that owns a command buffer or queue overrides this to move the
	 * memory on the device instead.</p>
	 *
	 * <p>A scheduled copy reads and writes memory after this method has returned, exactly
	 * as a dispatched kernel does, so it holds a {@link KernelMemoryGuard} scheduling lease over
	 * both regions from the moment it is scheduled until it has settled. Without it a block
	 * released in the meantime could be freed while the copy is still using it. A lease (rather
	 * than a plain execution reservation) is used because the dependency may remain pending
	 * longer than the deferred-release backstop, which a lease is exempt from. The lease keeps
	 * the memory alive, but destroying {@code source} or {@code destination} still clears that
	 * object's reference to it, so the scheduled copy reaches each region through the lease's
	 * {@link KernelMemoryGuard.Reservation#detachedReference(MemoryData) detached reference}: a
	 * view bound to memory the lease holds, which no destroy can take away between the copy
	 * resolving it and using it.</p>
	 *
	 * <p>The copy is performed by this context even when the destination is a device's shared
	 * memory that another context would rather operate on
	 * ({@link DataContext#getComputeContext(io.almostrealism.code.Memory)}). A context's copies are
	 * also the argument preparation of its own kernels, which chain on their completion: handing a
	 * host context's copy to the device would make every host kernel wait for a device round trip,
	 * and would put host work behind the device queue, which can itself be waiting for that host
	 * work (a device dispatch bridged to a host completion), so neither could proceed. A caller that
	 * chooses a context by the memory it writes, rather than by the work the copy belongs to, asks
	 * {@link Hardware#getComputeContext(io.almostrealism.code.Memory)}, which consults the
	 * {@link DataContext} that manages it.</p>
	 *
	 * @param source      the memory region to copy from
	 * @param destination the memory region to copy into
	 * @param dependsOn   the completion this copy must be ordered after, or {@code null}
	 * @return the completion of the copy, or {@code null} if it is complete on return
	 */
	@Override
	public Semaphore copy(MemoryData source, MemoryData destination, Semaphore dependsOn) {
		if (dependsOn == null) {
			destination.setFrom(0, source, 0, source.getMemLength());
			return null;
		}

		KernelMemoryGuard.Reservation lease =
				Hardware.getLocalHardware().getKernelMemoryGuard().acquireScheduled(source, destination);
		Supplier<MemoryData> from = lease.detachedReference(source);
		Supplier<MemoryData> to = lease.detachedReference(destination);

		Semaphore copied = dependsOn.then(() -> {
			MemoryData src = from.get();
			to.get().setFrom(0, src, 0, src.getMemLength());
			return null;
		});

		copied.whenSettled(lease::release);
		return copied;
	}

	/**
	 * Returns whether the current thread is from this context's executor thread pool.
	 *
	 * <p>Useful for conditional logic that should only execute on executor threads,
	 * or for debugging to identify which threads are performing work.</p>
	 *
	 * <p>This only recognizes <em>this</em> context's own pool. A caller that needs to
	 * avoid blocking any bounded {@link AbstractComputeContext} executor &mdash; including
	 * one belonging to a different context reached through cross-context chaining &mdash;
	 * must use {@link #isAnyExecutorThread()} instead.</p>
	 *
	 * @return true if current thread is from this context's thread pool, false otherwise
	 */
	@Override
	public boolean isExecutorThread() {
		return Thread.currentThread() instanceof ExecutorThread thread && thread.context == this;
	}

	/**
	 * Returns whether the current thread belongs to the bounded executor pool of
	 * <em>any</em> {@link AbstractComputeContext}, not only one specific instance.
	 *
	 * <p>A computation graph can chain arguments across compute contexts (for example,
	 * a Metal-backed argument feeding an OpenCL kernel), so a thread that is not this
	 * context's own executor thread may still be another context's bounded executor
	 * thread. Issuing a blocking request directly on such a thread risks starving that
	 * other context's pool exactly as issuing it on this context's own pool would.</p>
	 *
	 * <p>A thread that an executor thread has started is not one itself, and may be blocked:
	 * starting it is how work that has to wait leaves the pool.</p>
	 *
	 * @return true if the current thread is a bounded executor thread of any compute
	 *         context that has not been destroyed, false otherwise
	 */
	public static boolean isAnyExecutorThread() {
		return Thread.currentThread() instanceof ExecutorThread thread && !thread.context.isDestroyed();
	}

	/** One of the threads that make up the bounded pool of a context. */
	private static class ExecutorThread extends Thread {
		/** The context whose pool this thread belongs to. */
		private final AbstractComputeContext<?> context;

		/**
		 * Creates a thread for the pool of a context.
		 *
		 * @param context the context whose pool the thread belongs to
		 * @param group   the group the thread is organized in
		 * @param work    the work of the pool
		 * @param name    the name of the thread
		 */
		private ExecutorThread(AbstractComputeContext<?> context, ThreadGroup group, Runnable work, String name) {
			super(group, work, name);
			this.context = context;
		}
	}

	/**
	 * Returns the data context wrapped by this compute context.
	 *
	 * @return The data context for memory operations
	 */
	@Override
	public T getDataContext() { return dc; }

	/**
	 * Records a compilation event if a timing listener is registered.
	 *
	 * <p>Subclasses should call this method after compiling a kernel to enable profiling.</p>
	 *
	 * @param scope The scope that was compiled
	 * @param source Supplier for the generated source code (lazily evaluated)
	 * @param nanos Compilation time in nanoseconds
	 */
	protected void recordCompilation(Scope<?> scope, Supplier<String> source, long nanos) {
		if (compilationTimingListener != null) {
			compilationTimingListener.recordCompilation(scope, source.get(), nanos);
		}
	}
}
