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

package org.almostrealism.hardware.cl;

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.code.Precision;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.mem.DirectMemory;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.io.DistributionMetric;
import org.almostrealism.io.TimingMetric;
import org.almostrealism.nio.NativeMemoryProvider;
import org.jocl.CL;
import org.jocl.CLException;
import org.jocl.Pointer;
import org.jocl.cl_command_queue;
import org.jocl.cl_event;
import org.jocl.cl_mem;

import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link MemoryProvider} implementation for OpenCL memory management.
 *
 * <p>{@link CLMemoryProvider} allocates and manages {@link CLMemory} backed by OpenCL {@link cl_mem}
 * objects. It extends {@link HardwareMemoryProvider}, so every allocation is tracked by a
 * {@link CLMemoryRef} ({@link java.lang.ref.PhantomReference}) rather than a strong reference,
 * and the underlying {@code cl_mem} is released automatically when the owning {@link CLMemory}
 * is garbage collected — matching the lifecycle used by {@link org.almostrealism.hardware.metal.MetalMemoryProvider}
 * and {@link org.almostrealism.nio.NativeMemoryProvider}.</p>
 *
 * <h2>Allocation Strategy</h2>
 *
 * <p>Buffers are allocated directly on the device with {@code CL_MEM_READ_WRITE}. Each
 * {@link CLMemory} owns exactly one {@code cl_mem} (1:1), which is what makes GC-driven
 * release safe: there is no host-pointer aliasing that could cause a shared buffer to be
 * released twice. The host-pinned / heap-shared modes ({@link Location#HOST}, {@link Location#HEAP},
 * {@link Location#DELEGATE}) are no longer honored — a provider configured with any of them
 * allocates device memory and logs a warning. See {@link Location}.</p>
 *
 * <h2>Memory Tracking</h2>
 *
 * <pre>{@code
 * // Current device memory usage in bytes
 * long used = provider.getAllocatedMemory();
 * }</pre>
 *
 * <h2>Reading Into Native Memory</h2>
 *
 * <p>A {@link org.almostrealism.nio.NativeMemoryProvider.NativeBufferWriter} registered here
 * lets {@link NativeMemoryProvider} read a {@link CLMemory} directly into a host buffer. It
 * reproduces the source's bytes, so it is correct only when both providers store elements at
 * the same width. {@link NativeMemoryProvider#setMem(RAM, int, Memory, int, int)} checks that
 * before dispatching to it and converts through a {@code double[]} otherwise; the writer's own
 * {@link UnsupportedOperationException} states the precondition for any other caller.</p>
 *
 * @see CLMemory
 * @see CLMemoryRef
 * @see CLDataContext
 * @see HardwareMemoryProvider
 */
public class CLMemoryProvider extends HardwareMemoryProvider<CLMemory> {
	/** Allocations larger than this many bytes are logged when enabled; see {@link #allocate(int)}. */
	public static long largeAllocationSize = 10L * 1024 * 1024;

	/** Distribution metric tracking OpenCL memory allocation sizes in bytes. */
	public static DistributionMetric allocationSizes = Hardware.console.distribution("clAllocationSizes", 1024 * 1024);

	/** Distribution metric tracking OpenCL memory deallocation sizes in bytes. */
	public static DistributionMetric deallocationSizes = Hardware.console.distribution("clDeallocationSizes", 1024 * 1024);

	/** Timing metric tracking OpenCL memory I/O operations (setMem/getMem). */
	public static TimingMetric ioTime = Hardware.console.timing("clIO");

	static {
		NativeMemoryProvider.registerAdapter(CLMemory.class,
				(mem, offset, source, srcOffset, length) -> {
					if (mem.getProvider().getNumberSize() != source.getProvider().getNumberSize()) {
						throw new UnsupportedOperationException(
								"Cannot copy CLMemory into native memory of a different precision");
					}

					// Address the position-stable root ByteBuffer rather than the typed view,
					// whose position is left advanced by element-wise host writes
					Pointer dst = Pointer.to(mem.asByteBuffer())
							.withByteOffset((long) offset * source.getProvider().getNumberSize());
					source.getProvider().read(source, srcOffset, dst, length);
				});
	}

	/**
	 * Memory allocation location strategies for OpenCL buffers.
	 *
	 * <p>Only {@link #DEVICE} is honored. The remaining values are retained for source
	 * compatibility with existing configuration but now behave as {@link #DEVICE}.</p>
	 */
	public enum Location {
		/**
		 * Deprecated: previously allocated host-pinned memory ({@code CL_MEM_ALLOC_HOST_PTR}).
		 * Now behaves as {@link #DEVICE}.
		 */
		HOST,

		/**
		 * Allocate on device memory only.
		 * Best performance for GPU-only operations but requires explicit transfers.
		 */
		DEVICE,

		/**
		 * Deprecated: previously used Java heap arrays with {@code CL_MEM_USE_HOST_PTR}.
		 * Now behaves as {@link #DEVICE}.
		 */
		HEAP,

		/**
		 * Deprecated: previously delegated allocation to another {@link MemoryProvider}.
		 * Now behaves as {@link #DEVICE}.
		 */
		DELEGATE
	}

	/** The OpenCL data context for buffer creation. */
	private final CLDataContext context;

	/** The command queue for memory transfer operations. */
	private final cl_command_queue queue;

	/** The size in bytes of each numeric element (4 for FP32, 8 for FP64). */
	private final int numberSize;

	/** The maximum total memory that can be allocated in bytes. */
	private final long memoryMax;

	/** The total amount of memory currently allocated in bytes. */
	private final AtomicLong memoryUsed = new AtomicLong();

	/**
	 * Creates a new OpenCL memory provider.
	 *
	 * @param context    the OpenCL data context for buffer creation
	 * @param queue      the command queue for memory transfer operations
	 * @param numberSize the size in bytes of each numeric element (4 for FP32, 8 for FP64)
	 * @param memoryMax  the maximum total memory that can be allocated in bytes
	 * @param location   the memory allocation strategy; only {@link Location#DEVICE} is honored
	 */
	public CLMemoryProvider(CLDataContext context, cl_command_queue queue,
							int numberSize, long memoryMax, Location location) {
		this.context = context;
		this.queue = queue;
		this.numberSize = numberSize;
		this.memoryMax = memoryMax;

		if (location != Location.DEVICE) {
			warn("location=" + location + " is no longer supported; allocating device memory instead");
		}
	}

	/** {@inheritDoc} */
	@Override
	public String getName() { return context.getName(); }

	/** {@inheritDoc} */
	@Override
	public int getNumberSize() { return numberSize; }

	/**
	 * Returns the total amount of memory currently allocated in bytes.
	 *
	 * @return the allocated memory in bytes
	 */
	@Override
	public long getAllocatedMemory() { return memoryUsed.get(); }

	/**
	 * Returns the OpenCL data context associated with this provider.
	 *
	 * @return the CL data context
	 */
	public CLDataContext getContext() { return context; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Reserves a {@link #beginAllocation()} lease before {@link #buffer(int)} creates the
	 * backend OpenCL buffer, so a concurrent {@link #destroy()} cannot release the OpenCL
	 * context this call depends on until the buffer has been created and either registered
	 * via {@link #allocated(RAM)} or released again.</p>
	 */
	@Override
	public CLMemory allocate(int size) {
		logLargeAllocation(size, largeAllocationSize);

		beginAllocation();

		try {
			long s = numberSize * (long) size;
			CLMemory mem = allocated(new CLMemory(this, buffer(size), s));
			allocationSizes.addEntry(s);
			return mem;
		} catch (CLException e) {
			throw new HardwareException(e, (long) size * getNumberSize());
		} finally {
			endAllocation();
		}
	}

	/**
	 * Creates a reference for tracking OpenCL memory lifecycle.
	 *
	 * @param ram the {@link CLMemory} to create a reference for
	 * @return new {@link CLMemoryRef} caching the underlying {@code cl_mem} for post-GC release
	 */
	@Override
	protected NativeRef<CLMemory> nativeRef(CLMemory ram) {
		return new CLMemoryRef(ram, getReferenceQueue());
	}

	/**
	 * Releases the OpenCL buffer when its {@link CLMemory} is garbage collected or
	 * explicitly deallocated.
	 *
	 * <p>Called by {@link HardwareMemoryProvider}, which has already claimed the reference
	 * for release (preventing double frees). Releases the underlying {@code cl_mem} and
	 * updates memory usage tracking.</p>
	 *
	 * @param ref the {@link CLMemoryRef} identifying the buffer to release
	 */
	@Override
	protected void deallocate(NativeRef<CLMemory> ref) {
		try {
			CL.clReleaseMemObject(((CLMemoryRef) ref).getMem());
			memoryUsed.addAndGet(-ref.getSize());
		} finally {
			deallocationSizes.addEntry(ref.getSize());
		}
	}

	/**
	 * Creates a device-resident OpenCL buffer whose contents read as zero, as every
	 * {@link MemoryProvider} guarantees for new memory. The OpenCL specification leaves the
	 * contents of a buffer created by {@code clCreateBuffer} undefined, and drivers commonly
	 * hand back a block another buffer released with its old contents, so the buffer is filled
	 * with zeros on the transfer queue and the fill is waited for before the buffer is returned:
	 * any command enqueued afterwards, on any queue of the context, sees the zeros.
	 *
	 * <p>A provider constructed without a transfer queue has no queue to fill on; it creates
	 * the buffer from a zero-filled host region instead ({@code CL_MEM_COPY_HOST_PTR}).</p>
	 *
	 * @param len the number of elements to allocate
	 * @return the created OpenCL buffer object
	 * @throws IllegalArgumentException if length is not positive
	 * @throws UnsupportedOperationException if the allocation size exceeds {@link Integer#MAX_VALUE} bytes
	 * @throws HardwareException if memory maximum would be exceeded
	 */
	protected cl_mem buffer(int len) {
		if (len <= 0) throw new IllegalArgumentException();

		long sizeOf = (long) len * getNumberSize();
		if (sizeOf > Integer.MAX_VALUE) {
			throw new UnsupportedOperationException("It is not possible to allocate " + sizeOf + " bytes of memory at once");
		}

		return allocateReserved(memoryUsed, memoryMax, sizeOf, () -> {
			if (queue == null) {
				return CL.clCreateBuffer(getContext().getClContext(),
						CL.CL_MEM_READ_WRITE | CL.CL_MEM_COPY_HOST_PTR, sizeOf,
						Pointer.to(ByteBuffer.allocateDirect((int) sizeOf)), null);
			}

			cl_mem mem = CL.clCreateBuffer(getContext().getClContext(),
					CL.CL_MEM_READ_WRITE, sizeOf, null, null);

			try {
				clear(mem, sizeOf);
				return mem;
			} catch (RuntimeException | Error e) {
				CL.clReleaseMemObject(mem);
				throw e;
			}
		});
	}

	/**
	 * Sets every byte of {@code mem} to zero with {@code clEnqueueFillBuffer} on the transfer
	 * queue, and blocks until the fill completes. The pattern is one element of this provider's
	 * {@link #getNumberSize() number size}, which every buffer size is a multiple of. The time
	 * taken is recorded in {@link #ioTime} as {@code clear}.
	 *
	 * @param mem   the buffer to clear
	 * @param bytes the size of the buffer in bytes
	 */
	private void clear(cl_mem mem, long bytes) {
		long start = System.nanoTime();
		cl_event event = new cl_event();
		CL.clEnqueueFillBuffer(queue, mem, Pointer.to(new byte[getNumberSize()]), getNumberSize(),
				0, bytes, 0, null, event);
		processEvent(event);
		ioTime.addEntry("clear", System.nanoTime() - start);
	}

	/** {@inheritDoc} */
	@Override
	public void setMem(CLMemory mem, int offset, float[] source, int srcOffset, int length) {
		long start = System.nanoTime();
		mem.invalidateHostCache();

		try {
			if (context.getPrecision() == Precision.FP64) {
				double d[] = new double[length];
				for (int i = 0; i < d.length; i++) d[i] = source[srcOffset + i];
				write(mem, offset, Pointer.to(d), length);
			} else {
				write(mem, offset, Pointer.to(source).withByteOffset((long) srcOffset * getNumberSize()), length);
			}
		} catch (CLException e) {
			throw CLExceptionProcessor.process(e, this, srcOffset, offset, length);
		} finally {
			ioTime.addEntry("setMem", System.nanoTime() - start);
		}
	}

	/** {@inheritDoc} */
	@Override
	public void setMem(CLMemory mem, int offset, double[] source, int srcOffset, int length) {
		long start = System.nanoTime();
		mem.invalidateHostCache();

		try {
			if (context.getPrecision() == Precision.FP64) {
				write(mem, offset, Pointer.to(source).withByteOffset((long) srcOffset * getNumberSize()), length);
			} else {
				float f[] = new float[length];
				for (int i = 0; i < f.length; i++) f[i] = (float) source[srcOffset + i];
				write(mem, offset, Pointer.to(f), length);
			}
		} catch (CLException e) {
			throw CLExceptionProcessor.process(e, this, srcOffset, offset, length);
		} finally {
			ioTime.addEntry("setMem", System.nanoTime() - start);
		}
	}

	/** {@inheritDoc} */
	@Override
	public void setMem(CLMemory mem, int offset, Memory srcRam, int srcOffset, int length) {
		long start = System.nanoTime();
		mem.invalidateHostCache();

		if (srcRam instanceof CLMemory) {
			CLMemory src = (CLMemory) srcRam;

			try {
				cl_event event = new cl_event();
				CL.clEnqueueCopyBuffer(queue, src.getMem(), mem.getMem(),
						(long) srcOffset * getNumberSize(),
						(long) offset * getNumberSize(), (long) length * getNumberSize(),
						0, null, event);
				processEvent(event);
			} catch (CLException e) {
				throw CLExceptionProcessor.process(e, this, srcOffset, offset, length);
			} finally {
				ioTime.addEntry("setMem", System.nanoTime() - start);
			}
		} else if (srcRam instanceof DirectMemory) {
			// A source backed by a host-accessible ByteBuffer is written with a single bulk
			// transfer, avoiding the double[] mediation of the array fallback
			if (srcRam.getProvider().getNumberSize() != getNumberSize()) {
				warn("Unable to copy memory directly due to precision difference");
				setMemInChunks(mem, offset, srcRam, srcOffset, length);
				return;
			}

			try {
				Pointer src = Pointer.to(((DirectMemory) srcRam).asByteBuffer())
						.withByteOffset((long) srcOffset * getNumberSize());
				write(mem, offset, src, length);
			} catch (CLException e) {
				throw CLExceptionProcessor.process(e, this, srcOffset, offset, length);
			} finally {
				Reference.reachabilityFence(srcRam);
				ioTime.addEntry("setMem", System.nanoTime() - start);
			}
		} else {
			setMemInChunks(mem, offset, srcRam, srcOffset, length);
		}
	}

	/** {@inheritDoc} */
	@Override
	public void getMem(CLMemory mem, int sOffset, float out[], int oOffset, int length) {
		double[] cache = mem.snapshotForRead(length);
		if (cache != null) {
			// Cache hit: an in-memory copy, not a timed OpenCL transfer.
			for (int i = 0; i < length; i++) out[oOffset + i] = (float) cache[sOffset + i];
			return;
		}

		long start = System.nanoTime();

		try {
			if (getNumberSize() == 8) {
				double d[] = new double[length];
				read(mem, sOffset, Pointer.to(d), length);
				for (int i = 0; i < d.length; i++) out[oOffset + i] = (float) d[i];
			} else if (getNumberSize() == 4) {
				read(mem, sOffset, Pointer.to(out).withByteOffset((long) oOffset * getNumberSize()), length);
			} else {
				throw new IllegalArgumentException();
			}
		} catch (CLException e) {
			throw CLExceptionProcessor.process(e, this, sOffset, oOffset, length);
		} finally {
			ioTime.addEntry("getMem", System.nanoTime() - start);
		}
	}

	/** {@inheritDoc} */
	@Override
	public void getMem(CLMemory mem, int sOffset, double out[], int oOffset, int length) {
		double[] cache = mem.snapshotForRead(length);
		if (cache != null) {
			// Cache hit: an in-memory copy, not a timed OpenCL transfer.
			for (int i = 0; i < length; i++) out[oOffset + i] = cache[sOffset + i];
			return;
		}

		long start = System.nanoTime();

		try {
			if (getNumberSize() == 8) {
				read(mem, sOffset, Pointer.to(out).withByteOffset((long) oOffset * getNumberSize()), length);
			} else if (getNumberSize() == 4) {
				float f[] = new float[length];
				read(mem, sOffset, Pointer.to(f), length);
				for (int i = 0; i < f.length; i++) out[oOffset + i] = f[i];
			} else {
				throw new IllegalArgumentException();
			}
		} catch (CLException e) {
			throw CLExceptionProcessor.process(e, this, sOffset, oOffset, length);
		} finally {
			ioTime.addEntry("getMem", System.nanoTime() - start);
		}
	}

	/**
	 * Copies {@code length} elements from host memory at {@code src} into {@code mem}, starting
	 * at element {@code offset} of the buffer, and blocks until the transfer completes.
	 * {@code src} must already address the first element to transfer and hold values of this
	 * provider's number size.
	 *
	 * @param mem    the destination buffer
	 * @param offset the element offset into {@code mem} of the first element written
	 * @param src    the host memory holding the elements to write
	 * @param length the number of elements to write
	 */
	private void write(CLMemory mem, int offset, Pointer src, int length) {
		cl_event event = new cl_event();
		CL.clEnqueueWriteBuffer(queue, mem.getMem(), CL.CL_TRUE,
				(long) offset * getNumberSize(), (long) length * getNumberSize(),
				src, 0, null, event);
		processEvent(event);
	}

	/**
	 * Copies {@code length} elements of {@code mem}, starting at element {@code offset} of the
	 * buffer, into host memory at {@code dst}, and blocks until the transfer completes.
	 * {@code dst} must already address the position of the first element and have room for
	 * {@code length} values of this provider's number size.
	 *
	 * @param mem    the source buffer
	 * @param offset the element offset into {@code mem} of the first element read
	 * @param dst    the host memory receiving the elements
	 * @param length the number of elements to read
	 */
	private void read(CLMemory mem, int offset, Pointer dst, int length) {
		cl_event event = new cl_event();
		CL.clEnqueueReadBuffer(queue, mem.getMem(), CL.CL_TRUE,
				(long) offset * getNumberSize(), (long) length * getNumberSize(),
				dst, 0, null, event);
		processEvent(event);
	}

	/**
	 * Waits for an OpenCL event to complete and releases it.
	 *
	 * @param event the OpenCL event to process
	 */
	private static void processEvent(cl_event event) {
		CL.clWaitForEvents(1, new cl_event[] { event });
		CL.clReleaseEvent(event);
	}
}
