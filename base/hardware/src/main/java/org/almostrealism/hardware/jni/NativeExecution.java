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

package org.almostrealism.hardware.jni;

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.concurrent.OperationSemaphore;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.kernel.KernelPreferences;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.KernelMemoryGuard;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.io.TimingMetric;

import java.lang.ref.Reference;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Execution wrapper for {@link NativeInstructionSet} that manages parallel dispatch and synchronization.
 *
 * <p>{@link NativeExecution} extends {@link HardwareOperator} to provide execution orchestration for
 * compiled native code. It handles:</p>
 * <ul>
 *   <li><strong>Parallel dispatch:</strong> Splits work across multiple CPU threads</li>
 *   <li><strong>Argument preparation:</strong> Marshals arguments via {@link #prepareArguments}</li>
 *   <li><strong>Semaphore coordination:</strong> Manages dependencies and completion signaling</li>
 *   <li><strong>Performance tracking:</strong> Records execution duration</li>
 * </ul>
 *
 * <h2>Execution Flow</h2>
 *
 * <p>When {@link #accept(Object[], Semaphore)} is called:</p>
 * <pre>
 * 1. Order after dependency  started by dependsOn.onSettled() if present
 * 2. Prepare arguments       MemoryData[] from Object[]
 * 3. Calculate parallelism   min(workSize, configured parallelism)
 * 4. Submit tasks           p tasks to executor, each runs inst.apply()
 *                           (a single task runs on the coordinating thread instead)
 * 5. Await workers          the coordinator (not the caller) awaits the latch count-down
 * 6. Return semaphore       returned at once, for downstream dependencies
 * </pre>
 *
 * <h2>Usage Pattern</h2>
 *
 * <pre>{@code
 * // Created internally by NativeInstructionSet.get()
 * Execution execution = instructionSet.get("function", 2);
 *
 * // Configure work size
 * execution.setGlobalWorkSize(1000);
 * execution.setGlobalWorkOffset(0);
 *
 * // Execute with arguments
 * PackedCollection input = ...;
 * PackedCollection output = ...;
 * Semaphore result = execution.accept(new Object[] { input, output }, null);
 *
 * // Wait for completion at a host boundary (or pass result to the next operation instead)
 * result.waitFor();
 * }</pre>
 *
 * <h2>Parallel Dispatch</h2>
 *
 * <p>Work is split across multiple threads based on {@link NativeInstructionSet#setParallelism(int)}:</p>
 * <pre>{@code
 * // Parallelism = 8, work size = 1000
 * // -> Submits 8 tasks, each processes portion of 1000 items
 *
 * // Task 0: globalId = 0 + 0, kernelSize = 1000
 * // Task 1: globalId = 0 + 1, kernelSize = 1000
 * // ...
 * // Task 7: globalId = 0 + 7, kernelSize = 1000
 *
 * // Native code uses globalId to determine which subset to process
 * }</pre>
 *
 * <h2>Executor Configuration</h2>
 *
 * <p>Workers run on a shared pool that keeps {@link KernelPreferences#getCpuParallelism()} warm
 * threads &mdash; the number a single dispatch is split across &mdash; but grows past that when
 * every thread is busy, so an independent dispatch is never queued behind a long-running one (see
 * the {@link #executor} field for why that distinction matters):</p>
 * <pre>{@code
 * // Resting size = KernelPreferences.getCpuParallelism(), grows on demand
 * ExecutorService executor = newWorkerPool();
 *
 * // Disable executor (tasks run sequentially)
 * NativeExecution.enableExecutor = false;
 * }</pre>
 *
 * <h2>Semaphore Coordination</h2>
 *
 * <p>{@link DefaultLatchSemaphore} manages task completion:</p>
 * <pre>{@code
 * // Create latch with count = parallelism
 * DefaultLatchSemaphore latch = new DefaultLatchSemaphore(dependsOn, 8);
 *
 * // Each task calls latch.countDown() when done
 * // After 8 countdowns, latch.waitFor() returns
 * }</pre>
 *
 * <h2>Argument Preparation</h2>
 *
 * <p>{@link #prepareArguments(int, Object[])} marshals Java objects to {@link MemoryData}:</p>
 * <pre>{@code
 * Object[] args = { packedCollection, vector, scalar };
 * MemoryData[] prepared = prepareArguments(3, args);
 *
 * // prepared[0] = PackedCollection (MemoryData)
 * // prepared[1] = Vector (MemoryData)
 * // prepared[2] = PackedCollection wrapped as MemoryData
 * }</pre>
 *
 * <h2>Supported Memory</h2>
 *
 * <p>Reports memory providers from the compute context, excluding {@link JVMMemoryProvider}:</p>
 * <pre>{@code
 * List<MemoryProvider> supported = execution.getSupportedMemory();
 * // Returns: [NativeMemoryProvider, MetalMemoryProvider, ...]
 * // Excludes: JVMMemoryProvider (not hardware-accelerated)
 * }</pre>
 *
 * <h2>Error Handling</h2>
 *
 * <p>Exceptions during native execution, and a failure of the dependency, are logged and
 * recorded on the dispatch's latch, whose {@code waitFor()} then rethrows the first of them:</p>
 * <pre>{@code
 * try {
 *     inst.apply(globalId, kernelSize, data);
 * } catch (Exception | Error e) {
 *     latch.fail(e);
 *     warn("Operation " + id + " of " + workSize + " failed", e);
 * } finally {
 *     latch.countDown();  // Ensure latch progresses
 * }
 * }</pre>
 *
 * <h2>Performance Tracking</h2>
 *
 * <p>Execution duration is recorded via {@link #recordDuration(OperationSemaphore, Runnable)}:</p>
 * <pre>{@code
 * recordDuration(latch, () -> {
 *     // Submit tasks...
 *     latch.awaitCountDown();
 * });
 * // Duration includes submission + execution + wait
 * }</pre>
 *
 * <h2>Limitations</h2>
 *
 * <ul>
 *   <li><strong>Work size:</strong> Must be &lt;= Integer.MAX_VALUE</li>
 *   <li><strong>Work offset:</strong> Must be 0 if parallelism > 1</li>
 *   <li><strong>Blocking:</strong> Only when {@link #enableExecutor} is false; otherwise
 *       {@link #accept(Object[], Semaphore)} returns without waiting for the dispatch</li>
 * </ul>
 *
 * @see HardwareOperator
 * @see NativeInstructionSet
 * @see DefaultLatchSemaphore
 */
public class NativeExecution extends HardwareOperator {
	/** If true, kernel execution is dispatched to the thread pool; if false, it runs synchronously. */
	public static boolean enableExecutor = true;

	/** Metric tracking dimension mask computation time for JNI kernel invocations. */
	public static TimingMetric dimMaskMetric = Hardware.console.timing("dimMask");

	/**
	 * The most dispatches with a dependency that may be pending at once: accepted, but not yet
	 * finished. A dispatch with a dependency returns as soon as it is registered on that
	 * dependency, so a caller chaining submissions (as {@code SimulationRunner.run} does) can issue
	 * any number of them ahead of the work that is actually running, and each one holds the memory
	 * prepared for it (the temporary destinations of arguments evaluated ahead of dispatch, sized
	 * like the operation's output) until it runs. Without a bound, a chain of thousands of steps
	 * holds thousands of such buffers and exhausts native memory, although only the first of them
	 * can run. Once this many are pending, a further dependent dispatch waits on its submitting
	 * thread until one of them finishes (see {@link #awaitPendingCapacity()}). This is the bound
	 * the receiver applies at the resource that runs out; callers still chain without waiting (see
	 * {@code docs/internals/asynchronous-submission.md}). Zero or less removes the bound. Read on
	 * every dependent dispatch. Controlled by {@code AR_HARDWARE_NATIVE_PENDING}.
	 */
	public static int maxPending = SystemUtils.getInt("AR_HARDWARE_NATIVE_PENDING").orElse(64);

	/**
	 * How long, in milliseconds, a dispatch waiting for room under {@link #maxPending} waits
	 * without any pending dispatch finishing before it proceeds anyway, with a warning. A pending
	 * dispatch finishes once its dependency settles, which never needs the submitting thread, so
	 * this is a backstop against a dependency that nothing will settle rather than part of the
	 * bound. Controlled by {@code AR_HARDWARE_NATIVE_PENDING_TIMEOUT}.
	 */
	public static long pendingTimeoutMillis = SystemUtils.getInt("AR_HARDWARE_NATIVE_PENDING_TIMEOUT").orElse(60000);

	/** Guards {@link #pending} and is notified whenever a pending dispatch finishes. */
	private static final Object pendingLock = new Object();

	/** The number of dispatches with a dependency that have been accepted and not yet finished. */
	private static int pending;

	/**
	 * True on a thread that is coordinating or running a native dispatch. Such a thread may be
	 * the one that settles the dependency of a pending dispatch, so it never waits for room.
	 */
	private static final ThreadLocal<Boolean> dispatching = ThreadLocal.withInitial(() -> false);

	/**
	 * Shared thread pool for the parallel worker tasks of every dispatch (see {@link #coordinate}).
	 * <p>
	 * It keeps {@link KernelPreferences#getCpuParallelism()} warm threads &mdash; the number of
	 * workers a single dispatch is split across &mdash; so a kernel running on its own occupies
	 * exactly that many threads and no more, as it did when this was a fixed pool. Unlike a fixed
	 * pool, it <em>grows</em> a thread whenever every current thread is busy, rather than queuing
	 * the task behind them.
	 * <p>
	 * The growth is what keeps an independent dispatch from being wedged behind a long-running one.
	 * A dispatch is split into {@code getCpuParallelism()} workers, which is also the pool's resting
	 * size, so one long dispatch occupies <em>every</em> resting thread for its whole duration. A
	 * native kernel cannot be preempted once it has started, so with a fixed pool a second,
	 * data-independent dispatch issued meanwhile (the asynchronous model lets callers issue any
	 * number ahead of a wait) had its workers queued behind the first and could not run until the
	 * first finished &mdash; and if the first never finished (a pathological kernel), nor did it,
	 * nor anything issued after it. On a machine with many cores the resting size is large and such
	 * a kernel finishes quickly, so the wedge went unseen; on one with few cores the resting size is
	 * small (two) and a single slow dispatch stalled every later one. Growing the pool instead of
	 * queuing gives each independent dispatch its own worker threads, so one dispatch can no longer
	 * starve the rest; threads created past the resting size are reclaimed once idle. This is a bound
	 * the receiver applies at the resource that runs out, not a cap on how far ahead callers may
	 * issue work (see {@code docs/internals/asynchronous-submission.md}).
	 */
	private static final ThreadPoolExecutor executor = newWorkerPool();

	/**
	 * Creates the {@link #executor} worker pool: up to {@link KernelPreferences#getCpuParallelism()}
	 * resting threads created on demand and then never reclaimed, growing without bound when all of
	 * them are busy and reclaiming the extra threads after they fall idle. The threads are created
	 * lazily on the first dispatches rather than eagerly, so merely loading this class does not
	 * start any &mdash; a backend that never dispatches natively (a GPU host, a tool) keeps no idle
	 * worker alive. The {@link SynchronousQueue} hands each submitted worker to an idle thread or,
	 * when none is idle, to a newly created one rather than queuing it, which is what lets a dispatch
	 * run even while another holds every resting thread.
	 *
	 * @return the worker pool
	 */
	private static ThreadPoolExecutor newWorkerPool() {
		return new ThreadPoolExecutor(
				KernelPreferences.getCpuParallelism(), Integer.MAX_VALUE,
				60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
				r -> new Thread(r, "NativeExecution worker"));
	}

	/**
	 * The number of {@link #executor} worker threads currently running a dispatch's kernel. It is
	 * zero when no native dispatch is in flight &mdash; including on a GPU host, where dispatches
	 * run on the device rather than on this pool &mdash; and rises to the worker count of a running
	 * dispatch while it executes. This lets a caller observe that a dispatch has begun occupying the
	 * pool rather than infer it from elapsed time.
	 *
	 * @return the count of worker threads actively executing a kernel
	 */
	public static int getActiveWorkerCount() {
		return executor.getActiveCount();
	}

	/**
	 * The number of dispatches with a dependency that have been accepted and have not yet
	 * finished, which {@link #maxPending} bounds for submitting threads. A dispatch is counted
	 * until its coordination has released its memory, just after its completion is released, so
	 * the count may briefly include a dispatch whose completion has already been waited for.
	 *
	 * @return the number of pending dependent dispatches
	 */
	public static int getPendingCount() {
		synchronized (pendingLock) {
			return pending;
		}
	}

	/**
	 * Permits for single-worker kernels, which run on their coordinating thread rather than on
	 * the {@link #executor} (see {@link #coordinate}). Coordinating threads come from unbounded
	 * pools, so without these permits any number of such kernels could run at once; there are as
	 * many as the {@link #executor} keeps warm.
	 */
	private static final java.util.concurrent.Semaphore inlineWorkers =
			new java.util.concurrent.Semaphore(KernelPreferences.getCpuParallelism());

	/**
	 * Executor for dispatch coordination: each {@link #accept(Object[], Semaphore)} without a
	 * dependency runs its worker submission and completion bookkeeping on one of these threads so
	 * the submitting thread never blocks (a dispatch with a dependency is coordinated on the
	 * thread its dependency's settlement starts, see {@link Semaphore#onSettled(Runnable)}). Kept
	 * separate from the {@link #executor} worker pool because coordinators block on
	 * their latch &mdash; running them on the worker pool could occupy every thread with waiting
	 * coordinators and starve the workers they wait for.
	 */
	private static ExecutorService dispatchExecutor = Executors.newCachedThreadPool();

	/** The native instruction set providing access to the compiled JNI function. */
	private NativeInstructionSet inst;
	/** Number of {@link io.almostrealism.code.MemoryData} arguments expected by the native function. */
	private int argCount;

	/**
	 * Memoized result of {@link #getSupportedMemory()}. The compute context's memory providers are
	 * fixed for the life of this operator, so the filtered list is computed once and reused rather
	 * than reallocated on every dispatch (this operator is reused across many dispatches, and the
	 * list is resolved on each one during argument preparation).
	 */
	private volatile List<MemoryProvider<? extends Memory>> supportedMemory;

	/**
	 * Creates a native execution operator backed by a compiled JNI instruction set.
	 *
	 * @param inst The {@link NativeInstructionSet} providing the compiled native function
	 * @param argCount Number of memory arguments expected by the native function
	 */
	protected NativeExecution(NativeInstructionSet inst, int argCount) {
		this.inst = inst;
		this.argCount = argCount;
	}

	@Override
	protected String getHardwareName() { return "JNI"; }

	@Override
	public String getName() { return inst.getFunctionName() + "(execution " + getId() + ")"; }

	@Override
	public OperationMetadata getMetadata() { return inst.getMetadata(); }

	@Override
	public boolean isGPU() {
		return !inst.getComputeContext().isCPU();
	}

	@Override
	protected int getArgCount() { return argCount; }

	@Override
	public List<MemoryProvider<? extends Memory>> getSupportedMemory() {
		List<MemoryProvider<? extends Memory>> supported = supportedMemory;
		if (supported != null) return supported;

		supported = inst.getComputeContext().getDataContext().getMemoryProviders()
				.stream().filter(Predicate.not(JVMMemoryProvider.class::isInstance))
				.collect(Collectors.toUnmodifiableList());
		supportedMemory = supported;
		return supported;
	}

	/**
	 * Dispatches the native kernel and returns its completion {@link Semaphore} without
	 * blocking the submitting thread.
	 *
	 * <p>When {@link #enableExecutor} is true, a coordinator task submits the parallel worker
	 * tasks and releases the dispatch's memory guard once every worker has finished; the
	 * returned latch fires at that point, so a caller (or a dependent operation receiving it
	 * as {@code dependsOn}) waits on genuine completion. When {@link #enableExecutor} is
	 * false, execution is fully synchronous and the returned latch has already fired.</p>
	 *
	 * <p>Ordering after {@code dependsOn} is this backend's job, and it must not cost a thread
	 * per dispatch: a caller may issue any number of dependent dispatches before it waits, and
	 * a coordinator parked in {@code dependsOn.waitFor()} for each of them would hold one
	 * thread for every dispatch issued ahead of its dependency. The coordinator is therefore
	 * started by the dependency's settlement (see {@link Semaphore#onSettled(Runnable)}). A
	 * completion that is told when its work settles (this backend's own latches, a composite of
	 * them, work deferred after them) registers it and holds no thread meanwhile; one that only
	 * completes when it is waited for (a Metal command buffer is committed by its wait) is
	 * waited for on a callback thread, which is what bridges it to this backend.</p>
	 *
	 * @param args      the kernel arguments
	 * @param dependsOn the completion this dispatch must be ordered after, or {@code null}
	 * @return the dispatch's completion semaphore
	 */
	@Override
	public Semaphore accept(Object[] args, Semaphore dependsOn) {
		MemoryData data[] = prepareArguments(argCount, args);

		if (enableVerboseLog) {
			StringBuilder desc = new StringBuilder();
			for (MemoryData d : data) {
				if (desc.length() > 0) desc.append(",");
				desc.append(d.getMem().getClass().getSimpleName())
						.append("@").append(System.identityHashCode(d.getMem()))
						.append("+").append(d.getOffset())
						.append("x").append(d.getMemLength())
						.append("=").append(d.toDouble(0));
			}

			log(getName() + " workSize=" + getGlobalWorkSize() +
					" dependsOn=" + (dependsOn == null ? "none" : dependsOn.getClass().getSimpleName()) +
					" args=" + desc);
		}

		if (getGlobalWorkSize() > Integer.MAX_VALUE ||
				inst.getParallelism() != 1 && getGlobalWorkOffset() != 0) {
			throw new UnsupportedOperationException();
		}

		int p = getGlobalWorkSize() < inst.getParallelism() ? (int) getGlobalWorkSize() : inst.getParallelism();

		KernelMemoryGuard.Reservation guard = Hardware.getLocalHardware().getKernelMemoryGuard().acquire(data);

		DefaultLatchSemaphore latch = new DefaultLatchSemaphore(dependsOn, p);

		if (enableExecutor) {
			boolean counted = dependsOn != null;
			if (counted) awaitPendingCapacity();
			Runnable coordination = () -> coordinate(data, args, dependsOn, guard, latch, p, counted);

			if (dependsOn == null) {
				dispatchExecutor.submit(coordination);
			} else {
				dependsOn.onSettled(coordination);
			}
		} else {
			try {
				if (dependsOn != null) dependsOn.waitFor();

				recordDuration(latch, () -> {
					for (int i = 0; i < inst.getParallelism(); i++) {
						inst.apply(getGlobalWorkOffset() + i, getGlobalWorkSize(), data);
						latch.countDown();
					}
				});
			} finally {
				guard.release();
			}

			Reference.reachabilityFence(data);
			Reference.reachabilityFence(args);
		}

		return latch;
	}

	/**
	 * Coordinates one dispatch: confirms the dispatch's dependency completed (it has already
	 * settled, since its settlement started this coordination), submits the parallel worker
	 * tasks, waits for them all, and releases the memory guard. The latch always reaches zero
	 * &mdash; workers count down in their own finally blocks, and any workers that could not be
	 * submitted are counted down here &mdash; so no waiter can hang on a failed dispatch.
	 *
	 * <p>A dispatch with a single worker runs it on this thread rather than on the
	 * {@link #executor}: handing it off would leave this thread nothing to do but wait for it,
	 * so running it here saves a thread hand-off on every such dispatch (a scalar result, for
	 * example). Coordinating threads are not bounded, so a worker run here first takes one of
	 * the {@link #inlineWorkers} permits: at most as many single-worker kernels run at once as
	 * the {@link #executor} keeps warm, the bound they had when they ran there.</p>
	 *
	 * <p>The guard comes off only once the latch has reached zero, on the failure path as
	 * well as the ordinary one. Releasing it is what allows this dispatch's memory to be
	 * freed, and a worker still inside the kernel would then be reading a block that has
	 * gone.</p>
	 *
	 * <p>A failure of the dependency, of submitting the workers, or of a worker is recorded on
	 * the latch with {@link DefaultLatchSemaphore#fail(Throwable)} before the latch reaches zero,
	 * so the dispatch's {@link DefaultLatchSemaphore#waitFor()} rethrows it, and anything chained
	 * after the dispatch sees it, rather than the skipped or broken work reporting success. The
	 * coordinator's own waits use {@link DefaultLatchSemaphore#awaitCountDown()}, which does not
	 * rethrow, so a recorded failure cannot skip releasing the guard.</p>
	 *
	 * @param data      the resolved kernel arguments
	 * @param args      the original arguments (retained so backing memory stays reachable)
	 * @param dependsOn the completion this dispatch is ordered after, or {@code null}
	 * @param guard     the memory guard held for the duration of the dispatch
	 * @param latch     the dispatch's completion latch
	 * @param p         the number of parallel worker tasks
	 * @param counted   whether the dispatch was counted as pending by {@link #awaitPendingCapacity()}
	 */
	private void coordinate(MemoryData[] data, Object[] args, Semaphore dependsOn,
							KernelMemoryGuard.Reservation guard, DefaultLatchSemaphore latch, int p,
							boolean counted) {
		AtomicInteger submitted = new AtomicInteger();
		boolean wasDispatching = dispatching.get();
		dispatching.set(true);

		try {
			if (dependsOn != null) dependsOn.waitFor();

			recordDuration(latch, () -> {
				if (p == 1) {
					// The only worker would leave this thread nothing to do but wait for it
					inlineWorkers.acquireUninterruptibly();

					try {
						submitted.incrementAndGet();
						work(data, latch, 0).run();
					} finally {
						inlineWorkers.release();
					}
				} else {
					for (int i = 0; i < p; i++) {
						executor.submit(work(data, latch, i));
						submitted.incrementAndGet();
					}
				}

				latch.awaitCountDown();
			});

			if (enableVerboseLog) {
				log(getName() + " result0=" + data[0].toDouble(0));
			}
		} catch (Exception | Error e) {
			// Recorded before the count-downs below release the dispatch's waiters
			latch.fail(e);
			warn(getName() + " dispatch failed", e);
		} finally {
			for (int i = submitted.get(); i < p; i++) {
				latch.countDown();
			}

			latch.awaitCountDown();
			guard.release();
			dispatching.set(wasDispatching);
			if (counted) releasePending();
		}

		Reference.reachabilityFence(data);
		Reference.reachabilityFence(args);
	}

	/**
	 * Counts one more dependent dispatch as pending, first waiting on the calling thread while
	 * {@link #maxPending} are already pending. A thread that is itself coordinating or running a
	 * native dispatch never waits, since the dependency a pending dispatch waits for may be settled
	 * on that very thread. A wait in which no pending dispatch finishes for
	 * {@link #pendingTimeoutMillis} ends with a warning instead of continuing indefinitely, and an
	 * interrupt ends the wait with the thread's interrupt status restored; either way the dispatch
	 * is still counted and issued.
	 */
	private void awaitPendingCapacity() {
		synchronized (pendingLock) {
			if (maxPending > 0 && !dispatching.get()) {
				long deadline = System.currentTimeMillis() + pendingTimeoutMillis;
				int seen = pending;

				while (pending >= maxPending) {
					if (pending < seen) deadline = System.currentTimeMillis() + pendingTimeoutMillis;
					seen = pending;

					long remaining = deadline - System.currentTimeMillis();
					if (remaining <= 0) {
						warn(pending + " native dispatches pending and none finished in "
								+ pendingTimeoutMillis + "ms; issuing " + getName() + " beyond the bound");
						break;
					}

					try {
						pendingLock.wait(remaining);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						break;
					}
				}
			}

			pending++;
		}
	}

	/** Counts one dependent dispatch as finished and wakes any dispatch waiting for room. */
	private static void releasePending() {
		synchronized (pendingLock) {
			pending--;
			pendingLock.notifyAll();
		}
	}

	/**
	 * Returns the worker task that runs one slice of a dispatch and counts its latch down,
	 * whether the kernel completed or failed, so no waiter can hang on a failed worker.
	 *
	 * @param data  the resolved kernel arguments
	 * @param latch the dispatch's completion latch
	 * @param id    the index of the worker within the dispatch
	 * @return the worker task
	 */
	private Runnable work(MemoryData[] data, DefaultLatchSemaphore latch, int id) {
		return () -> {
			dispatching.set(true);

			try {
				inst.apply(getGlobalWorkOffset() + id, getGlobalWorkSize(), data);
			} catch (Exception | Error e) {
				latch.fail(e);
				warn("Operation " + id + " of " +
						getGlobalWorkSize() + " failed", e);
			} finally {
				latch.countDown();
			}
		};
	}

}
