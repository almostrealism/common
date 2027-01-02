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

package org.almostrealism.hardware.mem;

import io.almostrealism.code.MemoryProvider;
import io.almostrealism.streams.LatchSemaphore;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import io.almostrealism.code.Memory;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Base class for hardware-specific memory providers with automatic garbage collection integration.
 *
 * <p>{@link HardwareMemoryProvider} manages the lifecycle of native memory allocations across
 * different hardware backends (OpenCL, Metal, JNI). It integrates with Java's garbage collector
 * using {@link java.lang.ref.PhantomReference} to automatically deallocate native memory when
 * Java objects are collected, preventing memory leaks.</p>
 *
 * <h2>Garbage Collection Integration</h2>
 *
 * <p>When native memory is allocated, a {@link NativeRef} (PhantomReference) is created and
 * registered with a {@link ReferenceQueue}. When the Java {@link RAM} object is garbage collected,
 * the reference appears in the queue and triggers automatic deallocation:</p>
 *
 * <pre>{@code
 * // Allocation
 * RAM memory = provider.allocate(1000);
 * // NativeRef created and tracked
 *
 * // ... use memory ...
 *
 * memory = null;  // Only reference lost
 * // Eventually: GC runs -> NativeRef enqueued -> native memory deallocated
 * }</pre>
 *
 * <h2>Two-Thread Deallocation Architecture</h2>
 *
 * <p>Deallocation is handled by two background daemon threads:</p>
 *
 * <h3>1. Submit Thread</h3>
 * <p>Monitors the {@link ReferenceQueue} for garbage-collected objects:</p>
 * <pre>
 * while (true) {
 *   NativeRef ref = referenceQueue.remove();  // Blocks until GC collects an object
 *   if (ref.isFreed()) continue;              // Already released explicitly; nothing to do
 *   if (queueDeallocation)
 *     deallocationQueue.put(new PendingRelease(ref, COLLECTED));  // Queue for processing
 *   else
 *     deallocateNow(ref, COLLECTED);  // Deallocate immediately
 * }
 * </pre>
 *
 * <h3>2. Process Thread</h3>
 * <p>Performs queued deallocation from the priority queue (largest allocations first), and
 * finishes releases that were held back while a kernel was still using the memory:</p>
 * <pre>
 * while (true) {
 *   PendingRelease pending = deallocationQueue.poll(DEFERRED_SWEEP_INTERVAL_MS);
 *   if (pending != null) deallocateNow(pending.ref(), pending.origin());
 *   sweepDeferred();  // Runs on every iteration, even when queueDeallocation is false
 * }
 * </pre>
 *
 * <p>This two-thread design separates GC detection from deallocation work, preventing GC pauses
 * from blocking on expensive native operations.</p>
 *
 * <h3>Explicit and Collected Releases</h3>
 * <p>A block can be asked to be released both by its owner ({@link #deallocate(int, RAM)}) and by
 * the collector, for example when the owner's release was held back for a kernel and the
 * {@link RAM} became unreachable before the sweep finished it. The reference is claimed
 * atomically, so the backend is called once. A request that loses the claim is reported as a
 * prevented double free only when both it and the winner were explicit; every race involving the
 * collected path is silent, since it is the expected overlap of the two paths rather than an
 * ownership bug.</p>
 *
 * <h2>Allocation Tracking</h2>
 *
 * <p>All allocations are tracked in a {@link HashMap} keyed by native pointer address. This
 * enables leak detection and prevents double-deallocation:</p>
 *
 * <pre>{@code
 * // Allocation tracking
 * RAM memory = allocate(1000);
 * // Bytes reserved, then tracked.put(memory.getContainerPointer(), new NativeRef(memory))
 *
 * // Deallocation tracking
 * deallocate(1000, memory);
 * // Bytes returned, then tracked.remove(memory.getContainerPointer())
 * }</pre>
 *
 * <p>On {@link #destroy()}, any remaining allocations are retained and reported with stack traces to identify
 * memory leaks.</p>
 *
 * <h2>Memory Accounting</h2>
 *
 * <p>This class alone counts the memory a provider holds, both the bytes allocated now
 * ({@link #getAllocatedMemory()}) and the most allocated at once
 * ({@link #getPeakAllocatedMemory()}), and it alone enforces the ceiling the provider was
 * created with. Subclasses keep no total of their own. Every block is created by
 * {@link #allocate(int)}, which reserves its bytes before asking the subclass for it, and freed
 * through this class's release path, which returns them once the subclass has freed it.</p>
 *
 * <p>Every provider counts the same thing: <b>the {@linkplain RAM#getSize() size in bytes} of each
 * block it has handed out and not yet released</b>. It follows that:</p>
 * <ul>
 *   <li>the bytes counted are those the backend is asked to provide
 *       ({@link #getAllocationSize(int)}), including any minimum the provider applies to a
 *       request, but not alignment or granularity the backend adds without reporting it;</li>
 *   <li>a block the provider allocates in shared (named) memory counts like any other, while
 *       memory it only wraps, and did not allocate, does not count;</li>
 *   <li>native memory that outlives its block does not count: a buffer kept for reuse in an
 *       {@link AllocationCache}, or one waiting for the JVM to free it, is no longer allocated
 *       to anyone, though the process may still occupy that much more memory;</li>
 *   <li>a block whose release is held back or queued still counts, until it is freed;</li>
 *   <li>bytes reserved for a block that is still being created count, so they appear in the
 *       peak even if creating the block then fails.</li>
 * </ul>
 *
 * <p>Allocations and releases may run on any threads at once. No update is lost, allocations
 * never exceed the ceiling together, and the peak is the exact maximum of the current total
 * rather than a sampled one, so it is never below that total. The same holds for the bytes of the
 * blocks registered since the last reset ({@link #getPeakAddedMemory()}), which releases of
 * blocks registered before it do not lower.</p>
 *
 * <h2>Deallocation Modes</h2>
 *
 * <h3>Immediate Deallocation (Default)</h3>
 * <p>Native memory is freed immediately when {@link #deallocate(int, RAM)} is called:</p>
 * <pre>{@code
 * HardwareMemoryProvider.queueDeallocation = false;  // Default
 * RAM memory = provider.allocate(1000);
 * provider.deallocate(1000, memory);  // Freed immediately
 * }</pre>
 *
 * <h3>Queued Deallocation</h3>
 * <p>Deallocation is queued and processed asynchronously by the process thread:</p>
 * <pre>{@code
 * HardwareMemoryProvider.queueDeallocation = true;
 * RAM memory = provider.allocate(1000);
 * provider.deallocate(1000, memory);  // Queued, returns immediately
 * // Freed later by process thread (largest allocations first)
 * }</pre>
 *
 * <p>Queued deallocation can improve performance when many small deallocations occur in quick
 * succession by batching and prioritizing work.</p>
 *
 * <h2>Shared Memory Support</h2>
 *
 * <p>Hardware backends can support shared/named memory via thread-local naming:</p>
 * <pre>{@code
 * provider.sharedMemory(size -> "shared_buffer_" + size, () -> {
 *     // Allocations within this scope use shared memory if supported
 *     RAM shared = provider.allocate(1000);
 *     // May be mapped to shared memory region "shared_buffer_1000"
 *     return processData(shared);
 * });
 * }</pre>
 *
 * <h2>Leak Detection</h2>
 *
 * <p>When the provider is destroyed, leaked allocations are reported with their allocation
 * stack traces (if {@link RAM#allocationTraceFrames} > 0):</p>
 *
 * <pre>
 * provider.destroy();
 * // Output (if leaks exist):
 * // WARN: DirectBuffer[1000] was not deallocated and is retained until released
 * //   at DirectBuffer.&lt;init&gt;(DirectBuffer.java:NN)
 * //   at MyClass.allocateBuffers(MyClass.java:NN)
 * //   at MyClass.processData(MyClass.java:NN)
 * </pre>
 *
 * <h2>Subclass Requirements</h2>
 *
 * <p>Concrete providers must implement:</p>
 * <ul>
 *   <li>{@link #createMemory(int, long)}: Create a block of native memory and return its {@link RAM}</li>
 *   <li>{@link #deallocate(NativeRef)}: Free native resources for the given reference</li>
 * </ul>
 * <p>A provider whose backend occupies something other than the element count (at least one)
 * times {@link #getNumberSize()} also overrides {@link #getAllocationSize(int)}.</p>
 *
 * <h2>Common Subclasses</h2>
 * <ul>
 *   <li>CLMemoryProvider: OpenCL memory allocation (cl_mem)</li>
 *   <li>MetalMemoryProvider: Metal buffer allocation (MTLBuffer)</li>
 *   <li>CudaMemoryProvider: CUDA device or managed allocation (CUDeviceBuffer)</li>
 *   <li>NativeMemoryProvider: JNI direct buffer allocation (ByteBuffer)</li>
 * </ul>
 *
 * @param <T> RAM type specific to this provider
 * @see RAM
 * @see NativeRef
 * @see MemoryProvider
 */
public abstract class HardwareMemoryProvider<T extends RAM> extends AbstractMemoryProvider<T> implements ConsoleFeatures {
	/** If true, deallocation is deferred to a background queue rather than happening synchronously. */
	public static boolean queueDeallocation = false;

	/**
	 * Whether an allocation larger than a provider's large-allocation threshold is logged,
	 * controlled by the {@code AR_HARDWARE_ALLOCATION_LOGGING} system property.
	 *
	 * <p>Shared by every {@link HardwareMemoryProvider}; each passes its own byte threshold to
	 * {@link #logLargeAllocation(int, long)} rather than keeping its own copy of this flag and
	 * of the log it gates.</p>
	 */
	public static boolean enableLargeAllocationLogging =
			SystemUtils.isEnabled("AR_HARDWARE_ALLOCATION_LOGGING").orElse(false);

	/** Thread-local factory for generating human-readable names for allocated memory regions. */
	protected static ThreadLocal<IntFunction<String>> memoryName;

	static {
		memoryName = new ThreadLocal<>();
	}

	/** Tracks all currently allocated memory blocks by their native pointer. */
	private volatile ConcurrentHashMap<Long, NativeRef<T>> allocated;
	/**
	 * How long a release may be held back waiting for the kernels using that
	 * memory to finish. Past this the memory is released anyway: a reference
	 * count that is never returned would otherwise hold the block for the life
	 * of the process, turning a crash into a leak.
	 */
	public static long deferredReleaseTimeoutMs = 30_000;

	/** How often deferred releases are reconsidered. */
	private static final long DEFERRED_SWEEP_INTERVAL_MS = 100;

	/**
	 * How many garbage collections {@link #reclaim(long)} requests before an
	 * allocation that would exceed the memory ceiling is rejected.
	 */
	public static int reclaimAttempts = 10;

	/** How long {@link #reclaim(long)} waits after each collection for releases to complete. */
	public static long reclaimWaitMs = 100;

	/**
	 * How many allocation sites {@link #memoryMaxReached(long)} lists
	 * when an allocation is rejected at the memory ceiling, taken from
	 * {@code AR_HARDWARE_ALLOCATION_REPORT_SITES} when it is set.
	 */
	public static int reportedAllocationSites =
			SystemUtils.getInt("AR_HARDWARE_ALLOCATION_REPORT_SITES").orElse(10);

	/** The completion of the {@link #collectionPass()} running now, or null when there is none. */
	private final AtomicReference<LatchSemaphore> runningPass = new AtomicReference<>();

	/** Priority queue of memory blocks pending deallocation, ordered by size (largest first). */
	private PriorityBlockingQueue<PendingRelease<T>> deallocationQueue;

	/**
	 * Number of references the submit thread has taken off the {@link #referenceQueue} and
	 * finished handling. Tests wait on this rather than on the reference queue itself, which
	 * returns references in last-in, first-out order.
	 */
	private final AtomicLong collectedHandled = new AtomicLong();

	/** Number of loop iterations (queue poll plus deferred sweep) the process thread has completed. */
	private final AtomicLong processIterations = new AtomicLong();

	/** Releases held back while kernels are still using the memory, by address. */
	private final ConcurrentHashMap<Long, DeferredRelease<T>> deferred = new ConcurrentHashMap<>();
	/** Reference queue populated by the GC when tracked {@link RAM} objects become unreachable. */
	private ReferenceQueue<T> referenceQueue;
	/** True while this provider is being destroyed; suppresses further allocations and error logging. */
	private volatile boolean destroying;

	/** True once {@link #destroy()} has run; see {@link #isDestroyed()}. */
	private volatile boolean destroyed;

	/**
	 * Registered by {@link #onFullyReleased(Runnable)}; run once every block retained
	 * through {@link #destroy()} has actually been released.
	 */
	private Runnable onFullyReleased;

	/**
	 * Count of allocations that have reserved a lease via {@link #beginAllocation()} but
	 * have not yet reached {@link #endAllocation()}. While positive, {@link #destroy()} may
	 * still run to completion, but the {@link #onFullyReleased(Runnable)} callback is held
	 * back so a backend resource that an in-flight allocation is about to use (or register)
	 * is not released out from under it.
	 */
	private int pendingAllocations;

	/** The bytes of every live block, their peak, and the ceiling they are held under. */
	private final MemoryBudget budget;

	/**
	 * Initializes allocation tracking and starts the background deallocation threads.
	 *
	 * @param memoryMax the most bytes this provider may have allocated at once
	 */
	public HardwareMemoryProvider(long memoryMax) {
		this.budget = new MemoryBudget(memoryMax);
		this.allocated = new ConcurrentHashMap<>();
		this.deallocationQueue = new PriorityBlockingQueue<>(100,
				Comparator.comparing((PendingRelease<T> pending) -> pending.ref().getSize()).reversed());
		this.referenceQueue = new ReferenceQueue<>();

		Thread deallocationSubmit = new Thread(() -> {
			while (true) {
				NativeRef<T> ref;

				try {
					ref = (NativeRef<T>) getReferenceQueue().remove();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}

				try {
					submitCollected(ref);
				} catch (Exception e) {
					warn(e.getMessage());
				} finally {
					collectedHandled.incrementAndGet();
				}
			}
		}, getClass().getSimpleName() + " Deallocation Submit Thread");
		deallocationSubmit.setDaemon(true);

		Thread deallocationProcess = new Thread(() -> {
			while (true) {
				try {
					PendingRelease<T> pending = getDeallocationQueue()
							.poll(DEFERRED_SWEEP_INTERVAL_MS, TimeUnit.MILLISECONDS);
					if (pending != null) deallocateNow(pending.ref(), pending.origin());

					sweepDeferred();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				} catch (Exception e) {
					warn(e.getMessage());
				} finally {
					processIterations.incrementAndGet();
				}
			}
		}, getClass().getSimpleName() + " Deallocation Process Thread");
		deallocationProcess.setDaemon(true);

		deallocationSubmit.start();
		deallocationProcess.start();
	}

	/**
	 * Tries to make room for an allocation that would otherwise exceed this provider's memory
	 * ceiling. Native memory is released only after the garbage collector has found its
	 * {@link RAM} unreachable and the reference has been dequeued, but the Java objects that hold
	 * large native blocks are themselves small, so heap pressure alone may not trigger a
	 * collection before the native ceiling is reached; a workload that discards gigabytes of
	 * temporary device memory per iteration would then fail although almost all of that memory is
	 * garbage. This method requests a collection and waits briefly for the resulting releases,
	 * repeating up to {@link #reclaimAttempts} times, until the bytes can be reserved.
	 *
	 * <p>The reservation is attempted once after each collection, so the room a collection makes
	 * is claimed as it is found. The caller is expected to have attempted it before calling this
	 * method.</p>
	 *
	 * <p>Each attempt waits for one {@link #collectionPass() collection pass}, and passes are
	 * shared: when several allocations reach the ceiling together, one of them requests the
	 * collection and the others wait for that same pass to finish, instead of each running its
	 * own sequence of full collections. A joined pass may have collected before memory released
	 * just now became unreachable; the reservation retried after the next pass finds it.
	 * Requiring a fresh pass instead would make callers arriving at different times alternate
	 * passes rather than share them.</p>
	 *
	 * <p>It must be called without holding this provider's monitor, which the deallocation path
	 * may need.</p>
	 *
	 * @param bytes the bytes to reserve
	 * @return whether the bytes were reserved after reclaiming
	 */
	private boolean reclaim(long bytes) {
		for (int i = 0; i < reclaimAttempts; i++) {
			if (!collectionPass()) return false;
			if (budget.tryReserve(bytes)) return true;
		}

		return false;
	}

	/**
	 * Waits for one collection pass: a {@link #collectGarbage() garbage collection} followed by
	 * {@link #reclaimWaitMs} for the releases it causes. When another thread is already running a
	 * pass, this waits for that pass to complete rather than starting another, so concurrent
	 * reclaimers do not multiply the number of full collections requested.
	 *
	 * <p>A pass whose collection fails fails for every thread waiting on it: the failure is
	 * recorded on the pass and rethrown by {@link LatchSemaphore#waitFor()}, so no waiter
	 * proceeds as though memory had been collected.</p>
	 *
	 * @return {@code false} if the thread was interrupted while waiting
	 */
	private boolean collectionPass() {
		LatchSemaphore pass = new LatchSemaphore(1);
		LatchSemaphore running = runningPass.compareAndExchange(null, pass);
		if (running != null) {
			running.waitFor();
			return !Thread.currentThread().isInterrupted();
		}

		try {
			collectGarbage();
			Thread.sleep(reclaimWaitMs);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (RuntimeException | Error e) {
			pass.fail(e);
			throw e;
		} finally {
			// Cleared first, so that a thread this releases cannot find the finished pass running
			runningPass.set(null);
			pass.countDown();
		}
	}

	/**
	 * Waits for one collection pass that starts after this call. A pass that is already running
	 * may have collected before memory released just now became unreachable, so unlike
	 * {@link #reclaim(long)} this lets such a pass finish and then runs, or joins,
	 * the next one. It is for a caller that clears its record of released memory once, against
	 * this pass, and so cannot retry as {@link #reclaim(long)} does.
	 *
	 * @return {@code false} if the thread was interrupted while waiting
	 */
	protected boolean collectReleased() {
		LatchSemaphore running = runningPass.get();
		if (running != null) {
			running.waitFor();
			if (Thread.currentThread().isInterrupted()) return false;
		}

		return collectionPass();
	}

	/**
	 * Requests a garbage collection, so that unreachable {@link RAM} is found and its native
	 * memory released. Called once per {@link #collectionPass() collection pass}, by the thread
	 * that runs it.
	 */
	protected void collectGarbage() {
		System.gc();
	}

	/**
	 * Allocates a block of {@code size} elements.
	 *
	 * <p>This is the only way a block of this provider comes to exist, so none can be allocated
	 * without being counted (see "Memory Accounting" above). The block's
	 * {@link #getAllocationSize(int) bytes} are reserved first, reclaiming unreachable
	 * allocations if they do not fit; the backend is then asked for the block through
	 * {@link #createMemory(int, long)}; and the block is registered. When the allocation fails, the
	 * bytes are returned unless the backend is left with a block that has not been freed.</p>
	 *
	 * <p>A {@link #beginAllocation() lease} is held throughout, so a concurrent
	 * {@link #destroy()} cannot cause the backend resources this depends on to be released until
	 * the block has either been registered or freed again. No monitor is held while memory is
	 * reclaimed, since the releases being waited for may need it.</p>
	 *
	 * @param size the number of elements to allocate
	 * @return the allocated block
	 * @throws HardwareException     if the block does not fit under the memory ceiling
	 * @throws IllegalStateException if this provider is being destroyed or has been destroyed
	 */
	@Override
	public final T allocate(int size) {
		long bytes = getAllocationSize(size);
		beginAllocation();

		try {
			reserve(bytes);
			return createReserved(size, bytes);
		} finally {
			endAllocation();
		}
	}

	/**
	 * Returns the bytes a block of {@code size} elements occupies, which is what is counted for
	 * it and what {@link #createMemory(int, long)} is then asked to create. A provider that grants
	 * more than was asked for returns what it grants, and one whose backend cannot hold a block of
	 * this size may reject it here, before anything is reserved.
	 *
	 * <p>A block of no elements occupies the bytes of one. A backend asked for zero bytes may
	 * refuse, or return no address, and blocks are tracked by address, so two such blocks held at
	 * once could not be told apart.</p>
	 *
	 * @param size the number of elements to allocate
	 * @return the bytes the block will occupy
	 */
	protected long getAllocationSize(int size) {
		return (long) getNumberSize() * (size == 0 ? 1 : size);
	}

	/**
	 * Creates a block of native memory, for which {@link #allocate(int)} has already reserved the
	 * bytes. An implementation only obtains the block from its backend: the caller counts it,
	 * registers it, and returns the reservation if this method throws. It is called without this
	 * provider's monitor held.
	 *
	 * @param size  the number of elements the block holds
	 * @param bytes the bytes reserved for it, which is how large the block must be
	 * @return the new block, reporting a {@linkplain RAM#getSize() size} of {@code bytes}
	 */
	protected abstract T createMemory(int size, long bytes);

	/**
	 * Creates and registers a block whose bytes have been reserved. The reservation is returned
	 * if the block cannot be created, or once it has been refused and freed. If the block exists
	 * but the reference it would be freed through cannot be built, the bytes stay counted.
	 *
	 * @param size  the number of elements the block holds
	 * @param bytes the bytes reserved for it
	 * @return the registered block
	 * @throws IllegalStateException if the block does not occupy the reserved bytes, or the
	 *                               provider is being destroyed or has been destroyed
	 */
	private T createReserved(int size, long bytes) {
		T mem;

		try {
			mem = createMemory(size, bytes);
		} catch (RuntimeException | Error e) {
			budget.release(bytes);
			throw e;
		}

		NativeRef<T> ref = nativeRef(mem);
		if (ref.getSize() != bytes) {
			budget.revise(bytes, ref.getSize());
			throw discard(ref, new IllegalStateException(
					mem + " does not occupy the " + bytes + " bytes reserved for it"));
		}

		register(mem, ref);
		return mem;
	}

	/**
	 * Reserves {@code bytes} against this provider's ceiling. When they do not fit, unreachable
	 * allocations are first {@link #reclaim(long) reclaimed} and the reservation is
	 * retried after each collection. A request larger than the whole ceiling can never fit, so
	 * it is rejected at once without reclaiming anything.
	 *
	 * @param bytes the bytes to reserve
	 * @throws HardwareException if the bytes do not fit
	 */
	private void reserve(long bytes) {
		if (budget.tryReserve(bytes)) return;

		if (bytes > getMemoryMax() || !reclaim(bytes)) {
			throw memoryMaxReached(bytes);
		}
	}

	/**
	 * Reports an allocation rejected at this provider's memory ceiling and returns the
	 * exception to throw for it. The report names the request, the bytes in use, and the
	 * live allocations grouped by the site that allocated them (see
	 * {@link #describeAllocations(int)}), so that the memory holding the ceiling can be
	 * attributed when the failure happens rather than only at shutdown.
	 *
	 * @param requested the bytes the rejected allocation asked for
	 * @return the exception to throw
	 */
	private HardwareException memoryMaxReached(long requested) {
		warn("Allocation of " + requested + " bytes rejected with " + getAllocatedMemory() + " of " +
				getMemoryMax() + " bytes in use\n" + describeAllocations(reportedAllocationSites));
		return new HardwareException("Memory Max Reached");
	}

	/**
	 * Logs an allocation of {@code size} elements when {@link #enableLargeAllocationLogging} is
	 * set and its size in bytes is larger than {@code thresholdBytes}, as a whole number of
	 * megabytes.
	 *
	 * <p>The element count is converted to bytes here, with {@link #getAllocationSize(int)}, so
	 * the size logged is the size counted for the block, every caller passes the same element
	 * count its backend allocates, and the byte comparison is made in one place. A threshold of
	 * {@code n * 1024 * 1024} therefore means "larger than n MB" whatever the size of one
	 * element. Comparing the element count directly against a byte threshold instead would make
	 * the effective size at which an allocation is logged depend on the precision in use, which
	 * is the defect this shared method removes from the providers that each used to gate this
	 * log themselves.</p>
	 *
	 * @param size           the size of the allocation in elements
	 * @param thresholdBytes the byte threshold above which an allocation is logged
	 * @return whether the allocation was logged
	 */
	protected boolean logLargeAllocation(int size, long thresholdBytes) {
		long bytes = getAllocationSize(size);
		if (!enableLargeAllocationLogging || bytes <= thresholdBytes) return false;

		log("Allocating " + bytes / 1024 / 1024 + "mb");
		return true;
	}

	/**
	 * Returns the bytes this provider has allocated and not yet released, as defined under
	 * "Memory Accounting" in the documentation of this class.
	 *
	 * @return the allocated bytes
	 */
	public final long getAllocatedMemory() { return budget.getReserved(); }

	/**
	 * Returns the largest value {@link #getAllocatedMemory()} has had since this provider was
	 * created or since the last {@link #resetPeakAllocatedMemory()}. Releasing memory does not
	 * lower it. Unlike sampling {@link #getAllocatedMemory()} from another thread, it cannot miss
	 * a short spike.
	 *
	 * @return the peak allocated bytes
	 */
	public final long getPeakAllocatedMemory() { return budget.getPeak(); }

	/**
	 * Starts a new measurement of {@link #getPeakAllocatedMemory()}: the peak becomes the
	 * bytes allocated now, and rises from there as allocations are made. Nothing else lowers the
	 * peak. An allocation that races with the reset is counted wholly before or wholly after it.
	 * {@link #getAddedMemory()} and {@link #getPeakAddedMemory()} start again from 0.
	 */
	public final void resetPeakAllocatedMemory() { budget.resetPeak(); }

	/**
	 * Returns the bytes held by the blocks registered since the last
	 * {@link #resetPeakAllocatedMemory()} (or since this provider was created) and not yet
	 * released. Releasing a block registered before the reset does not lower it, as it lowers
	 * {@link #getAllocatedMemory()}. Bytes reserved for a block still being created do not count.
	 *
	 * @return the added bytes
	 */
	public final long getAddedMemory() { return budget.getAdded(); }

	/**
	 * Returns the largest value {@link #getAddedMemory()} has had since the last
	 * {@link #resetPeakAllocatedMemory()}: the most held at once by the blocks registered since
	 * then, exact as {@link #getPeakAllocatedMemory()} is, and not offset by the release of
	 * memory that existed before the reset.
	 *
	 * @return the peak added bytes
	 */
	public final long getPeakAddedMemory() { return budget.getPeakAdded(); }

	/** Returns the most bytes this provider may have allocated at once. */
	public final long getMemoryMax() { return budget.getMax(); }

	/**
	 * Describes the blocks this provider currently holds, grouped by the stack trace
	 * recorded when each was allocated and ordered by the bytes each site holds, largest
	 * first. Allocation sites are recorded only when {@link RAM#allocationTraceFrames}
	 * ({@code AR_HARDWARE_ALLOCATION_TRACE_FRAMES}) is positive; blocks allocated without
	 * a recorded site are reported together.
	 *
	 * @param sites the most allocation sites to list; a negative value lists none, so that
	 *              reporting can never replace the exception this is called to produce
	 * @return a multi-line description of the live allocations
	 */
	public String describeAllocations(int sites) {
		Map<List<StackTraceElement>, LongSummaryStatistics> bySite = allocated.values().stream()
				.collect(Collectors.groupingBy(ref -> ref.getAllocationStackTrace() == null ?
								List.<StackTraceElement>of() : List.of(ref.getAllocationStackTrace()),
						Collectors.summarizingLong(NativeRef::getSize)));

		StringBuilder out = new StringBuilder();
		out.append(bySite.values().stream().mapToLong(LongSummaryStatistics::getCount).sum())
				.append(" blocks holding ")
				.append(bySite.values().stream().mapToLong(LongSummaryStatistics::getSum).sum())
				.append(" bytes from ").append(bySite.size()).append(" allocation sites");

		bySite.entrySet().stream()
				.sorted(Comparator.comparingLong((Map.Entry<List<StackTraceElement>, LongSummaryStatistics> e) ->
						e.getValue().getSum()).reversed())
				.limit(Math.max(0, sites))
				.forEach(site -> {
					out.append("\n").append(site.getValue().getSum()).append(" bytes in ")
							.append(site.getValue().getCount()).append(" blocks");
					if (site.getKey().isEmpty()) {
						out.append(" allocated where no site was recorded");
					} else {
						site.getKey().forEach(frame -> out.append("\n\tat ").append(frame));
					}
				});

		if (bySite.containsKey(List.of())) {
			out.append("\nSet AR_HARDWARE_ALLOCATION_TRACE_FRAMES to record allocation sites");
		}

		return out.toString();
	}

	/** Returns the reference queue used to receive GC notifications for collected {@link RAM} objects. */
	protected ReferenceQueue<T> getReferenceQueue() { return referenceQueue; }

	/** Returns the deallocation queue where blocks are placed pending background release. */
	private PriorityBlockingQueue<PendingRelease<T>> getDeallocationQueue() { return deallocationQueue; }

	/**
	 * Handles a reference the garbage collector has enqueued. A reference that has already
	 * been claimed for release (by an explicit release that finished, or is finishing, the
	 * job) is dropped: the collector reporting a block its owner already released is the
	 * expected outcome, not a double free.
	 *
	 * @param ref the reference taken off the reference queue
	 */
	private void submitCollected(NativeRef<T> ref) {
		if (ref.isFreed()) return;

		if (queueDeallocation) {
			getDeallocationQueue().put(new PendingRelease<>(ref, ReleaseOrigin.COLLECTED));
		} else {
			deallocateNow(ref, ReleaseOrigin.COLLECTED);
		}
	}

	/**
	 * Returns how many references the submit thread has taken off the reference queue and
	 * finished handling. Exposed for tests, which cannot rely on the order in which a
	 * {@link ReferenceQueue} returns references.
	 *
	 * @return the number of collected references handled so far
	 */
	long getCollectedHandledCount() { return collectedHandled.get(); }

	/**
	 * Returns how many loop iterations the deallocation process thread has completed. Each
	 * iteration polls the deallocation queue and then sweeps the deferred releases, so once
	 * this count has advanced by two past a given moment, at least one complete sweep has
	 * started and finished after it.
	 *
	 * @return the number of completed process-thread iterations
	 */
	long getProcessIterationCount() { return processIterations.get(); }

	/**
	 * Returns all currently allocated memory blocks, sorted by size in descending order.
	 *
	 * <p>Each {@link NativeRef} carries the block's size and, when
	 * {@link RAM#allocationTraceFrames} is set, its allocation stack trace — enough
	 * for a caller to attribute live device memory to allocation sites when
	 * diagnosing accumulation (see {@code HardwareException} "Memory Max Reached").</p>
	 *
	 * @return List of native references for all allocated blocks
	 */
	public List<NativeRef<T>> getAllocated() {
		return allocated.values().stream()
				.sorted(Comparator.comparing(NativeRef<T>::getSize).reversed())
				.toList();
	}

	/** Returns the number of memory blocks currently allocated and tracked by this provider. */
	public int getAllocatedCount() { return allocated.size(); }

	/**
	 * Deallocates the given memory block immediately, or logs a warning if it cannot be found.
	 *
	 * <p>{@code mem} is kept strongly reachable until the release has finished. Nothing reads it
	 * after its reference is looked up, so without the fence the garbage collector could find it
	 * unreachable while the native release is still running and enqueue its reference, sending
	 * the same block down the collected path in parallel.</p>
	 *
	 * @param mem The memory block to deallocate
	 */
	private void deallocateNow(T mem) {
		try {
			NativeRef<T> ref = getNativeRef(mem);
			if (ref == null) {
				if (mem.isActive()) {
					warn("Attempting to deallocate untracked memory " + mem);
				}

				return;
			}

			deallocateNow(ref, ReleaseOrigin.EXPLICIT);
		} finally {
			Reference.reachabilityFence(mem);
		}
	}

	/**
	 * Deallocates a memory block identified by its native reference.
	 *
	 * <p>A block that {@link KernelMemoryGuard} reports as still in use by a
	 * kernel is not freed now: the release is held back and reconsidered once
	 * the kernel has finished. Only a release held back past
	 * {@link #deferredReleaseTimeoutMs} is carried out anyway, with a warning,
	 * on the grounds that a reference count which never comes back would
	 * otherwise hold the block for the life of the process.</p>
	 *
	 * <p>That timeout is a backstop and not a working part: a kernel finishes
	 * in milliseconds, so reaching it means a count was taken and never given
	 * back. It fired constantly on an earlier attempt at this, which is how the
	 * leak behind it was found — a run of it that warns is reporting a defect
	 * somewhere else, not doing its job.</p>
	 *
	 * <p>Note: for the GC-driven deallocation path, the guard's strong references
	 * to active RAMs should normally prevent the underlying phantom reference
	 * from being enqueued in the first place. A deferral here from the GC path
	 * would therefore indicate either a race window between reference-queue
	 * enqueuing and guard release, or a bug in the guard's accounting.</p>
	 *
	 * <p>A {@link ReleaseOrigin#COLLECTED collected} request for a reference that has already
	 * been claimed returns at once. The check comes before the deferral decision because
	 * {@link #deferred} is keyed by address: a stale reference whose address now belongs to a
	 * new block that a kernel holds would otherwise be deferred in that block's place.</p>
	 *
	 * <p>A collected request that finds the kernel finished before the sweep does completes the
	 * release already held back for that reference, under the origin of the request that was held
	 * back ({@link #takeHeldBackOrigin}): memory its owner asked to release was not leaked,
	 * whichever thread frees it.</p>
	 *
	 * @param ref    Native reference to the memory block to deallocate
	 * @param origin where the release request came from
	 */
	private void deallocateNow(NativeRef<T> ref, ReleaseOrigin origin) {
		if (origin == ReleaseOrigin.COLLECTED && ref.isFreed()) return;
		if (deferIfInUse(ref, origin)) return;

		releaseNow(ref, origin == ReleaseOrigin.COLLECTED ? takeHeldBackOrigin(ref) : origin);
	}

	/**
	 * Takes over the release held back for the given reference, if there is one, so that the
	 * sweep no longer attempts it, and returns the origin of the request that was held back.
	 *
	 * @param ref the reference the collector has reported
	 * @return the origin of the release taken over, or {@link ReleaseOrigin#COLLECTED} if none
	 *         was held back for this reference
	 */
	private ReleaseOrigin takeHeldBackOrigin(NativeRef<T> ref) {
		DeferredRelease<T> held = deferred.get(ref.getAddress());
		boolean taken = held != null && held.ref() == ref && deferred.remove(ref.getAddress(), held);
		return taken ? held.origin() : ReleaseOrigin.COLLECTED;
	}

	/**
	 * Releases the block behind the given reference, once it has been decided
	 * that releasing it is safe.
	 *
	 * <p>The block is freed before its entry is removed, so that nothing observes this
	 * provider as fully released while a native free is still in progress. In the
	 * interval between the two, the allocator may already have handed the same address
	 * to a new allocation, which {@link #allocate(int)} registers under the same key.
	 * The removal therefore takes out this reference's own entry only, compared by
	 * identity, since {@link NativeRef} equality is by address and size and would
	 * match the new allocation's entry as well. A held-back release of this same
	 * reference is removed in the same way, so that a stale entry neither re-attempts
	 * the freed block nor occupies the address when a new block placed there needs to
	 * be held back.</p>
	 *
	 * <p>When the claim is lost, the block is already being freed (or has been) by
	 * another request. That is reported as a double free only when both requests were
	 * {@link ReleaseOrigin#EXPLICIT explicit}: an owner releasing memory the collector
	 * also reported, in either order, is the expected overlap of the two paths, and
	 * reporting it would spend the bounded detail budget of {@link #warnDoubleFree}
	 * on events that are not ownership bugs.</p>
	 *
	 * <p>After a successful explicit release the reference is
	 * {@linkplain java.lang.ref.Reference#clear() cleared}, so the collector cannot
	 * enqueue it afterwards. That happens only after the identity-checked removal from
	 * {@link #allocated}: {@link #getNativeRef(RAM)} matches entries with
	 * {@code refersTo}, and a reference cleared while still tracked would make a
	 * concurrent lookup report the block as untracked instead of losing the claim.</p>
	 *
	 * <p>This is the only place an existing block's bytes are returned. The claim makes that
	 * happen once per block, and only after the backend has freed it: when that fails, the block
	 * stays tracked and counted, and its release can be attempted again.</p>
	 *
	 * @param ref    Native reference to the memory block to free
	 * @param origin where the release request came from
	 */
	private void releaseNow(NativeRef<T> ref, ReleaseOrigin origin) {
		if (!ref.tryClaimFreed(origin)) {
			if (origin.isDoubleFreeAfter(ref.getFreedBy())) {
				warnDoubleFree(ref);
			}

			return;
		}

		boolean released = false;
		try {
			deallocate(ref);
			released = true;
		} finally {
			if (released) {
				budget.release(ref.getSize(), ref.getMeasurement());
				allocated.computeIfPresent(ref.getAddress(), (address, current) -> current == ref ? null : current);
				deferred.computeIfPresent(ref.getAddress(), (address, current) -> current.ref() == ref ? null : current);
				if (origin == ReleaseOrigin.EXPLICIT) ref.clear();
				notifyIfFullyReleased();
			} else {
				ref.unclaimFreed();
			}
		}
	}

	/**
	 * Registers a callback to run once every block that {@link #destroy()} retained
	 * has actually been released (including one retained after destruction and freed
	 * as a leaked block, but never one still blocked awaiting a kernel via
	 * {@link #deferIfInUse}, since that resolves through this same release path). If
	 * nothing is currently tracked, the callback runs immediately.
	 *
	 * <p>This lets a backend whose device/context resource the retained blocks point
	 * into keep that resource alive until the blocks are truly gone, instead of
	 * releasing it out from under blocks this provider promised would remain valid.
	 * Only one callback may be registered at a time.</p>
	 *
	 * @param action the action to run once every retained block is released
	 */
	public synchronized void onFullyReleased(Runnable action) {
		if (allocated.isEmpty() && pendingAllocations == 0) {
			action.run();
		} else {
			this.onFullyReleased = action;
		}
	}

	/**
	 * Runs and clears the {@link #onFullyReleased} callback once the tracked
	 * allocation map has been drained and no allocation is still in flight
	 * (see {@link #beginAllocation()}), so the callback fires exactly once.
	 */
	private void notifyIfFullyReleased() {
		Runnable action;

		synchronized (this) {
			if (pendingAllocations > 0 || !allocated.isEmpty() || onFullyReleased == null) return;
			action = onFullyReleased;
			onFullyReleased = null;
		}

		action.run();
	}

	/**
	 * Reserves a lease for an allocation that is about to create its backend resource
	 * (e.g. an OpenCL buffer or Metal buffer) outside of any lock this provider holds.
	 * While the lease is held, {@link #onFullyReleased(Runnable)}'s callback cannot fire,
	 * so a backend resource (an OpenCL context, a Metal device) that this allocation's
	 * backend call or subsequent registration depends on
	 * cannot be released underneath it — even if {@link #destroy()} runs concurrently.
	 *
	 * <p>Must be paired with {@link #endAllocation()} once the backend call and any
	 * registration attempt have both finished, whether they succeeded or failed.</p>
	 *
	 * @throws IllegalStateException if this provider is being destroyed or has been destroyed
	 */
	protected synchronized void beginAllocation() {
		if (destroying || destroyed) {
			throw new IllegalStateException("Cannot allocate as the provider " +
					(destroying ? "is being destroyed" : "has been destroyed"));
		}

		pendingAllocations++;
	}

	/**
	 * Releases the lease reserved by {@link #beginAllocation()}. If this was the last
	 * outstanding lease, re-evaluates whether the {@link #onFullyReleased(Runnable)}
	 * callback should now fire.
	 */
	protected synchronized void endAllocation() {
		pendingAllocations--;
		notifyIfFullyReleased();
	}

	/**
	 * Holds back a release while kernels are still reading the memory.
	 *
	 * <p>The memory is not freed now; it is remembered and reconsidered by the
	 * deallocation thread until the kernels using it have finished, at which
	 * point it is released normally. This is a deferral and not a wait — the
	 * caller returns immediately — because the thread asking for the release
	 * may well be the one that has to finish the kernel first, and holding it
	 * here would stop the very work that would let the memory go.</p>
	 *
	 * <p>Deferral is skipped while the provider is being destroyed, where
	 * nothing further will run to release the memory later.</p>
	 *
	 * <p>The held-back release remembers the origin of the request that created it, which is
	 * the origin the eventual release is attempted under. When several requests for the same
	 * address are held back, the first one's entry is kept.</p>
	 *
	 * @param ref    the reference whose release was requested
	 * @param origin where the release request came from
	 * @return {@code true} if the release was held back
	 */
	private boolean deferIfInUse(NativeRef<T> ref, ReleaseOrigin origin) {
		if (destroying || reservations(ref.getAddress()).isReleasable()) return false;

		deferred.computeIfAbsent(ref.getAddress(),
				k -> new DeferredRelease<>(ref, origin, System.currentTimeMillis()));
		return true;
	}

	/**
	 * Reconsiders every release being held back: frees those whose kernels have
	 * finished, and frees the rest anyway once they have waited too long.
	 *
	 * <p>The timeout exists because a reference count that is never returned —
	 * a dispatch that died without releasing its guard — would otherwise hold
	 * the block forever. Freeing it is the old behavior, and is announced,
	 * because from here on a kernel still holding that address would read
	 * memory that is gone.</p>
	 *
	 * <p>A {@linkplain ReservationState#isLeased() scheduling lease} is exempt from
	 * the timeout: it covers the scheduling-to-execution window of a deferred dispatch or copy
	 * waiting on a foreign dependency, which may legitimately outlast the backstop that a
	 * millisecond-scale kernel execution never reaches. Such a block keeps being held back
	 * until the lease is given back when the deferred work settles, and its timeout is restarted
	 * on every sweep while the lease is held, so that once the lease hands off to the execution
	 * guard that runs the scheduled work, the guard receives its own full timeout window rather
	 * than one already consumed by the scheduling wait.</p>
	 *
	 * @see SweepAction#forRelease(ReservationState, long, long, long)
	 */
	private void sweepDeferred() {
		if (deferred.isEmpty()) return;

		for (DeferredRelease<T> release : List.copyOf(deferred.values())) {
			NativeRef<T> ref = release.ref();
			long address = ref.getAddress();
			long now = System.currentTimeMillis();
			boolean expired = now - release.deferredAt() >= deferredReleaseTimeoutMs;

			SweepAction action = SweepAction.forRelease(reservations(address),
					release.deferredAt(), now, deferredReleaseTimeoutMs);

			if (action == SweepAction.HOLD) continue;
			if (action == SweepAction.RESET) {
				deferred.replace(address, release, release.restartedAt(now));
				continue;
			}

			if (!deferred.remove(address, release)) continue;

			KernelMemoryGuard guard = kernelMemoryGuard();
			if (expired && guard != null) {
				guard.warnIfReserved(getClass().getSimpleName() + " (held for " +
								deferredReleaseTimeoutMs + "ms)",
						address, ref.getAllocationStackTrace());
			}

			releaseNow(ref, release.origin());
		}
	}

	/**
	 * Returns the guard of the local {@link Hardware}, if there is one yet.
	 *
	 * @return the kernel memory guard, or {@code null} before hardware is available
	 */
	private KernelMemoryGuard kernelMemoryGuard() {
		Hardware hw = Hardware.getLocalHardware();
		return hw == null ? null : hw.getKernelMemoryGuard();
	}

	/**
	 * Returns the reservations kernels and scheduling leases currently hold on the given
	 * address, both read at the same moment. Every decision to hold a release back, and
	 * every sweep of held-back releases, asks this method.
	 *
	 * <p>A subclass may override it to answer from somewhere other than the local
	 * {@link Hardware}'s {@link KernelMemoryGuard}, for example to exercise the release path
	 * without starting a hardware backend.</p>
	 *
	 * @param address the native address to test
	 * @return the reservations, or {@link ReservationState#NONE} when there is no guard
	 */
	protected ReservationState reservations(long address) {
		KernelMemoryGuard guard = kernelMemoryGuard();
		return guard == null ? ReservationState.NONE : guard.stateOf(address);
	}

	/**
	 * One release being held back, the origin of the request that held it back, and when
	 * it was first asked for.
	 *
	 * <p>Equality is identity. {@link #deferred} is keyed by address, and an address can be
	 * reused by a new block once the old one is freed, so a sweep working from a snapshot must
	 * replace or remove only the entry it read, never a newer entry for a different block that
	 * happens to sit at the same address (and that would compare equal by value whenever its
	 * size, origin and request time matched).</p>
	 *
	 * @param <R> the memory type
	 */
	private static final class DeferredRelease<R extends RAM> {
		/** The reference to release. */
		private final NativeRef<R> ref;

		/** Where the held-back request came from. */
		private final ReleaseOrigin origin;

		/** When the release was first requested, or when its timeout was last restarted. */
		private final long deferredAt;

		/**
		 * Creates a held-back release.
		 *
		 * @param ref        the reference to release
		 * @param origin     where the held-back request came from
		 * @param deferredAt when the release was requested
		 */
		DeferredRelease(NativeRef<R> ref, ReleaseOrigin origin, long deferredAt) {
			this.ref = ref;
			this.origin = origin;
			this.deferredAt = deferredAt;
		}

		/** Returns the reference to release. */
		NativeRef<R> ref() { return ref; }

		/** Returns where the held-back request came from. */
		ReleaseOrigin origin() { return origin; }

		/** Returns when the release was requested, or its timeout last restarted. */
		long deferredAt() { return deferredAt; }

		/**
		 * Returns the same release, for the same reference and origin, with its timeout
		 * restarted at the given time.
		 *
		 * @param now the time the timeout restarts from
		 * @return a new held-back release
		 */
		DeferredRelease<R> restartedAt(long now) {
			return new DeferredRelease<>(ref, origin, now);
		}
	}

	/**
	 * One release waiting on the deallocation queue in queued mode, and where it was
	 * requested from. The same reference may be queued once by an explicit release and once
	 * by the collector, and the origin decides whether the entry that loses the claim is
	 * reported.
	 *
	 * @param <R> the memory type
	 * @param ref    the reference to release
	 * @param origin where the release request came from
	 */
	private record PendingRelease<R extends RAM>(NativeRef<R> ref, ReleaseOrigin origin) { }

	/**
	 * Total prevented double-free attempts across all providers, used to cap how many are
	 * reported in full. Only an explicit release that loses its claim to another explicit
	 * release counts; a race between an explicit release and the garbage-collector path is
	 * not a double free and does not consume this budget. A prevented double free is
	 * functionally harmless — the second release is skipped, not carried out — but each full
	 * report captures and prints the current thread's whole stack trace, so the count is
	 * capped to keep the diagnostic from starving the workload if an ownership bug recurs
	 * at high frequency.
	 */
	private static final AtomicLong doubleFreeAttempts = new AtomicLong();

	/**
	 * Returns the process-wide number of prevented double frees reported so far (subject to
	 * {@link RAM#enableWarnings}). Exposed for tests, which assert on its change.
	 *
	 * @return the number of prevented double frees counted so far
	 */
	static long getDoubleFreeAttempts() { return doubleFreeAttempts.get(); }

	/** Number of prevented double frees reported in full before falling back to a periodic count. */
	private static final long DOUBLE_FREE_DETAIL_LIMIT = 64;

	/** Interval, in prevented double frees past the detail limit, between compact running-total lines. */
	private static final long DOUBLE_FREE_SUMMARY_INTERVAL = 100_000;

	/**
	 * How much of a prevented double free is reported, decided by its process-wide ordinal.
	 */
	enum DoubleFreeReport {
		/** The full report, including allocation, first-free and current stack traces. */
		DETAIL,

		/** A single compact line carrying the running total of prevented double frees. */
		SUMMARY,

		/** Nothing is reported. */
		NONE;

		/**
		 * Returns how the prevented double free with the given 1-based process-wide
		 * ordinal is reported: in full for the first {@link HardwareMemoryProvider#DOUBLE_FREE_DETAIL_LIMIT}
		 * attempts, then as a running total on every multiple of
		 * {@link HardwareMemoryProvider#DOUBLE_FREE_SUMMARY_INTERVAL}, and otherwise not at all.
		 *
		 * @param attempt the 1-based ordinal of the prevented double free
		 * @return the extent of the report
		 */
		static DoubleFreeReport forAttempt(long attempt) {
			if (attempt <= DOUBLE_FREE_DETAIL_LIMIT) return DETAIL;
			return attempt % DOUBLE_FREE_SUMMARY_INTERVAL == 0 ? SUMMARY : NONE;
		}
	}

	/**
	 * Logs a warning that a double-free of the given reference was prevented, including
	 * the allocation stack trace and (when available) the stack trace of the first
	 * successful release. Skips the warning during provider destruction, where extra
	 * deallocation attempts are routine and not bug indicators.
	 *
	 * <p>Only called when an {@link ReleaseOrigin#EXPLICIT explicit} release lost its claim
	 * to another explicit release, i.e. two owners released the same block concurrently.
	 * A claim lost to or by the garbage-collector path is the expected overlap of the two
	 * release paths and is not reported (see {@link #releaseNow(NativeRef, ReleaseOrigin)}).</p>
	 *
	 * <p>The full report — which captures and prints the current stack trace — is emitted
	 * only for the first {@link #DOUBLE_FREE_DETAIL_LIMIT} prevented double frees. Beyond
	 * that a compact running total is emitted every {@link #DOUBLE_FREE_SUMMARY_INTERVAL}
	 * attempts, so a workload that legitimately churns many buffers is not throttled by the
	 * cost of the diagnostic itself while the signal that double frees are occurring is
	 * retained.</p>
	 *
	 * @param ref The native reference whose second free was suppressed
	 */
	private void warnDoubleFree(NativeRef<T> ref) {
		if (destroying || !RAM.enableWarnings) return;

		long attempt = doubleFreeAttempts.incrementAndGet();
		DoubleFreeReport report = DoubleFreeReport.forAttempt(attempt);
		if (report == DoubleFreeReport.SUMMARY) {
			warn("Skipping double deallocate (" + attempt + " prevented so far; per-attempt"
					+ " detail suppressed after the first " + DOUBLE_FREE_DETAIL_LIMIT + ")");
		}

		if (report != DoubleFreeReport.DETAIL) return;

		warn("Skipping double deallocate of " + ref + " (address " + ref.getAddress() + ")");
		StackTraceElement[] alloc = ref.getAllocationStackTrace();
		if (alloc != null) {
			warn("\tOriginally allocated at:");
			Stream.of(alloc).forEach(stack -> warn("\t\tat " + stack));
		}
		StackTraceElement[] firstFree = ref.getFirstFreeStackTrace();
		if (firstFree != null) {
			warn("\tFirst freed at:");
			Stream.of(firstFree).forEach(stack -> warn("\t\tat " + stack));
		}
		warn("\tCurrent free attempt at:");
		Stream.of(Thread.currentThread().getStackTrace())
				.forEach(stack -> warn("\t\tat " + stack));
	}

	/**
	 * Creates a new {@link NativeRef} for the given memory block and registers it with the reference queue.
	 *
	 * @param ram The memory block to create a reference for
	 * @return New native reference tracking the memory block's lifecycle
	 */
	protected NativeRef<T> nativeRef(T ram) {
		return new NativeRef<>(ram, getReferenceQueue());
	}

	/**
	 * Returns whether the given memory has been released, and so must not be
	 * handed to anything that would read from it.
	 *
	 * <p>The registry is the authority rather than the memory object: the
	 * native types do not clear their pointer when the block behind it is
	 * freed, so a released {@link RAM} goes on reporting the same address. A
	 * block is released once its reference is gone from the registry, or once
	 * that reference has been claimed for freeing. An entry at the same address
	 * that tracks a different {@link RAM} (a later allocation the backend placed
	 * at the address after this block was freed) does not make this block live
	 * again.</p>
	 *
	 * @param mem the memory to test
	 * @return {@code true} if the memory has been released, or belongs to
	 *         another provider
	 */
	@Override
	public boolean isReleased(Memory mem) {
		if (!(mem instanceof RAM)) return false;
		if (((RAM) mem).getProvider() != this) return true;

		NativeRef<T> ref = getNativeRef((T) mem);
		return ref == null || ref.isFreed();
	}

	/**
	 * Returns whether the given range lies within the allocation it names.
	 *
	 * <p>Sizes are compared in bytes, because that is what an allocation is
	 * measured in here while a range is measured in elements.</p>
	 *
	 * <p>A {@link RAM} that does not report its size cannot be checked, and is
	 * reported as fitting rather than as failing: refusing work over a question
	 * that could not be asked would be worse than the risk it guards against.</p>
	 *
	 * @param mem    the memory the range is within
	 * @param offset the start of the range, in elements
	 * @param length the length of the range, in elements
	 * @return {@code true} if the range fits, or if the size is unknown
	 */
	@Override
	public boolean isWithinBounds(Memory mem, int offset, int length) {
		if (!(mem instanceof RAM ram)) return true;
		if (offset < 0 || length < 0) return false;

		long size;

		try {
			size = ram.getSize();
		} catch (UnsupportedOperationException e) {
			return true;
		}

		return ((long) offset + length) * getNumberSize() <= size;
	}

	/**
	 * Returns the native reference for the given memory block, validating that it belongs to this provider.
	 *
	 * <p>The allocation map is keyed by address, and the backend may hand a freed block's address
	 * to a later allocation. The entry found is therefore returned only when it tracks this very
	 * {@link RAM} instance, so that a stale handle to the freed block neither appears live nor
	 * resolves to (and can free) the allocation that replaced it. A block that is no longer
	 * {@linkplain RAM#isActive() active} has been freed by its backend, and is not looked up at
	 * all: some backends cannot report the address of a freed block.</p>
	 *
	 * @param ram Memory block to look up
	 * @return Native reference for the memory block, or {@code null} if it is not tracked
	 * @throws IllegalArgumentException if the RAM does not belong to this provider
	 */
	protected NativeRef<T> getNativeRef(T ram) {
		if (ram.getProvider() != this)
			throw new IllegalArgumentException("RAM does not belong to this provider");
		if (!ram.isActive()) return null;

		NativeRef<T> ref = allocated.get(ram.getContainerPointer());
		return ref != null && ref.refersTo(ram) ? ref : null;
	}

	/**
	 * Registers the given memory block as allocated, unless this provider no longer accepts
	 * allocations, in which case the block is discarded.
	 *
	 * @param ram The newly allocated memory block to register
	 * @param ref The reference tracking it
	 * @throws IllegalStateException if this provider is being destroyed or has been destroyed
	 */
	private synchronized void register(T ram, NativeRef<T> ref) {
		if (destroying || destroyed) {
			// The backend has already produced the block; release it, since nothing will track it
			throw discard(ref, new IllegalStateException("Cannot allocate " + ram + " as the provider " +
					(destroying ? "is being destroyed" : "has been destroyed")));
		}

		track(ref);
	}

	/**
	 * Stores the reference to a block in the allocation map. Warns if a live block is already
	 * tracked at its address (duplicate allocation). An entry whose reference has already been
	 * claimed for release is not a duplicate: the backend frees a block before its entry is
	 * removed, so it may reuse the address in between, and that stale entry is simply replaced.
	 *
	 * @param ref the reference to the block
	 */
	private void track(NativeRef<T> ref) {
		NativeRef<T> existing = allocated.get(ref.getAddress());
		if (existing != null && !existing.isFreed()) {
			warn(new IllegalStateException("Already allocated " + ref + " (" + ref.getAddress() + ")"));
		}

		ref.setMeasurement(budget.measure(ref.getSize()));
		allocated.put(ref.getAddress(), ref);
	}

	/**
	 * Frees a block that was created but is refused, through the same
	 * {@linkplain #releaseNow(NativeRef, ReleaseOrigin) release path} as any other. It is tracked
	 * while that happens, so a block the backend fails to free is neither forgotten nor
	 * uncounted: its release is attempted again once the collector finds it unreachable. The
	 * failure reaches the caller {@linkplain Throwable#addSuppressed(Throwable) suppressed} by
	 * the refusal.
	 *
	 * @param ref     the reference to the block, whose size is what is reserved for it
	 * @param refusal the reason the block is refused
	 * @return {@code refusal}, for the caller to throw
	 */
	private IllegalStateException discard(NativeRef<T> ref, IllegalStateException refusal) {
		track(ref);

		try {
			releaseNow(ref, ReleaseOrigin.EXPLICIT);
		} catch (RuntimeException e) {
			refusal.addSuppressed(e);
		}

		return refusal;
	}

	/**
	 * Frees the native resources associated with the given native reference.
	 *
	 * <p>Concrete subclasses implement this to release backend-specific resources
	 * (e.g., OpenCL buffers, Metal allocations, or JNI direct buffers). An implementation only
	 * frees the block: the caller returns its bytes once this method has completed normally.</p>
	 *
	 * @param ref Native reference identifying the memory block to free
	 */
	protected abstract void deallocate(NativeRef<T> ref);

	@Override
	public void deallocate(int size, T mem) {
		if (mem.getProvider() != this)
			throw new IllegalArgumentException();

		if (queueDeallocation) {
			NativeRef<T> ref = getNativeRef(mem);
			if (ref != null) getDeallocationQueue().put(new PendingRelease<>(ref, ReleaseOrigin.EXPLICIT));
		} else {
			deallocateNow(mem);
		}
	}

	/**
	 * Returns the thread-local memory name factory, or null if none has been set.
	 *
	 * @return Current memory naming function for this thread
	 */
	protected IntFunction<String> getMemoryName() {
		return memoryName.get();
	}

	/**
	 * Executes a callable within a named memory allocation context.
	 *
	 * <p>Sets the thread-local memory name factory for the duration of the call, then
	 * restores the previous value. Use this to annotate allocations with readable names
	 * for profiling and debugging.</p>
	 *
	 * @param <V> Return type of the callable
	 * @param name Function mapping allocation size to a human-readable name
	 * @param exec Callable to execute within the named context
	 * @return Value returned by {@code exec}
	 * @throws RuntimeException if {@code exec} throws a checked exception
	 */
	public <V> V sharedMemory(IntFunction<String> name, Callable<V> exec) {
		IntFunction<String> currentName = memoryName.get();
		IntFunction<String> nextName = name;

		try {
			memoryName.set(nextName);
			return exec.call();
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new RuntimeException(e);
		} finally {
			memoryName.set(currentName);
		}
	}

	/**
	 * Retires this provider: no further blocks may be allocated, but every block still
	 * tracked stays valid and is released the way it always would have been, when its
	 * holder is collected or destroys it.
	 *
	 * <p>Freeing the remaining blocks here would be wrong, because they are still
	 * referenced: a block that is unreferenced has already been released through the
	 * reference queue. Whatever still holds one (a cache, a value shared between a
	 * scoped context and its enclosing one) would go on reading and writing freed
	 * memory, which is how the heap gets corrupted and the process aborted long
	 * after the fact. The remaining blocks are reported so that a leak can be found,
	 * but ownership of them is kept.</p>
	 */
	@Override
	public synchronized void destroy() {
		try {
			destroying = true;

			List<NativeRef<T>> stillAllocated = new ArrayList<>();

			w: while (true) {
				try {
					stillAllocated.clear();
					allocated.values().forEach(stillAllocated::add);
					break w;
				} catch (Exception e) {
					// start over and try again if the allocated map was
					// modified while attempting to capture its contents
					warn(e.getClass().getSimpleName() + " - " + e.getMessage());
				}
			}

			stillAllocated.stream()
					.sorted(Comparator.nullsLast(Comparator.comparing(NativeRef<T>::getSize).reversed()))
					.limit(10)
					.forEach(ref -> {
						warn(ref + " was not deallocated and is retained until released");
						if (ref.getAllocationStackTrace() != null) {
							Stream.of(ref.getAllocationStackTrace())
									.forEach(stack -> warn("\tat " + stack));
						}
					});

			destroyed = true;
		} finally {
			destroying = false;
		}
	}

	/**
	 * Returns whether {@link #destroy()} has run. A destroyed provider allocates
	 * nothing further, but still releases the blocks it retained.
	 */
	public boolean isDestroyed() { return destroyed; }


	@Override
	public Console console() { return Hardware.console; }
}
