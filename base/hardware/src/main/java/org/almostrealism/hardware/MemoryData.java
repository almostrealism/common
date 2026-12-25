/*
 * Copyright 2024 Michael Murray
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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.expression.BooleanConstant;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.sequence.Index;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Delegated;
import io.almostrealism.relation.Node;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.BytesView;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.function.DoublePredicate;
import java.util.function.Supplier;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;

/**
 * The fundamental interface for hardware-accessible data in the Almost Realism framework.
 *
 * <p>{@link MemoryData} represents a contiguous region of memory that can be accessed
 * by both CPU and hardware accelerators (GPU/OpenCL/Metal). It provides a unified abstraction
 * for data that may reside in various memory spaces (JVM heap, native memory, GPU memory)
 * while exposing consistent access patterns for reading, writing, and manipulation.</p>
 *
 * <h2>Core Concepts</h2>
 *
 * <h3>Memory Abstraction</h3>
 * <p>{@link MemoryData} wraps a {@link Memory} object which handles the low-level details
 * of where data actually resides. This allows data structures to be:
 * <ul>
 *   <li>Allocated in JVM heap for CPU-only operations</li>
 *   <li>Allocated in native memory for JNI/C interop</li>
 *   <li>Allocated in GPU memory for accelerated computations</li>
 *   <li>Transparently moved between memory spaces as needed</li>
 * </ul>
 *
 * <h3>Delegation Pattern</h3>
 * <p>A key feature of {@link MemoryData} is the delegation mechanism, which enables:
 * <ul>
 *   <li><strong>Memory Sharing:</strong> Multiple {@link MemoryData} objects can reference
 *       different regions of the same underlying {@link Memory}</li>
 *   <li><strong>Zero-Copy Views:</strong> Create sub-ranges or reinterpretations without
 *       copying data</li>
 *   <li><strong>Complex Layouts:</strong> Implement strided access, transposition, and
 *       other memory layouts via {@link TraversalOrdering}</li>
 * </ul>
 *
 * <p><strong>Example:</strong> A matrix can be stored in row-major layout, while column
 * views are created via delegation with custom ordering - no data copying required.</p>
 *
 * <h3>Hardware Acceleration Integration</h3>
 * <p>All {@link MemoryData} instances are designed to participate in hardware-accelerated
 * computations. The interface provides:
 * <ul>
 *   <li>{@link #getMem()} - Access to underlying hardware-accessible memory</li>
 *   <li>{@link #getOffset()} - Offset into memory for this view (handles delegation chain)</li>
 *   <li>{@link #getMemLength()} - Number of double-precision values this view represents</li>
 * </ul>
 *
 * <h2>Memory Layout and Ordering</h2>
 *
 * <h3>Direct vs Ordered Access</h3>
 * <p>When {@link #getMemOrdering()} returns null, memory is accessed directly:</p>
 * <pre>{@code
 * // Direct access: value at logical index i is at memory[offset + i]
 * double value = memData.toDouble(i);  // Direct memory[offset + i]
 * }</pre>
 *
 * <p>With a {@link TraversalOrdering}, logical indices map to positions in memory:</p>
 * <pre>{@code
 * // Ordered access: element i is stored at getOffset() + getMemOrdering().indexOf(i)
 * TraversalOrdering order = ...;  // e.g., column-major for row-major data
 * memData.setDelegate(baseData, 0, order);
 * double value = memData.toDouble(i);  // Maps i through ordering
 * }</pre>
 *
 * <p>The {@link #getMemOrdering() memory ordering} is the one and only description of how this
 * data is laid out in its memory. It is never resolved by walking the delegation chain: an
 * implementation that is a view of ordered data includes what it inherits from its delegate in
 * its own ordering when the view is created.</p>
 *
 * <h3>Delegation Chains</h3>
 * <p>{@link MemoryData} objects can delegate to other {@link MemoryData} objects, forming
 * chains. Offsets accumulate through the chain:</p>
 * <pre>
 * Base Memory: [===================]  10,000 doubles
 * Delegate A:      [==========]       offset 100, length 5000
 * Delegate B:         [====]          offset 50 from A
 * Final offset: 100 + 50 = 150 from base
 * </pre>
 *
 * <h2>Common Usage Patterns</h2>
 *
 * <h3>Reading and Writing Data</h3>
 * <pre>{@code
 * // Write data: indexed writes go through a concrete MemoryDataAdapter reference;
 * // whole-content literal writes on a PackedCollection use set(int, double...).
 * MemoryDataAdapter data = ...;
 * data.setMem(0, 1.0);                    // Single-value indexed write
 *
 * // PackedCollection target = new PackedCollection(4);
 * // target.set(0, 1.0, 2.0, 3.0, 4.0);   // Whole-content literal write
 *
 * // Read data
 * double[] values = data.toArray();
 * double single = data.toDouble(2);  // Get value at index 2
 *
 * // Stream processing
 * double sum = data.doubleStream().sum();
 * }</pre>
 *
 * <h3>Creating Views and Sub-Ranges</h3>
 * <pre>{@code
 * MemoryData fullArray = ...;  // 1000 elements
 *
 * // Create a view of elements 100-199 (zero-copy). The indexed write below is
 * // declared on MemoryDataAdapter, not on this interface, so the view is held
 * // as the concrete type.
 * MemoryDataAdapter subRange = new MemoryDataAdapter() {
 *     @Override
 *     public int getMemLength() { return 100; }
 * };
 * subRange.setDelegate(fullArray, 100);
 *
 * // Modifications to subRange affect fullArray
 * subRange.setMem(0, 42.0);  // Sets fullArray[100] = 42.0
 * }</pre>
 *
 * <h3>Persistence and Serialization</h3>
 * <pre>{@code
 * // Save to byte array
 * byte[] bytes = data.persist();
 *
 * // Save to stream
 * try (OutputStream out = new FileOutputStream("data.bin")) {
 *     data.persist(out);
 * }
 *
 * // Load from byte array
 * data.read(bytes);
 *
 * // Load from stream
 * try (InputStream in = new FileInputStream("data.bin")) {
 *     data.read(in);
 * }
 * }</pre>
 *
 * <h2>Performance Considerations</h2>
 *
 * <h3>Memory Access Patterns</h3>
 * <ul>
 *   <li><strong>Direct Access:</strong> When {@link #getMemOrdering()} is null, access is O(1)
 *       with minimal overhead</li>
 *   <li><strong>Ordered Access:</strong> With {@link TraversalOrdering}, each access incurs
 *       index mapping overhead - prefer bulk operations ({@link #toArray()}) for better
 *       performance</li>
 *   <li><strong>Delegation Chains:</strong> Keep chains shallow - each level adds offset
 *       calculation overhead</li>
 * </ul>
 *
 * <h3>Hardware Transfer Costs</h3>
 * <p>Data transfer between memory spaces (e.g., CPU -> GPU) can be expensive:
 * <ul>
 *   <li>Prefer batching: transfer large blocks rather than individual values</li>
 *   <li>Reuse allocations: avoid repeated allocate/deallocate cycles</li>
 *   <li>Use {@link #reallocate(MemoryProvider)} to move data between memory spaces
 *       when hardware context changes</li>
 * </ul>
 *
 * <h2>Lifecycle Management</h2>
 *
 * <p>{@link MemoryData} extends {@link Destroyable}, indicating resources should be
 * explicitly released:</p>
 * <pre>{@code
 * MemoryData data = allocateData();
 * try {
 *     // Use data
 * } finally {
 *     data.destroy();  // Release underlying Memory
 * }
 * }</pre>
 *
 * <p><strong>Important:</strong> Delegated {@link MemoryData} instances do not own their
 * underlying {@link Memory}. Only destroy instances that allocated their own memory.</p>
 *
 * <p><strong>Native memory lifetime.</strong> When the backing {@link Memory} is native
 * (JNI/OpenCL/Metal), its lifetime is tied to the provider-owned backing object, not to a bytes-used
 * budget: {@code HardwareMemoryProvider}'s phantom-reference queue tracks that backing {@code RAM}
 * (not every {@link MemoryData} instance) and, once it becomes unreachable, frees the native block
 * at some later garbage-collection cycle. That phantom-queue free applies where the provider owns
 * the native bytes &mdash; the JNI-calloc path of {@code NativeMemoryProvider}, {@code CLMemoryProvider}
 * (OpenCL) and {@code MetalMemoryProvider} (Metal). {@code NativeMemoryProvider}'s NIO direct-buffer
 * mode ({@code isDirect()}) is the exception: those bytes are a JVM {@code DirectByteBuffer} freed by
 * the JVM's own cleaner, and the provider's phantom reference ({@code NativeBufferRef}) only unmaps
 * shared memory and notifies deallocation listeners &mdash; it does not free the direct-buffer bytes.
 * A delegated or view {@link MemoryData} does not own its
 * {@link Memory}, so collecting the view does not free anything while its delegate &mdash; and thus
 * the backing block &mdash; is still reachable. Freeing native memory while a dispatched kernel still
 * reads it is a use-after-free; {@code KernelMemoryGuard} defers the free for kernels dispatched
 * through the standard operators. Call {@link #destroy()} deterministically (via try-with-resources)
 * for memory you own and no longer need, rather than waiting for GC.</p>
 *
 * <h2>Thread Safety</h2>
 *
 * <p>{@link MemoryData} is <strong>not thread-safe</strong>. Concurrent access must be
 * synchronized externally. However, read-only access to immutable data can be safely
 * shared across threads.</p>
 *
 * <h2>Implementation Notes</h2>
 *
 * <p>Most implementations extend {@link org.almostrealism.hardware.mem.MemoryDataAdapter},
 * which provides standard delegation support and memory management. Key implementations:
 * <ul>
 *   <li><strong>PackedCollection:</strong> Multi-dimensional arrays with shape tracking</li>
 *   <li><strong>Pair/Vector:</strong> Fixed-size geometric primitives</li>
 *   <li><strong>Bytes:</strong> Raw byte buffer access for custom data structures</li>
 * </ul>
 *
 * @see Memory
 * @see org.almostrealism.hardware.mem.MemoryDataAdapter
 * @see TraversalOrdering
 * @see Destroyable
 */
public interface MemoryData extends TraversableExpression<Double>, Delegated<MemoryData>, Destroyable, Node {

	/**
	 * Returns the underlying {@link Memory} object for this data.
	 *
	 * <p>For delegated {@link MemoryData}, this returns the delegate's memory.
	 * This is the low-level memory accessor used by hardware operations.</p>
	 *
	 * @return The underlying memory, or null if destroyed
	 */
	Memory getMem();

	/**
	 * Returns whether the memory behind this data rejects writes.
	 *
	 * <p>Read through the root delegate, because that is what owns the memory: a view is no more
	 * writable than what it is a view of.</p>
	 *
	 * <p>Worth asking before arranging a write rather than discovering by attempting one. A write
	 * arranged against read-only memory does not fail where it was decided — it fails when it runs,
	 * which for copies chained onto an operation is on whatever thread that operation completed on,
	 * once per dispatch.</p>
	 *
	 * @return whether writes into this data are rejected
	 */
	default boolean isReadOnly() {
		return getRootDelegate().getMem().getProvider().isReadOnly();
	}

	/**
	 * Reallocates this memory data to a different {@link MemoryProvider}, copying existing data.
	 *
	 * <p>This is used when moving data between memory spaces (e.g., CPU -> GPU). The provider
	 * allocates new memory, copies existing data, and reassigns this {@link MemoryData} to
	 * reference the new memory.</p>
	 *
	 * <p>What moves is the backing memory, its {@link #getDelegatedLength() delegated length},
	 * which an ordering can make shorter or longer than the logical length.</p>
	 *
	 * @param provider The target memory provider (e.g., GPU memory)
	 */
	default void reallocate(MemoryProvider<?> provider) {
		reassign(provider.reallocate(getMem(), getOffset(), getDelegatedLength()));
	}

	/**
	 * Reassigns this {@link MemoryData} to reference a different {@link Memory} object.
	 *
	 * <p>This is a low-level operation typically called by {@link #reallocate(MemoryProvider)}
	 * or during initialization. Use with caution - reassigning memory can break delegation chains.</p>
	 *
	 * @param mem The new memory to reference
	 */
	void reassign(Memory mem);

	/**
	 * Checks if this memory data has been destroyed.
	 *
	 * @return true if {@link #getMem()} returns null
	 */
	default boolean isDestroyed() {
		return getMem() == null;
	}

	/**
	 * Returns whether the contents of this data are meaningful only within the pass of an
	 * operation that writes them, so that between passes nothing reads them: the output of a
	 * layer, or a scratch buffer of a computation, rather than a weight, an input, a cache that
	 * carries values from one pass to the next, or a result a caller reads afterwards.
	 *
	 * <p>Transient memory is what a {@link org.almostrealism.hardware.mem.MemorySharingRegime}
	 * may share with other transient memory whose contents are never needed at the same time.
	 * Whether two buffers are needed at the same time is established by analysing the operation;
	 * whether a buffer is read outside the operation is not visible in it, so the code that
	 * allocates memory declares it. Only memory with no delegate is declared transient.</p>
	 *
	 * <p>The declaration does not change while the data is {@link #isPinned() pinned}: a pinned
	 * buffer is still transient, so every operation compiled against it finds it and pins it
	 * too, but it is not moved.</p>
	 *
	 * <p>The default is false.</p>
	 *
	 * @return true when the contents of this data do not outlive a pass
	 */
	default boolean isTransient() {
		return false;
	}

	/**
	 * Returns the {@link #isTransient() transient} memory this data is, or is a view of at any
	 * depth of delegation, or {@code null} when it is neither.
	 *
	 * @return the transient buffer behind this data, or {@code null}
	 */
	default MemoryData getTransientBuffer() {
		for (MemoryData m = this; m != null; m = m.getDelegate()) {
			if (m.isTransient()) return m;
		}

		return null;
	}

	/**
	 * Declares that an operation which is in use refers to the memory this data holds now, so
	 * that while it is {@link #isPinned() pinned} it cannot be {@link #relocate(MemoryData, int)
	 * relocated} and no {@link org.almostrealism.hardware.mem.MemorySharingRegime} moves it:
	 * moving it would re-point that operation onto memory other buffers overwrite. Pins nest;
	 * each is removed by one {@link #unpin()}, and every live operation that refers to the data
	 * holds a pin of its own. The default does nothing, which is correct for data that is never
	 * transient.
	 */
	default void pin() { }

	/**
	 * Removes one {@link #pin()}; this data may be moved again once every pin is removed. The
	 * default does nothing.
	 */
	default void unpin() { }

	/**
	 * Returns whether any {@link #pin()} on this data has not been removed, so that some live
	 * operation refers to the memory it holds and it must not be moved. The default is false.
	 *
	 * @return true while this data is pinned
	 */
	default boolean isPinned() { return false; }

	/**
	 * Returns a short description of this data, its type and the length of its memory, for
	 * messages about the memory it holds.
	 *
	 * @return the type and memory length of this data
	 */
	default String describeMemory() {
		return getClass().getSimpleName() + "[" + getMemLength() + "]";
	}

	/**
	 * Moves this {@link #isTransient() transient}, unpinned data, which holds memory of its own,
	 * onto the given region of other memory:
	 * the memory this data holds is released, and this data becomes a view of {@code target} at
	 * {@code offset}, with every value it held lost. With a {@code null} target this data is left
	 * without memory, {@link #isDestroyed() destroyed}, as it is when the memory it was moved onto
	 * is released. Every operation that refers to this data then reads and writes the new memory.
	 *
	 * <p>This is how a {@link org.almostrealism.hardware.mem.MemorySharingRegime} places
	 * transient buffers on shared memory.</p>
	 *
	 * @param target the memory to move onto, or {@code null}
	 * @param offset the offset within {@code target}
	 * @throws UnsupportedOperationException if this data is not transient, which is always the
	 *                                       case for an implementation that cannot be moved
	 * @throws IllegalStateException         if this data is {@link #isPinned() pinned}, or if
	 *                                       {@code target} is not {@code null} and this data
	 *                                       is already a view of other memory, or if this data
	 *                                       reads its memory through a
	 *                                       {@link #getMemOrdering() memory ordering},
	 *                                       which a move would discard
	 */
	default void relocate(MemoryData target, int offset) {
		throw new UnsupportedOperationException("Only transient memory can be relocated");
	}

	/**
	 * Returns a view of the region this data describes, bound directly to the {@link Memory}
	 * backing it at the moment of the call rather than through this object or its delegate chain.
	 *
	 * <p>Destroying this data (or the root it delegates to) clears that object's reference to
	 * its memory, but not the view's: the view keeps the same memory, offset, length and atomic
	 * length. It does not keep the memory itself alive &mdash; whoever needs the memory to outlive
	 * a destroy must hold it some other way, for example with a
	 * {@link org.almostrealism.hardware.mem.KernelMemoryGuard} scheduling lease. The view's root
	 * never frees the captured memory; destroying that root only frees memory the root acquired
	 * afterwards by being moved to another provider. Data that has already been destroyed has
	 * nothing to bind to, and is returned unchanged.</p>
	 *
	 * @return a view of this data's current memory, or this data if it has been destroyed
	 */
	default MemoryData detachedView() {
		Memory mem = getMem();
		return mem == null ? this : detachedView(mem);
	}

	/**
	 * Returns a view of the region this data describes, bound to the given {@link Memory}
	 * rather than to whatever memory backs this data when the view is used. The view has this
	 * data's offset, length and atomic length within that memory, and this data's
	 * {@link #getMemOrdering() memory ordering}, so it reads each element where this data does;
	 * see {@link #detachedView()} for how its lifetime relates to the memory's.
	 *
	 * <p>The memory the view is bound to spans the backing memory of this data's root: its
	 * {@link #getDelegatedLength() delegated length} when the root is itself laid out by an
	 * ordering, and its length otherwise.</p>
	 *
	 * @param mem the memory to bind the view to, which must be memory this data's root describes
	 * @return a view of this data's region within {@code mem}
	 */
	default MemoryData detachedView(Memory mem) {
		MemoryData root = getRootDelegate();
		int rootLength = root.getMemOrdering() == null ? root.getMemLength() : root.getDelegatedLength();
		Bytes storage = new BytesView(mem, root.getOffset() + rootLength);
		return new Bytes(getMemLength(), getAtomicMemLength(), storage, getOffset(), getMemOrdering());
	}

	/**
	 * Returns whether this data still has memory that can be read from.
	 *
	 * <p>Stronger than {@link #isDestroyed()}, which only asks whether this
	 * object still points at memory. Memory can also have been released while
	 * this object goes on pointing at it — the native types keep returning the
	 * address of a block that has already been freed — so the provider that
	 * handed the memory out is asked as well.</p>
	 *
	 * @return {@code true} if the memory is still usable
	 */
	default boolean isAvailable() {
		Memory mem = getMem();
		if (mem == null) return false;

		MemoryProvider provider = mem.getProvider();
		return provider == null || !provider.isReleased(mem);
	}

	/**
	 * Returns whether the range this data describes lies within its memory.
	 *
	 * <p>Nothing downstream can tell that it does not. A kernel is given the
	 * address, the offset and the length, and reads what the arithmetic
	 * produces; a range that overruns its allocation lands on whatever happens
	 * to follow it.</p>
	 *
	 * @return {@code true} if the range fits, or if its extent cannot be known
	 */
	default boolean isWithinBounds() {
		Memory mem = getMem();
		if (mem == null) return false;

		MemoryProvider provider = mem.getProvider();
		return provider == null
				|| provider.isWithinBounds(mem, getOffset(), getAtomicMemLength());
	}

	/**
	 * Reads data from a {@link ByteBuffer} into this memory — the primary form
	 * of the system-boundary ingest surface for serialized values. The buffer
	 * may be heap- or direct-backed (a mapped file, a payload handed over by a
	 * driver), and its byte order is respected.
	 *
	 * <p>Expects data in double format (8 bytes per element), read from the
	 * buffer's current position; {@code getMemLength()} elements are consumed.
	 * All values reach the backing memory in a single transfer.</p>
	 *
	 * <p>Data with a {@link #getMemOrdering() memory ordering} is refused: its logical elements
	 * are not its memory in order, and an ordering may leave elements without any memory to
	 * receive a value.</p>
	 *
	 * @param b Buffer containing serialized double values
	 * @throws UnsupportedOperationException if this data has a memory ordering
	 */
	default void read(ByteBuffer b) {
		if (getMemOrdering() != null) {
			throw new UnsupportedOperationException("Serialized values cannot be read into ordered MemoryData");
		}

		double values[] = new double[getMemLength()];
		b.asDoubleBuffer().get(values);
		getMem().set(getOffset(), values);
	}

	/**
	 * Reads data from a byte array into this memory.
	 *
	 * <p>Adapter for callers holding a heap array (e.g. a database driver
	 * result); the {@link ByteBuffer} form is the primary ingest surface.
	 * Expects data in double format (8 bytes per element). The byte array must
	 * contain at least {@code getMemLength() * 8} bytes.</p>
	 *
	 * @param b Byte array containing serialized double values
	 */
	default void read(byte b[]) {
		read(ByteBuffer.wrap(b));
	}

	/**
	 * Reads data from an input stream into this memory.
	 *
	 * <p>Expects data in double format (8 bytes per element). Reads exactly
	 * {@code getMemLength() * 8} bytes from the stream, and nothing reaches this
	 * memory unless all of them were read.</p>
	 *
	 * @param in Input stream to read from
	 * @throws EOFException If the stream ends before all of the values were read
	 * @throws IOException If reading from the stream fails
	 */
	default void read(InputStream in) throws IOException {
		int expected = Double.BYTES * getMemLength();
		byte[] values = in.readNBytes(expected);

		if (values.length < expected) {
			throw new EOFException("Expected " + expected + " bytes but the stream ended after " + values.length);
		}

		read(ByteBuffer.wrap(values));
	}

	/**
	 * Serializes this memory data to a byte array.
	 *
	 * <p>Converts all double values to bytes (8 bytes per element, big-endian). The returned
	 * array will contain {@code getMemLength() * 8} bytes. The values are the logical elements
	 * in order, as {@link #toArray()} returns them, so data with a
	 * {@link #getMemOrdering() memory ordering} is written as it reads rather than as it is
	 * laid out in memory.</p>
	 *
	 * @return Byte array containing serialized data
	 */
	default byte[] persist() {
		if (getMemOrdering() == null) {
			return getMem().getBytes(getOffset(), getMemLength()).array();
		}

		ByteBuffer bytes = ByteBuffer.allocate(Double.BYTES * getMemLength());
		bytes.asDoubleBuffer().put(toArray());
		return bytes.array();
	}

	/**
	 * Writes this memory data to an output stream.
	 *
	 * <p>Writes the bytes {@link #persist()} returns to the stream.</p>
	 *
	 * @param out Output stream to write to
	 * @throws IOException If writing to the stream fails
	 */
	default void persist(OutputStream out) throws IOException {
		out.write(persist());
	}

	/**
	 * Returns the offset into the underlying {@link Memory} where this data begins.
	 *
	 * <p>For delegated {@link MemoryData}, offsets accumulate through the delegation chain:
	 * <pre>
	 * Base Memory: [===================]
	 * Delegate A:      [==========]       offset 100
	 * Delegate B:         [====]          offset 50 from A
	 * B.getOffset() returns: 100 + 50 = 150
	 * </pre>
	 *
	 * @return The absolute offset in double-sized elements from the start of underlying memory
	 * @throws IllegalArgumentException If a circular delegate reference is detected
	 */
	default int getOffset() {
		if (getDelegate() == null) {
			return getDelegateOffset();
		} else if (getDelegate() == this) {
			throw new IllegalArgumentException("Circular delegate reference");
		} else {
			return getDelegateOffset() + getDelegate().getOffset();
		}
	}

	/**
	 * Returns the length of this memory data in double-sized elements.
	 *
	 * <p>This is the logical length of data accessible through this view. For delegated
	 * memory, this may be smaller than the underlying memory's total size.</p>
	 *
	 * @return The number of double values this memory data represents
	 */
	int getMemLength();

	/**
	 * Returns the atomic memory length, used for memory allocation sizing.
	 *
	 * <p>For most implementations, this equals {@link #getMemLength()}. Some specialized
	 * implementations may override this for different allocation sizes.</p>
	 *
	 * @return The atomic memory length
	 */
	default int getAtomicMemLength() {
		return getMemLength();
	}

	/**
	 * Returns the delegated length accounting for {@link TraversalOrdering}.
	 *
	 * <p>When a {@link #getMemOrdering() memory ordering} is set, this returns the ordering's
	 * length if specified, otherwise falls back to {@link #getMemLength()}.</p>
	 *
	 * @return The delegated length
	 */
	default int getDelegatedLength() {
		if (getMemOrdering() == null) {
			return getMemLength();
		} else {
			return getMemOrdering().getLength().orElse(getMemLength());
		}
	}

	/**
	 * If a delegate is set using this method, then the {@link Memory} for the delegate
	 * should be used to store and retrieve data, with the specified offset. The offset
	 * size is based on the size of a double, it indicates the number of double values
	 * to skip over to get to the location in the {@link Memory} where data should be
	 * kept.
	 *
	 * @param m      The delegate {@link MemoryData} whose memory will be used
	 * @param offset The offset in doubles from the start of the delegate's memory
	 */
	default void setDelegate(MemoryData m, int offset) {
		if (m == this) {
			throw new IllegalArgumentException("Circular delegate reference");
		}

		setDelegate(m, offset, null);
	}

	/**
	 * If a delegate is set using this method, then the {@link Memory} for the delegate
	 * should be used to store and retrieve data, with the specified offset. The offset
	 * size is based on the size of a double, it indicates the number of double values
	 * to skip over to get to the location in the {@link Memory} where data should be
	 * kept.
	 *
	 * @param m      The delegate {@link MemoryData} whose memory will be used
	 * @param offset The offset in doubles from the start of the delegate's memory
	 * @param order  The traversal ordering for accessing the delegate's memory, or null for default
	 */
	void setDelegate(MemoryData m, int offset, TraversalOrdering order);

	/**
	 * Returns the delegate {@link MemoryData} that this instance references.
	 *
	 * @return The delegate, or null if this instance owns its own memory
	 */
	@Override
	MemoryData getDelegate();

	/**
	 * Returns the offset from the delegate's base (not absolute offset).
	 *
	 * @return The local offset relative to the delegate
	 */
	int getDelegateOffset();

	/**
	 * Returns the {@link TraversalOrdering} through which this data is laid out in its memory:
	 * logical element {@code i} is stored at {@code getOffset() + getMemOrdering().indexOf(i)},
	 * and is absent (reads as zero) when that position is negative.
	 *
	 * <p>This is the only ordering of the data. A view of data that is itself ordered includes
	 * the ordering it inherits in this one when the view is created (see
	 * {@link #getViewOrdering(TraversalOrdering, int, long)}), so it is never necessary to consult the
	 * delegate to find where an element is stored.</p>
	 *
	 * @return The ordering, or null if element {@code i} is stored at {@code getOffset() + i}
	 */
	TraversalOrdering getMemOrdering();

	/**
	 * Returns the ordering of a view of this data whose elements start at logical element
	 * {@code offset} of this data and are read through {@code order} of their own: the view's
	 * element {@code i} is element {@code offset + order.indexOf(i)} of this data, which is stored
	 * where this data's {@link #getMemOrdering() memory ordering} says. When this data has no
	 * memory ordering its logical elements are its memory in order, the view needs nothing from
	 * it, and the ordering of the view is {@code order} alone (with the offset counted in memory,
	 * as {@link #getOffset()} does).
	 *
	 * <p>A view of ordered data reads only its logical elements, so the elements of this data the
	 * view reaches, {@code offset} plus the {@link TraversalOrdering#getLength() length} of
	 * {@code order} (or {@code count} when it has no length), must lie within
	 * {@link #getMemLength()}. Whether or not this data is ordered, the view's own ordering must
	 * be defined over each of its {@code count} elements, its
	 * {@link TraversalOrdering#getIndexCount() index count}: a lookup table with fewer entries
	 * would be read past its end.</p>
	 *
	 * @param order  the view's own ordering, or {@code null}
	 * @param offset the logical element of this data at which the view starts
	 * @param count  the number of logical elements of the view
	 * @return the ordering of the view, or {@code null} if it has none
	 * @throws HardwareException if this data is ordered and the view reaches beyond its logical
	 *                           elements, as a view of any data that reaches beyond it is rejected,
	 *                           or if {@code order} is defined over fewer than {@code count} indices,
	 *                           whether or not this data is ordered
	 */
	default TraversalOrdering getViewOrdering(TraversalOrdering order, int offset, long count) {
		OptionalInt indices = order == null ? OptionalInt.empty() : order.getIndexCount();
		if (indices.isPresent() && count > indices.getAsInt()) {
			throw new HardwareException("The ordering of a view is defined over only " + indices.getAsInt() +
					" of its " + count + " elements");
		}

		TraversalOrdering layout = getMemOrdering();
		if (layout == null) return order;

		long required = order == null || order.getLength().isEmpty() ? count : order.getLength().getAsInt();
		if (offset < 0 || offset + required > getMemLength()) {
			throw new HardwareException("A view of " + required + " elements at " + offset +
					" extends beyond the " + getMemLength() + " elements of its delegate");
		}

		TraversalOrdering inherited = layout.from(offset);
		return order == null ? inherited : order.compose(inherited);
	}

	/**
	 * Returns {@code true} when logical element {@code i} of this memory is element {@code i}
	 * of its backing memory, so that a value written to the backing memory in order is read back
	 * in the same order. That holds when there is no {@link #getMemOrdering() memory ordering};
	 * an implementation that maps its logical elements in any other way, such as a shape that
	 * repeats or permutes them, refines this.
	 *
	 * @return whether this memory's logical elements are its backing memory in order
	 */
	default boolean isRegularLayout() {
		return getMemOrdering() == null;
	}

	/**
	 * Returns {@code true} if this instance and {@code other} present the same elements of
	 * the same underlying memory in the same order, so that element {@code i} of one is
	 * element {@code i} of the other. This holds for distinct views of one collection that
	 * differ only in shape, such as a reshape of it, and fails for a view of part of it or
	 * of a different region. Views whose {@link #getMemOrdering() orderings} are not both
	 * {@code null} are only recognized when those orderings are equal.
	 *
	 * @param other the memory data to compare with
	 * @return {@code true} if both expose the same elements of the same memory in the same order
	 */
	default boolean hasSameElements(MemoryData other) {
		if (other == this) return true;
		if (other == null || getRootDelegate() != other.getRootDelegate()) return false;

		return getOffset() == other.getOffset()
				&& getMemLength() == other.getMemLength()
				&& Objects.equals(getMemOrdering(), other.getMemOrdering());
	}

	/**
	 * Returns {@code true} if all the memory {@code other} occupies is memory this data occupies.
	 * That is so when {@code other} is this data or a view of it at any depth, and also when it is a
	 * view of the same {@link Memory} created in any other way, such as a different view of the
	 * collection this data is itself a view of, that lies within this one.
	 *
	 * <p>The range each one occupies is the one {@link #overlaps(MemoryData)} compares, so data
	 * that contains another also overlaps it. Data whose {@link #isRegularLayout() layout} repeats,
	 * skips or permutes elements may not occupy all of that range, so the only data it is known to
	 * contain is data that has the {@link #hasSameElements(MemoryData) same elements}, and the views
	 * made from such data.</p>
	 *
	 * @param other the memory data to compare with
	 * @return {@code true} only if no element of {@code other} is stored outside the memory of this data
	 * @see #overlaps(MemoryData)
	 */
	default boolean contains(MemoryData other) {
		for (MemoryData m = other; m != null; m = m.getDelegate()) {
			if (hasSameElements(m)) return true;
		}

		return isRegularLayout() && getMem() != null && getMem() == other.getMem()
				&& getOffset() <= other.getOffset()
				&& other.getOffset() + other.getOccupiedLength() <= getOffset() + getOccupiedLength();
	}

	/**
	 * Returns {@code true} if this data and {@code other} may have memory in common: they refer to
	 * the same {@link Memory} and the ranges they {@link #getOccupiedLength() occupy} in it intersect.
	 *
	 * @param other the memory data to compare with
	 * @return {@code false} only if writing to one cannot change the other
	 * @see #contains(MemoryData)
	 */
	default boolean overlaps(MemoryData other) {
		return getMem() != null && getMem() == other.getMem()
				&& getOffset() < other.getOffset() + other.getOccupiedLength()
				&& other.getOffset() < getOffset() + getOccupiedLength();
	}

	/**
	 * Returns the number of values of its {@link Memory}, from its {@link #getOffset() offset}, that
	 * this data may read or write. Data with a {@link #getMemOrdering() memory ordering} may address
	 * fewer or more values than it has elements, so its range is the larger of its
	 * {@link #getMemLength() number of elements} and its {@link #getDelegatedLength() delegated length}.
	 * {@link #contains(MemoryData)} and {@link #overlaps(MemoryData)} both compare this range.
	 *
	 * @return the length of the range of memory this data occupies
	 */
	private int getOccupiedLength() {
		return Math.max(getMemLength(), getDelegatedLength());
	}

	/**
	 * Returns a stream of all double values in this memory data.
	 *
	 * @return A {@link DoubleStream} of all values
	 */
	default DoubleStream doubleStream() {
		return doubleStream(0, getMemLength());
	}

	/**
	 * Returns a stream of double values for a specific range.
	 *
	 * @param offset Starting index
	 * @param length Number of elements
	 * @return A {@link DoubleStream} of the specified range
	 */
	default DoubleStream doubleStream(int offset, int length) {
		if (getMemOrdering() == null) {
			return DoubleStream.of(toArray(offset, length));
		} else {
			return IntStream.range(offset, offset + length).mapToDouble(this::toDouble);
		}
	}

	/**
	 * Counts the number of values matching a predicate.
	 *
	 * @param predicate The condition to test
	 * @return The count of matching values
	 */
	default int count(DoublePredicate predicate) {
		return Math.toIntExact(doubleStream().filter(predicate).count());
	}

	/**
	 * Returns the double value at the specified index.
	 *
	 * <p>A negative index reads as 0.0, and an index at or beyond {@link #getMemLength()} is out
	 * of range and is rejected, matching {@link #toArray(int, int)}. Both are decided before a
	 * {@link TraversalOrdering} is applied: the ordering of a view of ordered data starts with a
	 * shift into its delegate, which would otherwise map such an index to a stored element
	 * outside the view. Within range, the index is mapped through the ordering, if any, to find
	 * where the element is stored, and an element the ordering leaves absent reads as 0.0.</p>
	 *
	 * @param index The logical index
	 * @return The double value at that index
	 * @throws IllegalArgumentException If {@code index} is at or beyond the length of this data
	 */
	default double toDouble(int index) {
		if (index < 0) return 0.0;
		if (index >= getMemLength()) {
			throw new IllegalArgumentException("Array extends beyond the length of this MemoryData");
		}

		if (getMemOrdering() == null) {
			return getMem().toDouble(getOffset() + index);
		}

		index = getMemOrdering().indexOf(index);
		if (index < 0) return 0.0;

		return getMem().toDouble(getOffset() + index);
	}

	/**
	 * Converts a range of this memory data to a double array.
	 *
	 * <p>If a {@link TraversalOrdering} is set, values are accessed through the ordering.
	 * Otherwise, values are copied directly from underlying memory.</p>
	 *
	 * @param offset Starting index
	 * @param length Number of elements to copy
	 * @return A new double array containing the specified range
	 * @throws IllegalArgumentException If the range extends beyond this data's length
	 */
	default double[] toArray(int offset, int length) {
		if (offset + length > getMemLength()) {
			throw new IllegalArgumentException("Array extends beyond the length of this MemoryData");
		}

		if (getMemOrdering() == null) {
			return getMem().toArray(getOffset() + offset, length);
		} else {
			return doubleStream(offset, length).toArray();
		}
	}

	/**
	 * Converts all data to a double array.
	 *
	 * @return A new double array containing all values
	 */
	default double[] toArray() {
		return toArray(0, getMemLength());
	}

	/**
	 * Converts all data to an int array, for integer data crossing a host boundary such as index
	 * tensors loaded from a file. Memory that has not been through an FP32 device holds every
	 * {@code int} exactly, so values above {@code 2^24} survive the read.
	 *
	 * @return A new int array containing all values
	 * @throws IllegalArgumentException If a value is not a whole number within the range of an int
	 */
	default int[] toIntArray() {
		double[] values = toArray();
		int[] integers = new int[values.length];
		for (int i = 0; i < values.length; i++) {
			integers[i] = (int) values[i];
			if (integers[i] != values[i]) {
				throw new IllegalArgumentException("Value " + values[i] + " at " + i + " is not an int");
			}
		}

		return integers;
	}

	/**
	 * Converts a range of this memory data to a float array.
	 *
	 * <p>Values are cast from double to float precision.</p>
	 *
	 * @param offset Starting index
	 * @param length Number of elements to copy
	 * @return A new float array containing the specified range
	 * @throws IllegalArgumentException If the range extends beyond this data's length
	 */
	default float[] toFloatArray(int offset, int length) {
		if (offset + length > getMemLength()) {
			throw new IllegalArgumentException("Array extends beyond the length of this MemoryData");
		}

		if (getMemOrdering() == null) {
			float out[] = new float[length];
			getMem(offset, out, 0, length);
			return out;
		} else {
			double raw[] = toArray(offset, length);
			float out[] = new float[raw.length];
			for (int i = 0; i < raw.length; i++) {
				out[i] = (float) raw[i];
			}

			return out;
		}
	}

	/**
	 * Converts all data to a float array.
	 *
	 * @return A new float array containing all values
	 */
	default float[] toFloatArray() {
		return toFloatArray(0, getMemLength());
	}

	/**
	 * Returns a string representation of a slice of this memory as a bracketed array.
	 *
	 * @param offset Starting element index
	 * @param length Number of elements to include
	 * @return String in the format {@code [e0, e1, ..., eN]}
	 */
	default String toArrayString(int offset, int length) {
		return Arrays.toString(toArray(offset, length));
	}

	/**
	 * Returns a string representation of all elements in this memory as a bracketed array.
	 *
	 * @return String in the format {@code [e0, e1, ..., eN]}
	 */
	default String toArrayString() {
		return Arrays.toString(toArray());
	}

	@Override
	default Expression<Double> getValue(Expression... pos) {
		throw new UnsupportedOperationException();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Membership agrees with {@link #toDouble(int)}: an index is a member when it lies within
	 * {@link #getMemLength()} and, when a {@link #getMemOrdering() memory ordering} is applied,
	 * the ordering also gives it a position in memory (an absent element reads as zero). The
	 * range is part of the condition even with an ordering, since the shift that starts the
	 * ordering of a view would give an index outside the view a position. The ordering is
	 * consulted only for an index within the range, since a lookup table cannot be read outside
	 * its range: an index known to be out of range is not looked up at all, and otherwise the two
	 * are joined by a {@link Conditional}, not a conjunction, whose operands are all evaluated.</p>
	 */
	@Override
	default Expression<Boolean> containsIndex(Expression<Integer> index) {
		Expression<Boolean> inRange = index.greaterThanOrEqual(0).and(index.lessThan(getMemLength()));
		TraversalOrdering order = getMemOrdering();
		if (order == null || !inRange.booleanValue().orElse(true)) return inRange;

		return Conditional.of(inRange, order.containsIndex(index), new BooleanConstant(false));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The value is read as {@link #toDouble(int)} reads it, through the
	 * {@link #getMemOrdering() memory ordering} when there is one, so an absent element is
	 * zero and a constant read of this data agrees with {@link #containsIndex(Expression)}.</p>
	 */
	@Override
	default Expression<Double> getValueAt(Expression pos) {
		int i = pos.intValue().orElseThrow(UnsupportedOperationException::new);

		if (i >= getMemLength()) {
			throw new IllegalArgumentException(i + " is out of bounds for MemoryData of length " + getMemLength());
		}

		if (getMem() == null) {
			throw new UnsupportedOperationException();
		}

		return new DoubleConstant(toDouble(i));
	}

	@Override
	default Expression uniqueNonZeroOffset(Index globalIndex, Index localIndex, Expression<?> targetIndex) {
		return null;
	}

	/**
	 * Copies all data from another {@link MemoryData} to this memory starting at the specified offset.
	 *
	 * <p>This performs a {@link MemoryData}-to-{@link MemoryData} copy and is deliberately
	 * named distinctly from the array and indexed scalar write surfaces so that the
	 * copy operation can be identified at every call site.</p>
	 *
	 * @param offset Starting index in this memory
	 * @param src Source memory data
	 */
	default void setFrom(int offset, MemoryData src) {
		setFrom(offset, src, 0, src.getMemLength());
	}

	/**
	 * Copies a range from another {@link MemoryData} to this memory starting at index 0.
	 *
	 * @param src Source memory data
	 * @param srcOffset Starting index in source
	 * @param length Number of elements to copy
	 */
	default void setFrom(MemoryData src, int srcOffset, int length) {
		setFrom(0, src, srcOffset, length);
	}

	/**
	 * Copies a range from another {@link MemoryData} to this memory.
	 *
	 * <p>The copy moves backing memory, so both ranges are bounded by the
	 * {@link #getDelegatedLength() delegated length} of their {@link MemoryData}, which an
	 * ordering can make shorter or longer than its logical length.</p>
	 *
	 * @param offset Starting index in this memory
	 * @param src Source memory data
	 * @param srcOffset Starting index in source
	 * @param length Number of elements to copy
	 * @throws IllegalArgumentException If source or destination ranges are invalid
	 */
	default void setFrom(int offset, MemoryData src, int srcOffset, int length) {
		if (src.getDelegatedLength() < srcOffset + length) {
			throw new IllegalArgumentException("Source MemoryData is not long enough to provide the requested data");
		} else if (offset + length > getDelegatedLength()) {
			throw new IllegalArgumentException("MemoryData region extends beyond the length of this MemoryData");
		}

		if (getDelegate() == null) {
			setFrom(getMem(), getOffset() + offset, src, srcOffset, length);
		} else {
			getDelegate().setFrom(getDelegateOffset() + offset, src, srcOffset, length);
		}
	}

	/**
	 * Reads a range of data from this memory into a float array.
	 *
	 * @param sOffset Starting index in this memory (source offset)
	 * @param out Destination float array
	 * @param oOffset Starting index in destination array (output offset)
	 * @param length Number of elements to copy
	 */
	default void getMem(int sOffset, float out[], int oOffset, int length) {
		if (getDelegate() == null) {
			getMem(getMem(), getOffset() + sOffset, out, oOffset, length);
		} else {
			getDelegate().getMem(getDelegateOffset() + sOffset, out, oOffset, length);
		}
	}

	/**
	 * Reads a range of data from this memory into a double array.
	 *
	 * @param sOffset Starting index in this memory (source offset)
	 * @param out Destination double array
	 * @param oOffset Starting index in destination array (output offset)
	 * @param length Number of elements to copy
	 */
	default void getMem(int sOffset, double out[], int oOffset, int length) {
		if (getDelegate() == null) {
			getMem(getMem(), getOffset() + sOffset, out, oOffset, length);
		} else {
			getDelegate().getMem(getDelegateOffset() + sOffset, out, oOffset, length);
		}
	}

	/**
	 * Low-level method to write float array data directly to {@link Memory}.
	 *
	 * <p>Delegates to the memory's {@link io.almostrealism.code.MemoryProvider} for the actual write.
	 * This is used internally by the default {@link #setMem} methods.</p>
	 *
	 * @param mem Target memory
	 * @param offset Starting offset in memory
	 * @param source Source float array
	 * @param srcOffset Starting index in source array
	 * @param length Number of elements to write
	 */
	static void setMem(Memory mem, int offset, float[] source, int srcOffset, int length) {
		mem.getProvider().setMem(mem, offset, source, srcOffset, length);
	}

	/**
	 * Low-level method to write double array data directly to {@link Memory}.
	 *
	 * <p>Delegates to the memory's {@link io.almostrealism.code.MemoryProvider} for the actual write.
	 * This is used internally by the default {@link #setMem} methods.</p>
	 *
	 * @param mem Target memory
	 * @param offset Starting offset in memory
	 * @param source Source double array
	 * @param srcOffset Starting index in source array
	 * @param length Number of elements to write
	 */
	static void setMem(Memory mem, int offset, double[] source, int srcOffset, int length) {
		mem.getProvider().setMem(mem, offset, source, srcOffset, length);
	}

	/**
	 * Low-level method to copy data between {@link Memory} objects.
	 *
	 * <p>Delegates to the memory's {@link io.almostrealism.code.MemoryProvider} for the actual copy.
	 * This is used internally by the default {@link #setFrom} methods.</p>
	 *
	 * @param mem Target memory
	 * @param offset Starting offset in target memory
	 * @param src Source memory data
	 * @param srcOffset Starting offset in source memory
	 * @param length Number of elements to copy
	 */
	static void setFrom(Memory mem, int offset, MemoryData src, int srcOffset, int length) {
		mem.getProvider().setMem(mem, offset, src.getMem(), src.getOffset() + srcOffset, length);
	}

	/**
	 * Low-level method to read data from {@link Memory} into a float array.
	 *
	 * <p>Delegates to the memory's {@link io.almostrealism.code.MemoryProvider} for the actual read.
	 * This is used internally by the default {@link #getMem} methods.</p>
	 *
	 * @param mem Source memory
	 * @param sOffset Starting offset in source memory
	 * @param out Destination float array
	 * @param oOffset Starting index in destination array
	 * @param length Number of elements to read
	 */
	static void getMem(Memory mem, int sOffset, float out[], int oOffset, int length) {
		mem.getProvider().getMem(mem, sOffset, out, oOffset, length);
	}

	/**
	 * Low-level method to read data from {@link Memory} into a double array.
	 *
	 * <p>Delegates to the memory's {@link io.almostrealism.code.MemoryProvider} for the actual read.
	 * This is used internally by the default {@link #getMem} methods.</p>
	 *
	 * @param mem Source memory
	 * @param sOffset Starting offset in source memory
	 * @param out Destination double array
	 * @param oOffset Starting index in destination array
	 * @param length Number of elements to read
	 */
	static void getMem(Memory mem, int sOffset, double out[], int oOffset, int length) {
		mem.getProvider().getMem(mem, sOffset, out, oOffset, length);
	}
}
