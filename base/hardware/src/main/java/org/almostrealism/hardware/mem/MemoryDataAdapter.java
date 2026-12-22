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

package org.almostrealism.hardware.mem;

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.expression.Expression;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;
import java.util.function.IntToDoubleFunction;
import java.util.stream.IntStream;

/**
 * Base implementation of {@link MemoryData} with delegation support and memory versioning.
 *
 * <p>{@link MemoryDataAdapter} provides the foundation for all hardware-accessible memory types,
 * supporting both direct memory ownership and zero-copy delegation to other memory. It implements
 * memory versioning to enable efficient switching between different hardware backends without
 * unnecessary copying.</p>
 *
 * <h2>Memory Ownership Models</h2>
 *
 * <p>A {@link MemoryDataAdapter} instance operates in one of two modes:</p>
 *
 * <h3>1. Direct Ownership (Root Memory)</h3>
 * <p>The instance directly owns a {@link Memory} object allocated from a {@link MemoryProvider}:</p>
 * <pre>{@code
 * class MyMemory extends MemoryDataAdapter {
 *     public MyMemory(int size) {
 *         init();  // Allocates Memory from Hardware.getLocalHardware()
 *     }
 *
 *     public int getMemLength() { return 1000; }
 * }
 *
 * MyMemory memory = new MyMemory(1000);
 * // memory.getMem() returns directly-owned Memory instance
 * }</pre>
 *
 * <h3>2. Delegated Memory (Zero-Copy View)</h3>
 * <p>The instance is a lightweight view into another {@link MemoryData} at a specified offset:</p>
 * <pre>{@code
 * MemoryData original = new MyMemory(10000);
 * MemoryData view = new MyMemory(100);
 * view.setDelegate(original, 500, null);  // View bytes 500-600 of original
 *
 * // view.getMem() returns original.getMem()
 * // view modifications affect original at offset 500
 * }</pre>
 *
 * <p>Delegation enables zero-copy patterns like:</p>
 * <ul>
 *   <li>Range views (see {@link Bytes#range(int, int)})</li>
 *   <li>Heap suballocation (see {@link Heap#allocate(int)})</li>
 *   <li>Reshaping and subsetting collections</li>
 * </ul>
 *
 * <h2>Memory Versioning</h2>
 *
 * <p>When memory is reallocated for a different {@link MemoryProvider} (e.g., switching from
 * CPU to GPU), {@link MemoryDataAdapter} maintains versioned copies to avoid redundant transfers:</p>
 *
 * <pre>{@code
 * MemoryData data = new MyMemory(1000);
 *
 * // First allocation on CPU provider
 * data.reallocate(cpuProvider);  // Allocates and copies data
 *
 * // Switch to GPU provider
 * data.reallocate(gpuProvider);  // Allocates GPU memory, keeps CPU version
 *
 * // Switch back to CPU
 * data.reallocate(cpuProvider);  // Reuses existing CPU version (fast!)
 * }</pre>
 *
 * <p>This optimization is controlled by {@code enableMemVersions} (default: true).</p>
 *
 * <h2>Delegation Safety</h2>
 *
 * <p>Delegation is subject to safety constraints to prevent invalid memory access:</p>
 * <ul>
 *   <li><b>No circular delegation</b>: A cannot delegate to itself</li>
 *   <li><b>Depth limit</b>: Maximum delegation depth is 25 (prevents stack overflow)</li>
 *   <li><b>Bounds checking</b>: Offset + length must fit within delegate's bounds</li>
 * </ul>
 *
 * <pre>{@code
 * MemoryData a = new MyMemory(100);
 * MemoryData b = new MyMemory(50);
 *
 * b.setDelegate(a, 0, null);    // OK: 50 bytes within a's 100 bytes
 * b.setDelegate(a, 75, null);   // FAIL: 75 + 50 > 100 (out of bounds)
 * a.setDelegate(a, 0, null);    // FAIL: Circular reference
 * }</pre>
 *
 * <h2>Integration with Heap</h2>
 *
 * <p>Subclasses can override {@link #getDefaultDelegate()} to auto-delegate to the thread-local
 * {@link Heap}, enabling arena allocation without explicit delegation:</p>
 *
 * <pre>{@code
 * // Subclass with heap integration
 * class HeapMemory extends MemoryDataAdapter {
 *     protected Heap getDefaultDelegate() {
 *         return Heap.getDefault();  // Auto-use heap if available
 *     }
 * }
 *
 * // Usage with heap
 * Heap heap = new Heap(10000);
 * heap.use(() -> {
 *     HeapMemory temp = new HeapMemory(100);  // Auto-allocated from heap
 * });
 * }</pre>
 *
 * <h2>Lifecycle Management</h2>
 *
 * <p><b>Destroy:</b> Explicitly destroys owned memory. Delegated instances do not destroy
 * their delegate:</p>
 * <pre>{@code
 * MemoryData root = new MyMemory(1000);
 * MemoryData view = new MyMemory(100);
 * view.setDelegate(root, 0, null);
 *
 * view.destroy();  // Does nothing (delegated)
 * root.destroy();  // Deallocates memory
 * }</pre>
 *
 * <p><b>Finalize:</b> Java finalizer integration is disabled by default ({@code enableFinalizer = false})
 * due to unreliable timing. Explicit {@link #destroy()} is required.</p>
 *
 * <h2>Common Subclasses</h2>
 *
 * <ul>
 *   <li>{@link Bytes}: Raw memory wrapper with atomic element support</li>
 *   <li>PackedCollection: Typed collections with shape and ordering</li>
 *   <li>MemoryBankAdapter: Multi-element banks with indexed access</li>
 * </ul>
 *
 * @see MemoryData
 * @see Bytes
 * @see Heap
 * @see MemoryProvider
 */
public abstract class MemoryDataAdapter implements MemoryData, ConsoleFeatures {
	/** If true, per-provider memory version caching is enabled to avoid redundant transfers. */
	public static boolean enableMemVersions = true;
	/** If true, a finalizer is used to detect and report leaked allocations. */
	public static boolean enableFinalizer = false;

	/** Raw memory backing this data when there is no delegate. */
	private Memory mem;
	/**
	 * Whether this data is responsible for deallocating {@link #mem}: true for memory it
	 * allocated or was handed, false for memory it only borrows from another owner.
	 */
	private boolean memOwned;
	/**
	 * The number of elements {@link #mem} was allocated with, recorded when it becomes this
	 * data's memory; a later, shorter layout does not change it, so it is what is deallocated.
	 */
	private int memLength;
	/** Per-provider cached copies of this memory, keyed by provider, each with its allocated length. */
	private Map<MemoryProvider, Allocation> memVersions;

	/** Delegate memory data that owns the backing storage for this adapter. */
	private MemoryData delegateMem;
	/** Byte offset within the delegate at which this adapter's data begins. */
	private int delegateMemOffset;
	/** The ordering through which this data is laid out in its memory; see {@link #getMemOrdering()}. */
	private TraversalOrdering memOrder;
	/** Whether the contents of this data are meaningful only within a pass; see {@link #isTransient()}. */
	private boolean transientContents;
	/** Whether this data was declared frozen; see {@link #isFrozen()}. */
	private boolean frozen;
	/**
	 * The number of {@link #pin() pins} on this data, while any of which it cannot be
	 * {@link #relocate(MemoryData, int) relocated}; it remains {@link #isTransient() transient}.
	 */
	private int pins;

	/**
	 * Initializes backing memory if no delegate has been set.
	 *
	 * <p>If a delegate exists, does nothing. Otherwise allocates memory from the
	 * default provider or heap. The memory allocated is the {@link #getDelegatedLength()
	 * delegated length}, which is less than the {@link #getMemLength() length} when an ordering
	 * addresses fewer physical elements than there are logical ones.</p>
	 */
	protected void init() {
		if (getDelegate() == null) {
			Heap heap = getDefaultDelegate();
			int length = getDelegatedLength();

			if (heap == null) {
				init(Hardware.getLocalHardware().getMemoryProvider(length).allocate(length));
			} else {
				Bytes data = heap.allocate(length);
				setDelegate(data.getDelegate(), data.getDelegateOffset(), data.getMemOrdering());
				MemoryData.setMem(getMem(), getOffset(), new double[length], 0, length);
			}
		}
	}

	/**
	 * Initializes this adapter with explicitly provided backing memory, taking ownership of
	 * it: destroying this data deallocates the memory.
	 *
	 * @param mem The pre-allocated memory to use as backing storage
	 */
	protected void init(Memory mem) {
		init(mem, true);
	}

	/**
	 * Initializes this adapter with explicitly provided backing memory.
	 *
	 * @param mem   The pre-allocated memory to use as backing storage
	 * @param owned Whether this data becomes responsible for deallocating {@code mem};
	 *              false when the memory's lifetime is managed by another owner
	 */
	protected void init(Memory mem, boolean owned) {
		init(mem, owned, getDelegatedLength());
	}

	/**
	 * Initializes this adapter with backing memory of a known allocated length, the length
	 * every later deallocation of that memory passes to its provider.
	 *
	 * @param mem    The pre-allocated memory to use as backing storage
	 * @param owned  Whether this data becomes responsible for deallocating {@code mem}
	 * @param length The number of elements {@code mem} was allocated with
	 */
	private void init(Memory mem, boolean owned, int length) {
		this.mem = mem;
		this.memOwned = owned;
		this.memLength = length;
	}

	@Override
	public Memory getMem() { return getDelegate() == null ? mem : getDelegate().getMem(); }

	@Override
	public MemoryData getDelegate() { return delegateMem; }

	@Override
	public int getDelegateOffset() { return delegateMemOffset; }

	@Override
	public TraversalOrdering getMemOrdering() { return memOrder; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>An adapter is a view of the backing memory of {@code m}: {@code offset} counts elements
	 * of that memory, and {@code order} alone is this data's {@link #getMemOrdering() memory
	 * ordering}, whatever ordering {@code m} has. An implementation whose elements are instead the
	 * logical elements of {@code m} composes what it inherits into its own ordering with
	 * {@link MemoryData#getViewOrdering(TraversalOrdering, int, long)}.</p>
	 *
	 * <p>The ordering is {@link #setLayout(TraversalOrdering) applied} before the delegate is
	 * checked, since it decides the {@link #getDelegatedLength() delegated length}, and the
	 * previous ordering is restored when the delegate is refused, so a refused call changes
	 * nothing.</p>
	 *
	 * <p>Data that keeps the memory it already has (a {@code null} delegate) cannot be given a
	 * layout that, from {@code offset}, addresses more elements than that memory, which is not
	 * reallocated, nor a negative offset into it. A layout addressing fewer positions than that
	 * memory (such as a mask that stores only some elements) is accepted, and the memory is still
	 * deallocated with the length it was allocated with.</p>
	 *
	 * <p>Whatever the delegate, {@code order} must be defined over every one of the
	 * {@link #getMemLength() elements} of this data, its {@link TraversalOrdering#getIndexCount()
	 * index count}: a lookup table with fewer entries would be read past its end, and a
	 * fixed-length identity shorter than this data would read its last elements from beyond the
	 * {@link #getDelegatedLength() delegated length} that the delegate, or the memory of this
	 * data, was checked against.</p>
	 *
	 * @throws HardwareException if {@code order} is defined over fewer indices than this data has elements,
	 *                           or if this data has memory of its own, {@code m} is {@code null},
	 *                           and {@code offset} is negative or {@code order} addresses more
	 *                           elements from {@code offset} than that memory
	 */
	@Override
	public void setDelegate(MemoryData m, int offset, TraversalOrdering order) {
		TraversalOrdering previous = getMemOrdering();
		int allocated = getDelegate() == null && mem != null ? memLength : -1;
		if (order != previous) setLayout(order);

		try {
			checkDelegate(m, offset);

			OptionalInt indices = order == null ? OptionalInt.empty() : order.getIndexCount();
			if (indices.isPresent() && getMemLength() > indices.getAsInt()) {
				throw new HardwareException("A layout defined over only " + indices.getAsInt() +
						" indices cannot order the " + getMemLength() + " elements of this data");
			}

			if (m == null && allocated >= 0 && (offset < 0 || (long) offset + getDelegatedLength() > allocated)) {
				throw new HardwareException("A layout of " + getDelegatedLength() + " elements at " +
						offset + " exceeds the " + allocated + " elements of the memory of this data");
			}
		} catch (RuntimeException e) {
			if (order != previous) setLayout(previous);
			throw e;
		}

		this.delegateMem = m;
		this.delegateMemOffset = offset;
	}

	/**
	 * Makes {@code order} the {@link #getMemOrdering() memory ordering} of this data. This is
	 * how {@link #setDelegate(MemoryData, int, TraversalOrdering)} changes the layout, and an
	 * implementation that keeps its layout elsewhere overrides it to keep it there.
	 *
	 * @param order the new memory ordering, or {@code null} for none
	 */
	protected void setLayout(TraversalOrdering order) {
		this.memOrder = order;
	}

	/**
	 * Verifies that this data, at its {@link #getDelegatedLength() delegated length}, can be a
	 * view of {@code m} at {@code offset}, without changing anything. A {@code null} delegate is
	 * always acceptable.
	 *
	 * <p>A view of a root without an ordering spans the longer of its logical elements and its
	 * delegated length. A view of data with a {@link #getMemOrdering() memory ordering} spans
	 * that data's backing memory, the delegated length, which may be far shorter than its logical
	 * elements (a sparse matrix): a view whose elements are the logical elements of ordered data
	 * is bounded by them when it is created, by the implementation that composes its ordering.</p>
	 *
	 * @param m      the prospective delegate, or {@code null}
	 * @param offset the offset within {@code m}
	 * @throws IllegalArgumentException if {@code m} is this data
	 * @throws IllegalStateException    if the delegation would be too deep
	 * @throws HardwareException        if this data would not fit within {@code m} at {@code offset}
	 */
	private void checkDelegate(MemoryData m, int offset) {
		if (m == null) return;

		int extent;
		if (m.getMemOrdering() != null) {
			extent = m.getDelegatedLength();
		} else if (m.getDelegate() == null) {
			extent = Math.max(m.getMemLength(), m.getDelegatedLength());
		} else {
			extent = m.getMemLength();
		}

		if (m == this) {
			throw new IllegalArgumentException("Circular delegate reference");
		} else if (m.getDelegateDepth() > 25) {
			throw new IllegalStateException("Delegation depth exceeded");
		} else if (offset < 0 || offset >= extent) {
			throw new HardwareException("Delegate offset is out of bounds");
		} else if ((long) offset + getDelegatedLength() > extent) {
			throw new HardwareException("MemoryData extends beyond the length of the delegate");
		}
	}

	/**
	 * Returns the memory this data reads, from where it reads it, as data with no ordering:
	 * element {@code p} is the element at position {@code p} of this data's
	 * {@link #getMemOrdering() ordering}. Data created over it with an ordering that is a
	 * complete layout of that memory (as the transpose of a sparse matrix is) reads it directly.
	 *
	 * <p>Data that owns its memory is itself the root of that memory, and its length is
	 * its logical length, which for a sparse matrix may exceed the range of an {@code int}; the
	 * memory it reads is then a {@link BytesView} of the memory it owns.</p>
	 *
	 * @return the memory read through this data's ordering
	 */
	protected MemoryData getLayoutMemory() {
		if (getDelegate() == null) {
			return new BytesView(getMem(), getOffset() + getDelegatedLength()).range(getOffset(), getDelegatedLength());
		}

		MemoryData root = getRootDelegate();
		return new Bytes(getDelegatedLength(), root, getOffset() - root.getOffset());
	}

	/**
	 * Writes one double value to this memory at the specified offset.
	 *
	 * <p>This is the only indexed write, and it is declared here rather than on
	 * {@link MemoryData} so that it is reachable only through a concrete
	 * implementation. An indexed scalar write is the shape a host-side loop takes
	 * when it computes values one at a time, and offering it on the interface put
	 * it within reach of every consumer of a {@link MemoryData} reference. A call
	 * that needs to place more than one value either writes through
	 * {@link org.almostrealism.collect.PackedCollection#set(int, double...)} on a
	 * concrete collection reference, or is a computation and belongs in a
	 * {@link io.almostrealism.relation.Producer} rather than at a write site.</p>
	 *
	 * <p>The value is written where {@link #toDouble(int)} reads element {@code offset}: at
	 * {@code getOffset() + getMemOrdering().indexOf(offset)} when there is a
	 * {@link #getMemOrdering() memory ordering}.</p>
	 *
	 * @param offset Index in this memory
	 * @param value Value to write
	 * @throws IllegalArgumentException if the element is absent from the ordering, or is stored
	 *                                  beyond the underlying storage
	 */
	public void setMem(int offset, double value) {
		MemoryData.setMem(getMem(), memoryIndex(offset), new double[] { value }, 0, 1);
	}

	/**
	 * Writes one float value to this memory at the specified offset.
	 *
	 * <p>See {@link #setMem(int, double)} for why only a single value may be
	 * written at an offset, and why this is not declared on {@link MemoryData}.</p>
	 *
	 * @param offset Index in this memory
	 * @param value Value to write
	 */
	public void setMem(int offset, float value) {
		MemoryData.setMem(getMem(), memoryIndex(offset), new float[] { value }, 0, 1);
	}

	/**
	 * Writes {@code values.applyAsDouble(i)} to every element {@code i} of this data that its
	 * {@link #getMemOrdering() memory ordering} stores, each where {@link #toDouble(int)} reads
	 * it. Elements the ordering leaves absent, and memory outside this data's elements, are left
	 * untouched. Without an ordering, every element is written, in one transfer.
	 *
	 * <p>With an ordering, the span of memory between the first and last stored position is read
	 * in one transfer, the stored elements are replaced in that host copy, and the span is
	 * written back in one transfer, so memory in the span that this data does not store keeps
	 * the value it had when it was read. The ordering is consulted once for each logical
	 * element, so the host cost is proportional to the logical length of this data even when the
	 * ordering stores far fewer elements.</p>
	 *
	 * <p>Known limitations of the span write. The span is bounded only by how far apart the
	 * stored positions lie, so a small view of scattered positions transfers the whole range
	 * between them twice. The write-back is a read-modify-write of memory this data does not
	 * own, so a concurrent write elsewhere in the span (another view filled from another thread,
	 * or a kernel writing the root) can be undone. Writing each contiguous run separately would
	 * be a host loop of transfers. Removing both limitations needs a scatter write: a
	 * {@link io.almostrealism.code.MemoryProvider} operation that takes positions and values in
	 * one call, or the write expressed as a kernel.</p>
	 *
	 * @param values the value of each element, by its logical index
	 */
	protected void setStoredMem(IntToDoubleFunction values) {
		TraversalOrdering order = getMemOrdering();
		if (order == null) {
			setMem(0, IntStream.range(0, getMemLength()).mapToDouble(values).toArray());
			return;
		}

		int[] stored = IntStream.range(0, getMemLength()).filter(i -> order.indexOf(i) >= 0).toArray();
		if (stored.length == 0) return;

		int[] indices = IntStream.of(stored).map(i -> storedIndex(order.indexOf(i))).toArray();
		int first = IntStream.of(indices).min().getAsInt();
		int span = IntStream.of(indices).max().getAsInt() - first + 1;

		Memory memory = getMem();
		double[] region = memory.toArray(first, span);
		IntStream.range(0, stored.length).forEach(k -> region[indices[k] - first] = values.applyAsDouble(stored[k]));
		MemoryData.setMem(memory, first, region, 0, span);
	}

	/**
	 * Returns the index within {@link #getMem() memory} at which element {@code index} of this
	 * data is stored, the element {@link #toDouble(int)} reads: {@code getOffset() + index}, or
	 * {@code getOffset() + getMemOrdering().indexOf(index)} when there is a
	 * {@link #getMemOrdering() memory ordering}.
	 *
	 * @param index the logical element
	 * @return the index within memory at which the element is stored
	 * @throws IllegalArgumentException if the element is beyond the {@link #getMemLength() length}
	 *                                  of ordered data, is absent from the ordering, which gives
	 *                                  it no memory, or is stored beyond the underlying storage
	 */
	private int memoryIndex(int index) {
		TraversalOrdering order = getMemOrdering();
		if (order != null && (index < 0 || index >= getMemLength())) {
			throw new IllegalArgumentException("Element " + index + " is beyond the length of this MemoryData");
		}

		int position = order == null ? index : order.indexOf(index);
		if (position < 0) {
			throw new IllegalArgumentException("Element " + index + " is absent from the ordering of this MemoryData");
		}

		return storedIndex(position);
	}

	/**
	 * Returns the index within {@link #getMem() memory} of {@code position}, a position relative
	 * to {@link #getOffset()} that the {@link #getMemOrdering() memory ordering} gave an element.
	 *
	 * @param position the non-negative position of an element relative to this data's offset
	 * @return {@code getOffset() + position}
	 * @throws IllegalArgumentException if the position is stored beyond the underlying storage
	 */
	private int storedIndex(int position) {
		MemoryData root = getRootDelegate();
		if (getOffset() - root.getOffset() + position + 1 > root.getDelegatedLength()) {
			throw new IllegalArgumentException("Offset is beyond the length of this MemoryData");
		}

		return getOffset() + position;
	}

	/**
	 * Writes double values from a host array into this memory, starting at index 0.
	 *
	 * <p>Protected because a bulk host array is the shape a large transfer takes, and
	 * the point of the write surface is that such a transfer is deliberate and rare.
	 * Data entering the system from outside — a file, a message, a serialized form —
	 * arrives through {@link MemoryData#read(java.nio.ByteBuffer)} or
	 * {@link MemoryData#read(java.io.InputStream)}; values a collection is constructed
	 * from arrive through its factories. Neither route needs this, and a caller that
	 * cannot use either is usually computing the values, which belongs in a
	 * {@link io.almostrealism.relation.Producer}.</p>
	 *
	 * @param source Values to write
	 */
	protected void setMem(double[] source) {
		setMem(0, source);
	}

	/**
	 * Writes double values from a host array into this memory at the given offset.
	 *
	 * <p>The offset exists for a container writing into a region of its own storage —
	 * the entry of a bank, for instance — which is why it is reachable only from a
	 * subclass. See {@link #setMem(double[])} for the routes available to everyone
	 * else.</p>
	 *
	 * <p>The write must stay within the region this {@link MemoryData} owns, its
	 * {@link #getDelegatedLength() delegated length} (which an ordering can make shorter or
	 * longer than its logical length), as well as
	 * within the underlying storage it delegates to. The second alone would let a write
	 * into one entry of a bank continue into the entries that follow it, since those are
	 * part of the same storage.</p>
	 *
	 * <p>With a {@link #getMemOrdering() memory ordering}, each value is written where
	 * {@link #toDouble(int)} reads its element, as {@link #setMem(int, double)} writes it, and
	 * the elements must lie within the {@link #getMemLength() length} of this data.</p>
	 *
	 * @param offset Index in this memory
	 * @param source Values to write
	 * @throws IllegalArgumentException if the write extends beyond this memory or its storage
	 */
	protected void setMem(int offset, double[] source) {
		if (getMemOrdering() != null) {
			if (offset < 0 || offset + source.length > getMemLength()) {
				throw new IllegalArgumentException("Array extends beyond the length of this MemoryData");
			}

			for (int i = 0; i < source.length; i++) {
				setMem(offset + i, source[i]);
			}

			return;
		}

		if (offset < 0 || offset + source.length > getDelegatedLength()) {
			throw new IllegalArgumentException("Array extends beyond the length of this MemoryData");
		}

		MemoryData root = getRootDelegate();

		if (getOffset() - root.getOffset() + offset + source.length > root.getDelegatedLength()) {
			throw new IllegalArgumentException("Array extends beyond the length of the underlying storage");
		}

		MemoryData.setMem(getMem(), getOffset() + offset, source, 0, source.length);
	}

	/**
	 * Writes float values from a host array into this memory, starting at index 0.
	 *
	 * <p>See {@link #setMem(double[])} for why this is not public.</p>
	 *
	 * @param source Values to write
	 */
	protected void setMem(float[] source) {
		if (getMemOrdering() != null) {
			for (int i = 0; i < source.length; i++) {
				setMem(i, source[i]);
			}

			return;
		}

		MemoryData.setMem(getMem(), getOffset(), source, 0, source.length);
	}

	public Heap getDefaultDelegate() { return null; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Membership is that of {@link MemoryData#containsIndex(Expression)}, which follows the
	 * {@link #getMemOrdering() memory ordering} as {@link #toDouble(int)} does.</p>
	 */
	@Override
	public Expression<Boolean> containsIndex(Expression<Integer> index) {
		return MemoryData.super.containsIndex(index);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A version of this data cached on {@code provider} is reused when it can hold the
	 * current layout. A cached version allocated for a shorter layout than the current one
	 * (the layout grew back after the version was cached) is deallocated instead, and new
	 * memory of the current length is allocated on {@code provider}.</p>
	 */
	@Override
	public void reallocate(MemoryProvider<?> provider) {
		if (getOffset() != 0) {
			throw new HardwareException("Cannot reallocate memory with non-zero offset");
		}

		Allocation cached = memVersions == null ? null : memVersions.remove(provider);

		if (cached != null && cached.length() < getDelegatedLength()) {
			cached.memory().getProvider().deallocate(cached.length(), cached.memory());
			cached = null;
		}

		if (cached == null) {
			MemoryData.super.reallocate(provider);
		} else {
			cached.memory().getProvider().setMem(cached.memory(), 0, this.mem, 0, getDelegatedLength());
			replaceMemory(cached.memory(), cached.length());
		}
	}

	/**
	 * Returns whether this data is responsible for deallocating the given {@link Memory}.
	 *
	 * <p>Only memory this data holds can be owned by it: its current backing memory, when it
	 * allocated that memory or was handed it, and the versions it cached on other providers.
	 * Memory it borrows from another owner, memory reached through a delegate, and any memory
	 * it has no relationship to are not owned.</p>
	 *
	 * @param mem the memory in question
	 * @return true if this data deallocates {@code mem} when it is replaced or destroyed
	 */
	public boolean ownsMemory(Memory mem) {
		if (mem == null) return false;
		if (mem == this.mem) return memOwned;
		return memVersions != null && memVersions.values().stream().anyMatch(v -> v.memory() == mem);
	}

	/**
	 * Replaces the backing memory with {@code mem}, which this data then owns.
	 *
	 * <p>Memory this data owned is deallocated or, when version caching is enabled, kept as
	 * a version on its provider. Memory it only borrowed is neither: it is simply no longer
	 * referenced.</p>
	 *
	 * @param mem the new backing memory
	 */
	@Override
	public void reassign(Memory mem) {
		replaceMemory(mem, getDelegatedLength());
	}

	/**
	 * Replaces the backing memory with {@code mem}, allocated with {@code length} elements,
	 * as {@link #reassign(Memory)} describes.
	 *
	 * @param mem    the new backing memory
	 * @param length the number of elements {@code mem} was allocated with
	 */
	private void replaceMemory(Memory mem, int length) {
		if (delegateMem != null || mem == null) {
			throw new HardwareException("Only root memory can be reassigned");
		}

		if (memOwned) {
			if (enableMemVersions && memVersions == null)
				memVersions = new HashMap<>();

			if (memVersions == null) {
				this.mem.getProvider().deallocate(memLength, this.mem);
			} else {
				memVersions.put(this.mem.getProvider(), new Allocation(this.mem, memLength));
			}
		}

		init(mem, true, length);
	}

	@Override
	public void destroy() {
		if (delegateMem != null && !delegateMem.isDestroyed()) {
			if (mem == null) {
				if (RAM.enableWarnings) warn("Attempting to destroy memory alias");
			} else {
				warn("MemoryData has a delegate, but also directly reserved memory");
			}
		}

		releaseMemory();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Set by the code that allocates this data, with {@link #setTransient(boolean)}.</p>
	 */
	@Override
	public boolean isTransient() { return transientContents; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Pinning and {@link #relocate(MemoryData, int) relocating} are exclusive of one another,
	 * so a relocation either completes before a pin is placed or is refused.</p>
	 */
	@Override
	public synchronized void pin() { pins++; }

	/** {@inheritDoc} */
	@Override
	public synchronized boolean isPinned() { return pins > 0; }

	/**
	 * {@inheritDoc}
	 *
	 * @throws IllegalStateException if this data is not pinned
	 */
	@Override
	public synchronized void unpin() {
		if (pins == 0) throw new IllegalStateException("Memory is not pinned");
		pins--;
	}

	/**
	 * Declares whether the contents of this data are meaningful only within a pass; see
	 * {@link #isTransient()}. Only data with no delegate may be declared transient.
	 *
	 * @param transientContents true when the contents of this data do not outlive a pass
	 * @throws HardwareException if this data is a view of other memory
	 */
	public void setTransient(boolean transientContents) {
		if (transientContents && delegateMem != null) {
			throw new HardwareException("Only memory with no delegate can be declared transient");
		}

		this.transientContents = transientContents;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>This data is frozen when it was {@link #setFrozen(boolean) declared frozen}, when the
	 * data it is a view of is frozen, or when its memory is {@link #isReadOnly() read-only}.
	 * Freezing a view therefore leaves the rest of the memory it views alone, while freezing
	 * the data that owns the memory freezes every view of it.</p>
	 */
	@Override
	public boolean isFrozen() {
		if (frozen) return true;
		if (delegateMem != null) return delegateMem.isFrozen();
		return getMem() != null && isReadOnly();
	}

	/**
	 * Declares whether the values of this data are frozen; see {@link #isFrozen()}.
	 *
	 * @param frozen true when updates (such as an optimizer step) must leave this data unchanged
	 */
	public void setFrozen(boolean frozen) {
		this.frozen = frozen;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The target is checked before anything changes, so a target this data does not fit
	 * within is refused with this data still holding its memory and values. Only then is the
	 * memory this data holds deallocated, as by {@link #destroy()}, and the delegate set. The
	 * check of the pins and the move are one step with respect to {@link #pin()}. Data with a
	 * {@link #getMemOrdering() memory ordering} is refused, since the move sets no ordering
	 * and the length of this data would change between the check and the move.</p>
	 *
	 * @throws HardwareException if this data does not fit within {@code target} at {@code offset}
	 */
	@Override
	public synchronized void relocate(MemoryData target, int offset) {
		if (!isTransient()) {
			throw new UnsupportedOperationException("Only transient memory can be relocated");
		} else if (pins > 0) {
			throw new IllegalStateException("Pinned memory cannot be relocated");
		} else if (target != null && delegateMem != null) {
			throw new IllegalStateException("Memory that is already a view of other memory cannot be relocated");
		} else if (getMemOrdering() != null) {
			throw new IllegalStateException("Memory read through a delegate ordering cannot be relocated");
		}

		checkDelegate(target, offset);
		releaseMemory();
		setDelegate(target, offset, null);
	}

	/**
	 * Deallocates the memory this data holds directly, when it owns it, and every version of
	 * it cached on other providers, leaving no memory reserved by this data itself. Each is
	 * deallocated with the length it was allocated with, whatever the current layout.
	 */
	private void releaseMemory() {
		if (mem != null) {
			if (memOwned) mem.getProvider().deallocate(memLength, mem);
			mem = null;
			memOwned = false;
			memLength = 0;
		}

		if (memVersions != null) {
			Map<MemoryProvider, Allocation> versions = memVersions;
			memVersions = null;
			for (Allocation cached : versions.values()) {
				cached.memory().getProvider().deallocate(cached.length(), cached.memory());
			}
			versions.clear();
		}
	}

	@Override
	public void finalize() {
		if (mem != null) {
			if (enableFinalizer) {
				destroy();
			} else {
				mem = null;
			}
		}
	}

	@Override
	public Console console() { return Hardware.console; }

	/**
	 * Memory this data owns together with the number of elements it was allocated with.
	 *
	 * @param memory the allocated memory
	 * @param length the number of elements it was allocated with
	 */
	private record Allocation(Memory memory, int length) { }
}
