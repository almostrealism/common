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

package org.almostrealism.nio;

import io.almostrealism.code.Memory;
import io.almostrealism.code.Precision;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.jni.NativeCompiler;
import org.almostrealism.hardware.mem.DirectMemory;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.io.DistributionMetric;
import org.almostrealism.io.TimingMetric;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Memory provider for CPU-side native memory, backed by either NIO direct buffers or JNI malloc.
 *
 * <p>This provider unifies the two ways the framework allocates host-accessible native memory. Both
 * expose their contents as a {@link ByteBuffer} (through {@link DirectMemory}), so another backend
 * can move data to and from either in bulk without an intermediate array — for example an OpenCL
 * provider reading or writing the buffer directly:</p>
 *
 * <ul>
 *   <li><b>Direct mode (default)</b> allocates a {@link NativeBuffer} via
 *       {@link java.nio.ByteBuffer#allocateDirect} and supports named shared memory. Its content
 *       pointer and shared-memory mappings are produced by native operations this provider compiles
 *       at runtime, so it needs no prebuilt native library.</li>
 *   <li><b>Calloc mode</b> allocates a {@link NativeMemory} via JNI {@link Malloc}; its ByteBuffer
 *       view is produced by a runtime-compiled {@code NewDirectByteBuffer} operation
 *       ({@link NativeBufferView}). It avoids the JVM's direct-memory accounting (and the associated
 *       {@code -XX:MaxDirectMemorySize} limit and {@code System.gc()} pressure).</li>
 * </ul>
 *
 * <p>Both modes work on every platform the native backend supports.</p>
 *
 * <p>The mode is selected per instance and does not change the {@link io.almostrealism.code.MemoryProvider}
 * contract: it only affects how memory is allocated and reclaimed. Which mode the standalone native
 * provider uses by default is resolved by {@link org.almostrealism.hardware.Hardware} from
 * {@code AR_HARDWARE_NATIVE_DIRECT_BUFFERS} and threaded in through the constructor. That setting is
 * distinct from {@code AR_HARDWARE_NIO_MEMORY}, which instead shares a single host provider across
 * backends (see {@link #sharedBridge(Precision, long)}).</p>
 *
 * <h2>Native operations</h2>
 *
 * <p>The runtime-compiled JNI operations both modes rely on ({@link Malloc}, {@link Free},
 * {@link NativeRead}, {@link NativeWrite}, {@link NativeBufferView} for calloc; {@link NativeBufferPointer},
 * {@link SharedMemoryMap}, {@link SharedMemorySync}, {@link SharedMemoryUnmap} for direct buffers) are
 * owned and compiled lazily by this provider. Each op is compiled with {@link #compiler()}, which uses
 * the {@link NativeCompiler} supplied at construction or, when none was supplied (the shared-memory
 * bridge), one it constructs on first use.</p>
 *
 * <p>{@link NativeRead} and {@link NativeWrite} generate different C for each {@link Precision}, but JNI
 * binds them under a per-class symbol that carries no precision and {@link org.almostrealism.c.BaseNative}
 * loads each class once per JVM. A calloc-mode provider's first array copy therefore binds these
 * operations at this provider's precision for the whole JVM; a later calloc provider at a different
 * precision cannot reuse them, so its first copy fails fast with a {@link HardwareException} rather than
 * reading the wrong element width and overrunning its buffers. {@link Malloc}/{@link Free} are
 * precision-independent and are not guarded this way.</p>
 *
 * <h2>Reclamation</h2>
 *
 * <p>Both modes are tracked by {@link HardwareMemoryProvider} for metrics and leak detection, but they
 * are freed differently, and conflating them would double free:</p>
 *
 * <ul>
 *   <li>A {@link NativeBuffer}'s native memory is owned by the JVM's own {@code DirectByteBuffer}
 *       cleaner, which frees it when the buffer is collected. This provider therefore does
 *       <em>not</em> free it in {@link #deallocate(NativeRef)} — it only releases any shared-memory
 *       mapping and runs bookkeeping. Because a released buffer stays committed until the next
 *       collection, the provider requests one itself once enough released memory has built up
 *       (see {@link #directCollectionThreshold}).</li>
 *   <li>A {@link NativeMemory} block is owned by this provider, which frees it explicitly via JNI
 *       {@link Free} once the referent is collected.</li>
 * </ul>
 *
 * <p>The two cases are distinguished by the reference type: direct allocations are tracked with a
 * {@link NativeBufferRef}, calloc allocations with a plain {@link NativeRef}.</p>
 *
 * <p>Custom allocators and writers can be registered via
 * {@link #registerAdapter(Class, NativeBufferAllocator)} and
 * {@link #registerAdapter(Class, NativeBufferWriter)} to support cross-provider memory access into a
 * {@link NativeBuffer}.</p>
 *
 * @see NativeBuffer
 * @see NativeMemory
 * @see HardwareMemoryProvider
 */
public class NativeMemoryProvider extends HardwareMemoryProvider<RAM> {
	/*
	 * The adapter registries are declared first: the metrics below initialize Hardware,
	 * which starts the backends, and a backend registers its adapters from its own static
	 * initializer. When this class is loaded before Hardware, those registrations arrive
	 * while this class is still being initialized, so the registries must already exist.
	 */

	/** Registered custom allocators for adapting foreign memory types. */
	private static final Map<Class, NativeBufferAllocator> allocationAdapters = new HashMap<>();
	/** Registered custom writers for adapting foreign memory types. */
	private static final Map<Class, NativeBufferWriter> writeAdapters = new HashMap<>();

	/** Allocations larger than this many bytes are logged when enabled; see {@link #allocate(int)}. */
	public static long largeAllocationSize = 20L * 1024 * 1024;

	/** Timing metric tracking native memory I/O operations. */
	public static TimingMetric ioTime = Hardware.console.timing("nativeIO");

	/** Distribution metric tracking native memory allocation sizes in bytes. */
	public static DistributionMetric allocationSizes = Hardware.console.distribution("nativeAllocationSizes", 1024 * 1024);

	/** Distribution metric tracking native memory deallocation sizes in bytes. */
	public static DistributionMetric deallocationSizes = Hardware.console.distribution("nativeDeallocationSizes", 1024 * 1024);

	/**
	 * How many bytes of released direct buffers may await the JVM's cleaner before the next
	 * direct allocation requests a collection to free them.
	 *
	 * <p>{@link ByteBuffer#allocateDirect} zero-fills the buffer, so all of its memory is
	 * committed, and that memory is returned only when a collection finds the buffer unreachable.
	 * The Java objects that own large buffers are small, so heap pressure rarely causes that
	 * collection; left to itself the JVM forces one only when {@code -XX:MaxDirectMemorySize} is
	 * reached. A workload that allocates and destroys large blocks would therefore commit that much
	 * memory, however little of it is live, which on a host whose physical memory is close to that
	 * limit gets the process killed.</p>
	 *
	 * <p>A provider whose own allocation ceiling is lower uses that ceiling instead
	 * (see {@link #getDirectCollectionThreshold()}), since its live allocations alone never exceed
	 * it and released memory should not be allowed to build up to many times that much.</p>
	 */
	public static long directCollectionThreshold = 4L * 1024 * 1024 * 1024;

	/** Numeric precision for element storage in this provider's memory. */
	private final Precision precision;
	/** Maximum number of bytes that may be allocated by this provider at any one time. */
	private final long memoryMax;
	/** If true, new direct allocations use named shared memory when a memory name is available. */
	private final boolean shared;
	/** If true, allocate NIO direct buffers; if false, allocate via JNI malloc. */
	private final boolean direct;

	/** The native compiler supplied at construction; may be null (see {@link #compiler()}). */
	private final NativeCompiler compiler;
	/** The resolved compiler used to build native operations, created on first use if none was supplied. */
	private volatile NativeCompiler resolvedCompiler;

	/** JNI wrapper for malloc operations (calloc mode). */
	private Malloc malloc;
	/** JNI wrapper for free operations (calloc mode). */
	private Free free;
	/** JNI wrapper for reading from native memory (calloc mode). */
	private NativeRead read;
	/** JNI wrapper for writing to native memory (calloc mode). */
	private NativeWrite write;
	/** JNI wrapper producing a direct buffer view over calloc memory (calloc mode). */
	private NativeBufferView bufferView;

	/** Native operation returning the address of a direct buffer (direct mode). */
	private volatile NativeBufferPointer pointerOp;
	/** Native operation mapping named shared memory into a direct buffer (direct mode). */
	private SharedMemoryMap mapOp;
	/** Native operation flushing a shared-memory mapping (direct mode). */
	private SharedMemorySync syncOp;
	/** Native operation unmapping a shared-memory region (direct mode). */
	private SharedMemoryUnmap unmapOp;

	/** Total bytes currently allocated across all active memory in this provider. */
	private long memoryUsed;

	/**
	 * Bytes of private direct buffers released since this provider last requested a collection,
	 * whose native memory the JVM's cleaner may not have freed yet.
	 */
	private final AtomicLong releasedDirectBytes = new AtomicLong();

	/**
	 * Whether a thread is already requesting a direct collection, so that no second thread joins
	 * an in-flight collection pass while clearing its own released bytes (see
	 * {@link #collectReleasedDirectMemory()}).
	 */
	private final AtomicBoolean directCollecting = new AtomicBoolean();

	/**
	 * Creates the shared-memory bridge provider — a single host provider shared across backends when
	 * {@code AR_HARDWARE_NIO_MEMORY} is enabled.
	 *
	 * <p>The bridge always allocates {@link NativeBuffer} (direct mode) with named shared memory
	 * ({@code shared = true}), the configuration required for cross-backend sharing; this factory is
	 * the one enforced way to build it, so callers cannot accidentally create a non-shareable bridge.
	 * No compiler is supplied — the native operations direct buffers need are compiled on first use via
	 * {@link #compiler()}.</p>
	 *
	 * @param precision Numeric precision for elements
	 * @param memoryMax Maximum bytes that may be allocated
	 * @return a shared, direct-buffer provider suitable for use as the cross-backend bridge
	 */
	public static NativeMemoryProvider sharedBridge(Precision precision, long memoryMax) {
		return new NativeMemoryProvider(precision, memoryMax, true, null, true);
	}

	/**
	 * Creates a provider with an explicit allocation mode.
	 *
	 * @param precision Numeric precision for elements
	 * @param memoryMax Maximum bytes that may be allocated
	 * @param shared    If true, use named shared memory when a memory name is available (direct mode only)
	 * @param compiler  Native compiler for JNI operations in calloc mode; may be null in direct mode
	 * @param direct    If true, allocate NIO direct buffers; if false, allocate via JNI malloc
	 */
	public NativeMemoryProvider(Precision precision, long memoryMax, boolean shared,
								NativeCompiler compiler, boolean direct) {
		this.precision = precision;
		this.memoryMax = memoryMax;
		this.shared = shared;
		this.compiler = compiler;
		this.direct = direct;
	}

	@Override
	public String getName() { return direct ? "NIO" : "JNI"; }

	public Precision getPrecision() { return precision; }

	@Override
	public int getNumberSize() { return getPrecision().bytes(); }

	/** Returns whether this provider allocates NIO direct buffers rather than JNI malloc blocks. */
	public boolean isDirect() { return direct; }

	/** Returns whether this provider uses named shared memory (required of the cross-backend bridge). */
	public boolean isShared() { return shared; }

	/**
	 * Returns the compiler used to build this provider's native operations.
	 *
	 * <p>Uses the {@link NativeCompiler} supplied at construction when present; otherwise (the
	 * shared-memory bridge is created without one) constructs a compiler on first use. The direct-mode
	 * operations perform no numeric work, so the precision of a self-constructed compiler is immaterial.</p>
	 *
	 * @return the resolved native compiler
	 */
	protected NativeCompiler compiler() {
		NativeCompiler c = resolvedCompiler;
		if (c == null) c = initCompiler();
		return c;
	}

	/** Resolves the compiler under lock if it has not been resolved yet. */
	private synchronized NativeCompiler initCompiler() {
		if (resolvedCompiler == null) {
			resolvedCompiler = compiler != null ? compiler :
					NativeCompiler.factory(precision, false).construct();
		}

		return resolvedCompiler;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>{@code memoryUsed} is incremented before the backend allocation call, so that a
	 * rejection after the backend has already produced a block (provider destroyed) is
	 * unwound by the matching subtraction in {@link #deallocate(NativeRef)}. If the backend
	 * call itself throws before producing a block — including the lazy {@link Malloc}/compiler
	 * initialization the calloc path performs on first use — there is no {@link NativeRef} for
	 * that path to unwind through, so {@link #allocateBackend(long, Supplier)} rolls back the
	 * increment directly in that case.</p>
	 *
	 * <p>In direct mode, released buffers whose memory still awaits the JVM's cleaner are first
	 * {@link #collectReleasedDirectMemory() collected} when enough of them have built up. That
	 * happens before this provider's monitor is taken, since the collection waits for releases
	 * that may need it.</p>
	 *
	 * <p>The block is {@link #allocated(RAM) registered} once this provider's monitor is released,
	 * as the other providers register theirs, and like them under a {@link #beginAllocation()}
	 * lease. A {@link #destroy()} in between is met by the rejection path of that registration,
	 * which releases the block and so unwinds its reservation, and the lease holds back the
	 * {@link #onFullyReleased(Runnable)} callback until that has happened.</p>
	 */
	@Override
	public RAM allocate(int size) {
		if (direct) collectReleasedDirectMemory();

		beginAllocation();

		try {
			RAM mem = allocated(allocateNow(size));
			allocationSizes.addEntry(getNumberSize() * (long) size);
			return mem;
		} finally {
			endAllocation();
		}
	}

	/**
	 * Requests a collection once the bytes of released direct buffers reach
	 * {@link #getDirectCollectionThreshold()}, so that their committed memory is returned to the
	 * operating system instead of accumulating until {@code -XX:MaxDirectMemorySize} forces a
	 * collection.
	 *
	 * <p>Of concurrent callers that find the threshold reached, exactly one requests the
	 * collection; a release that changes the count while that caller is taking it does not make it
	 * give up. The other callers proceed with their allocations without waiting for the pass. That
	 * is deliberate: the threshold bounds how much released memory may stay committed, not how much
	 * may be allocated, and memory released while the pass runs simply counts towards the next one.
	 * The hard limit remains the JVM's own handling of {@code -XX:MaxDirectMemorySize}, which
	 * collects and waits for the cleaner before it fails an allocation.</p>
	 *
	 * <p>Only one thread requests a collection at a time. {@link #reclaim(java.util.function.BooleanSupplier)}
	 * shares a collection pass with a concurrent reclaimer rather than starting its own, so a second
	 * caller that joined an in-flight pass could clear its released bytes against a collection that
	 * had already run before those buffers were released, leaving them committed but no longer
	 * counted. With a single collector in this path the pass {@code reclaim} runs always follows the
	 * releases it is clearing, and a caller that cannot take the collection leaves its bytes for the
	 * next one.</p>
	 *
	 * <p>The released bytes are taken off the count only by the caller that runs the collection,
	 * and are restored when that collection does not complete (because the thread was
	 * interrupted), so that no released memory drops out of the count without having been
	 * collected.</p>
	 *
	 * <p>A caller whose thread is already interrupted requests no collection and leaves the count
	 * as it is. A collection pass re-asserts the interrupt it was cut short by, so without this
	 * check a thread that keeps allocating while interrupted would request a full collection on
	 * every allocation, each one interrupted and its released bytes restored. The bytes stay
	 * counted for the next caller that is not interrupted.</p>
	 *
	 * @return whether a collection was requested and completed
	 */
	protected boolean collectReleasedDirectMemory() {
		if (releasedDirectBytes.get() < getDirectCollectionThreshold()) return false;
		if (Thread.currentThread().isInterrupted()) return false;
		if (!directCollecting.compareAndSet(false, true)) return false;

		try {
			long released;

			do {
				released = releasedDirectBytes.get();
				if (released < getDirectCollectionThreshold()) return false;
			} while (!releasedDirectBytes.compareAndSet(released, 0));

			if (reclaim(() -> true)) return true;

			releasedDirectBytes.addAndGet(released);
			return false;
		} finally {
			directCollecting.set(false);
		}
	}

	/**
	 * Returns the bytes of private direct buffers released since this provider last requested a
	 * collection.
	 *
	 * @return the released direct bytes awaiting collection
	 */
	public long getReleasedDirectBytes() { return releasedDirectBytes.get(); }

	/**
	 * Returns how many bytes of released direct buffers may await the JVM's cleaner before this
	 * provider requests a collection: {@link #directCollectionThreshold}, or this provider's
	 * allocation ceiling when that is lower.
	 *
	 * @return the released direct bytes at which a collection is requested
	 */
	public long getDirectCollectionThreshold() {
		return Math.min(directCollectionThreshold, memoryMax);
	}

	/**
	 * Allocates a block under this provider's monitor, accounting for it in {@link #memoryUsed};
	 * see {@link #allocate(int)}, which registers it after this returns.
	 *
	 * @param size the number of elements to allocate
	 * @return the allocated memory, not yet registered
	 */
	private synchronized RAM allocateNow(int size) {
		if (memoryUsed + (long) getNumberSize() * size > memoryMax) {
			throw memoryMaxReached("Memory max reached", (long) getNumberSize() * size, memoryUsed, memoryMax);
		}

		logLargeAllocation(size, largeAllocationSize);

		// Accounted for before registration, so allocated()'s rejection path can unwind it.
		long added = (long) getNumberSize() * size;
		memoryUsed += added;
		recordAllocatedTotal(memoryUsed);

		if (direct) {
			return allocateBackend(added, () -> NativeBuffer.create(this, size,
					shared && getMemoryName() != null ? getMemoryName().apply(size) : null));
		}

		long pointer = allocateBackend(added, () -> {
			if (malloc == null) malloc = new Malloc(compiler());
			return malloc.apply(getNumberSize() * size);
		});

		return new NativeMemory(this, pointer, added);
	}

	/**
	 * Runs a backend allocation call that produces a block for a reservation already
	 * added to {@link #memoryUsed}. {@link #allocated(RAM)}'s own rejection path unwinds
	 * that reservation once a block exists, via the matching subtraction in
	 * {@link #deallocate(NativeRef)}; this method covers the earlier failure where the
	 * backend call itself throws and never produces a block for that path to unwind.
	 *
	 * @param reserved the amount already added to {@link #memoryUsed} for this allocation
	 * @param backendCall the backend allocation call to run
	 * @return the value produced by {@code backendCall}
	 */
	private <T> T allocateBackend(long reserved, Supplier<T> backendCall) {
		try {
			return backendCall.get();
		} catch (RuntimeException | Error e) {
			memoryUsed -= reserved;
			throw e;
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Direct allocations are tracked with a {@link NativeBufferRef} so that
	 * {@link #deallocate(NativeRef)} can distinguish them from calloc allocations and avoid
	 * double-freeing memory owned by the JVM's direct-buffer cleaner. The raw cast is required because
	 * {@link NativeBufferRef} is a {@code NativeRef<NativeBuffer>} while this provider tracks
	 * {@code NativeRef<RAM>}, and the two are unrelated by invariance.</p>
	 */
	@Override
	protected NativeRef<RAM> nativeRef(RAM ram) {
		if (ram instanceof NativeBuffer) {
			return (NativeRef) new NativeBufferRef((NativeBuffer) ram, getReferenceQueue());
		}

		return super.nativeRef(ram);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A direct-buffer allocation (tracked by a {@link NativeBufferRef}) is <em>not</em> freed
	 * here: its native memory is owned by the JVM's {@code DirectByteBuffer} cleaner. Only its
	 * shared-memory mapping is released and its deallocation listeners are notified; a private
	 * buffer's size is added to the bytes awaiting that cleaner, which
	 * {@link #collectReleasedDirectMemory()} uses to decide when to request a collection. A calloc
	 * allocation is freed explicitly via JNI {@link Free}.</p>
	 */
	@Override
	public synchronized void deallocate(NativeRef<RAM> ref) {
		NativeRef<?> tracked = ref;
		if (tracked instanceof NativeBufferRef bufferRef) {
			if (bufferRef.getSharedLocation() != null && bufferRef.getRootBuffer() != null) {
				unmapSharedMemory(bufferRef.getRootBuffer(), bufferRef.getRootBuffer().capacity());
			}

			// Collected releases count as well: the reference holds the root buffer strongly, so the
			// collection that enqueued it could not free the buffer, and only a later one will.
			if (bufferRef.getSharedLocation() == null) {
				releasedDirectBytes.addAndGet(ref.getSize());
			}

			bufferRef.getDeallocationListeners().forEach(l -> l.accept(null));
		} else {
			if (free == null) free = new Free(compiler());
			free.apply(ref.getAddress());
		}

		memoryUsed -= ref.getSize();
		deallocationSizes.addEntry(ref.getSize());
	}

	@Override
	public RAM reallocate(Memory mem, int offset, int length) {
		if (allocationAdapters.containsKey(mem.getClass())) {
			NativeBuffer buf = allocationAdapters.get(mem.getClass()).allocate(mem, offset, length);
			if (buf != null) return buf;
		}

		RAM newMem = allocate(length);
		setMem(newMem, 0, mem, offset, length);
		return newMem;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A registered {@link NativeBufferWriter} can read a foreign source (for example an OpenCL
	 * buffer) directly into this destination's host buffer, serving either the calloc or the NIO
	 * backing; otherwise the source is mediated through a {@code double[]}.</p>
	 *
	 * <p>A writer performs a bulk transfer that reproduces the source's bytes, so it is only
	 * usable when the source stores its elements at the same width this provider does. When the
	 * two precisions differ, the {@code double[]} path is taken instead, converting each element.
	 * This mirrors what {@code CLMemoryProvider.setMem} does for a copy in the other direction.</p>
	 *
	 * <p>A writer copies through the raw address of the destination's host buffer and has no
	 * bounds of its own, so the destination range is checked against the allocation
	 * ({@link RAM#checkRange(String, long, long)}) before any path is taken. A range that ran past
	 * the end would otherwise overwrite whatever the allocator placed after it.</p>
	 *
	 * <p>The direct {@link NativeBuffer}-to-{@link NativeBuffer} copy below is the same kind of
	 * bulk transfer, so it is guarded the same way: two {@link NativeBuffer}s can come from
	 * providers of different precision — the shared bridge
	 * ({@link #sharedBridge(Precision, long)}) is fixed at {@link Precision#FP32} whatever a data
	 * context's own provider addresses — and reading one straight into the other would misread every
	 * element rather than convert it.</p>
	 *
	 * <p>The {@code double[]} path reads the source through its own provider, which serializes
	 * its operations on its own monitor. That read is made without holding this provider's
	 * monitor: two providers copying into each other at the same time would otherwise each hold
	 * its own monitor while waiting for the other's, and deadlock.</p>
	 *
	 * @throws IllegalArgumentException if the destination range falls outside {@code mem}
	 */
	@Override
	public void setMem(RAM mem, int offset, Memory source, int srcOffset, int length) {
		mem.checkRange("Copy into native memory", (long) offset * getNumberSize(), (long) length * getNumberSize());

		synchronized (this) {
			if (mem instanceof NativeBuffer buffer && source instanceof NativeBuffer sourceBuffer
					&& source.getProvider().getNumberSize() == getNumberSize()) {
				buffer.copyFrom(offset, sourceBuffer, srcOffset, length);
				return;
			}

			if (mem instanceof DirectMemory buffer && writeAdapters.containsKey(source.getClass())) {
				if (source.getProvider().getNumberSize() == getNumberSize()) {
					writeAdapters.get(source.getClass()).setMem(buffer, offset, source, srcOffset, length);
					return;
				}

				warn("Unable to copy memory directly due to precision difference");
			}
		}

		setMemInChunks(mem, offset, source, srcOffset, length);
	}

	@Override
	public synchronized void setMem(RAM mem, int offset, double[] source, int srcOffset, int length) {
		if (mem instanceof NativeBuffer buffer) {
			buffer.write(offset, source, srcOffset, length);
		} else {
			if (write == null) write = new NativeWrite(compiler());

			long start = System.nanoTime();
			try {
				write.apply((NativeMemory) mem, offset, source, srcOffset, length);
			} finally {
				ioTime.addEntry("setMem", System.nanoTime() - start);
			}
		}
	}

	@Override
	public synchronized void getMem(RAM mem, int sOffset, double[] out, int oOffset, int length) {
		if (mem instanceof NativeBuffer buffer) {
			buffer.read(sOffset, out, oOffset, length);
		} else {
			if (read == null) read = new NativeRead(compiler());

			long start = System.nanoTime();
			try {
				read.apply((NativeMemory) mem, sOffset, out, oOffset, length);
			} finally {
				ioTime.addEntry("getMem", System.nanoTime() - start);
			}
		}
	}

	/**
	 * Returns the native address backing the given direct buffer, compiling the operation on first use.
	 *
	 * @param b a direct {@link Buffer}
	 * @return the native pointer to the buffer's backing memory
	 */
	long pointerForBuffer(Buffer b) {
		NativeBufferPointer op = pointerOp;
		if (op == null) op = initPointerOp();
		return op.apply(b);
	}

	/** Compiles the direct-buffer pointer operation under lock if it has not been compiled yet. */
	private synchronized NativeBufferPointer initPointerOp() {
		if (pointerOp == null) pointerOp = new NativeBufferPointer(compiler());
		return pointerOp;
	}

	/**
	 * Maps a named shared-memory region into a direct {@link ByteBuffer}, compiling the operation on
	 * first use.
	 *
	 * @param filePath path name for the shared-memory region
	 * @param length   size in bytes to map
	 * @return a direct buffer backed by the shared-memory region
	 */
	synchronized ByteBuffer mapSharedMemory(String filePath, int length) {
		if (mapOp == null) mapOp = new SharedMemoryMap(compiler());
		return mapOp.apply(filePath, length);
	}

	/**
	 * Flushes changes in a shared-memory buffer back to the underlying region, compiling the operation
	 * on first use.
	 *
	 * @param buffer shared-memory buffer to sync
	 * @param length number of bytes to sync
	 */
	synchronized void syncSharedMemory(ByteBuffer buffer, int length) {
		if (syncOp == null) syncOp = new SharedMemorySync(compiler());
		syncOp.apply(buffer, length);
	}

	/**
	 * Unmaps a shared-memory region previously mapped via {@link #mapSharedMemory}, compiling the
	 * operation on first use.
	 *
	 * @param buffer shared-memory buffer to unmap
	 * @param length number of bytes to unmap
	 */
	synchronized void unmapSharedMemory(ByteBuffer buffer, int length) {
		if (unmapOp == null) unmapOp = new SharedMemoryUnmap(compiler());
		unmapOp.apply(buffer, length);
	}

	/**
	 * Returns a direct {@link ByteBuffer} view over a range of calloc memory, compiling the
	 * {@code NewDirectByteBuffer} operation on first use. Backs {@link NativeMemory#asByteBuffer()}.
	 * The view uses {@link ByteOrder#nativeOrder() native byte order} to match the memory it
	 * views, the same order direct-mode allocations use.
	 *
	 * @param pointer the native address of the allocation
	 * @param bytes   the length of the range, in bytes
	 * @return a non-owning direct buffer over the range
	 */
	synchronized ByteBuffer viewBuffer(long pointer, long bytes) {
		if (bufferView == null) bufferView = new NativeBufferView(compiler());
		return bufferView.apply(pointer, 0, bytes).order(ByteOrder.nativeOrder());
	}

	@Override
	public synchronized void destroy() {
		super.destroy();
	}

	/**
	 * Registers a custom allocator that can create a {@link NativeBuffer} from a foreign memory type.
	 *
	 * @param <T>       Foreign memory type
	 * @param cls       Class of the foreign memory type
	 * @param allocator Allocator that converts the foreign memory to a native buffer
	 */
	public static <T extends Memory> void registerAdapter(Class<T> cls, NativeBufferAllocator<T> allocator) {
		allocationAdapters.put(cls, allocator);
	}

	/**
	 * Registers a custom writer that can copy data from a foreign memory type into a {@link NativeBuffer}.
	 *
	 * @param <T>    Foreign memory type
	 * @param cls    Class of the foreign memory type
	 * @param writer Writer that copies from the foreign memory into a native buffer
	 */
	public static <T extends Memory> void registerAdapter(Class<T> cls, NativeBufferWriter<T> writer) {
		writeAdapters.put(cls, writer);
	}
}
