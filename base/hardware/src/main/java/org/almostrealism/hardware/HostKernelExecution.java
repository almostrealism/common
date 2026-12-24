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

package org.almostrealism.hardware;

import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.kernel.KernelPreferences;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.hardware.mem.KernelMemoryGuard;
import org.almostrealism.io.SystemUtils;

import java.lang.ref.Reference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link HardwareOperator} whose kernel runs on host threads: the dispatch is split across
 * {@link #getParallelism()} workers, worker {@code w} running the kernel for the global indices
 * {@code offset + w}, {@code offset + w + p}, ... below the global work size.
 *
 * <p>This is the dispatch shared by every backend that executes on the CPU of the host rather
 * than on a device: the JNI backend ({@link org.almostrealism.hardware.jni.NativeExecution}),
 * which calls a compiled native function for each worker, and the Java backend
 * ({@link org.almostrealism.hardware.jvm.JavaExecution}), which runs an interpreted program. A
 * subclass supplies only how one worker runs ({@link #apply(long, long, MemoryData[])}) and how
 * many workers a dispatch is split across; ordering, threading and completion are the same for
 * both.</p>
 *
 * <h2>Dispatch</h2>
 *
 * <p>{@link #accept(Object[], Semaphore)} prepares the arguments, acquires the kernel memory
 * guard and returns a {@link DefaultLatchSemaphore} at once. When {@link #enableExecutor} is
 * true a coordinator submits the workers and waits for them; the coordinator of a dispatch with
 * a dependency is started by the settlement of that dependency
 * ({@link Semaphore#onSettled(Runnable)}), so no thread is held while it is pending. When
 * {@link #enableExecutor} is false the dispatch runs inline and the returned latch has already
 * fired.</p>
 *
 * <h2>Error Handling</h2>
 *
 * <p>A failure of the dependency, of submitting the workers, or of a worker is recorded on the
 * dispatch's latch with {@link DefaultLatchSemaphore#fail(Throwable)}, whose
 * {@code waitFor()} then rethrows it.</p>
 *
 * @see HardwareOperator
 */
public abstract class HostKernelExecution extends HardwareOperator {
	/** If true, kernel execution is dispatched to the thread pool; if false, it runs synchronously. */
	public static boolean enableExecutor = true;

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
	 * True on a thread that is coordinating or running a host dispatch. Such a thread may be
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
	 * host kernel cannot be preempted once it has started, so with a fixed pool a second,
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
	private static final ExecutorService dispatchExecutor = Executors.newCachedThreadPool();

	/**
	 * Creates the {@link #executor} worker pool: up to {@link KernelPreferences#getCpuParallelism()}
	 * resting threads created on demand and then never reclaimed, growing without bound when all of
	 * them are busy and reclaiming the extra threads after they fall idle. The threads are created
	 * lazily on the first dispatches rather than eagerly, so merely loading this class does not
	 * start any &mdash; a backend that never dispatches on the host (a GPU host, a tool) keeps no
	 * idle worker alive. The {@link SynchronousQueue} hands each submitted worker to an idle thread
	 * or, when none is idle, to a newly created one rather than queuing it, which is what lets a
	 * dispatch run even while another holds every resting thread.
	 *
	 * @return the worker pool
	 */
	private static ThreadPoolExecutor newWorkerPool() {
		return new ThreadPoolExecutor(
				KernelPreferences.getCpuParallelism(), Integer.MAX_VALUE,
				60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
				r -> new Thread(r, "HostKernelExecution worker"));
	}

	/**
	 * The number of {@link #executor} worker threads currently running a dispatch's kernel. It is
	 * zero when no host dispatch is in flight &mdash; including on a GPU host, where dispatches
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
	 * Returns the number of workers a dispatch of this kernel is split across, at most. A dispatch
	 * whose global work size is smaller uses one worker per work item.
	 *
	 * @return the configured parallelism, at least 1
	 */
	protected abstract int getParallelism();

	/**
	 * Runs one worker of a dispatch: the kernel for the global indices {@code globalId},
	 * {@code globalId + p}, ... below {@code workSize}, where {@code p} is
	 * {@link #getParallelism()}.
	 *
	 * @param globalId the first global index this worker runs
	 * @param workSize the global work size of the dispatch
	 * @param data     the prepared kernel arguments
	 */
	protected abstract void apply(long globalId, long workSize, MemoryData[] data);

	/**
	 * Dispatches the kernel and returns its completion {@link Semaphore} without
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
		MemoryData data[] = prepareArguments(getArgCount(), args);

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
				getParallelism() != 1 && getGlobalWorkOffset() != 0) {
			throw new UnsupportedOperationException();
		}

		int p = getGlobalWorkSize() < getParallelism() ? (int) getGlobalWorkSize() : getParallelism();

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
					for (int i = 0; i < getParallelism(); i++) {
						apply(getGlobalWorkOffset() + i, getGlobalWorkSize(), data);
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
	 * host dispatch never waits, since the dependency a pending dispatch waits for may be settled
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
						warn(pending + " host dispatches pending and none finished in "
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
				apply(getGlobalWorkOffset() + id, getGlobalWorkSize(), data);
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
