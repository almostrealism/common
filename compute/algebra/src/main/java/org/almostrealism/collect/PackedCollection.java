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

package org.almostrealism.collect;

import io.almostrealism.code.MemoryProvider;
import io.almostrealism.code.Precision;
import io.almostrealism.collect.Collection;
import io.almostrealism.collect.RepeatTraversalOrdering;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.util.NumberFormats;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.MemoryDataFeatures;
import org.almostrealism.hardware.mem.ByteBufferTransfer;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.DirectMemory;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.hardware.mem.MemoryDataAdapter;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.io.CallOrigin;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.nio.ByteBuffer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A hardware-accelerated multi-dimensional array backed by contiguous memory.
 *
 * <p>
 * {@link PackedCollection} is the fundamental data container in the Almost Realism framework,
 * providing efficient storage and access for multi-dimensional numerical data. It combines:
 * <ul>
 *   <li><b>Memory efficiency:</b> Contiguous packed memory layout for cache-friendly access</li>
 *   <li><b>Hardware acceleration:</b> Direct GPU/CPU memory backing via {@link MemoryData}</li>
 *   <li><b>Multi-dimensional support:</b> Arbitrary rank tensors with {@link TraversalPolicy}</li>
 *   <li><b>Flexible traversal:</b> Custom access patterns via {@link TraversalOrdering}</li>
 *   <li><b>Type safety:</b> Generic type parameter for specialized memory data types</li>
 * </ul>
 *
 * <h2>Memory Layout</h2>
 * <p>
 * Data is stored in row-major order (C-style) in a contiguous memory block. For a 3x4 matrix:
 * </p>
 * <pre>
 * Logical:      Memory:
 * [0  1  2  3]  [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11]
 * [4  5  6  7]
 * [8  9 10 11]
 * </pre>
 *
 * <h2>Construction Patterns</h2>
 * <pre>{@code
 * // 1. Simple shape construction
 * PackedCollection tensor = new PackedCollection(3, 4, 5);  // 3x4x5 tensor
 *
 * // 2. With traversal policy
 * TraversalPolicy shape = new TraversalPolicy(10, 20);
 * PackedCollection matrix = new PackedCollection(shape);
 *
 * // 3. Copy constructor
 * PackedCollection copy = new PackedCollection(original);
 *
 * // 4. With existing memory delegate
 * MemoryData memory = ...;
 * PackedCollection view = new PackedCollection(shape, 0, memory, 0);
 * }</pre>
 *
 * <h2>Access Patterns</h2>
 * <pre>{@code
 * PackedCollection data = new PackedCollection(10, 5);
 *
 * // Indexed access
 * data.setMem(0, 1.5);
 * double value = data.toDouble(0);
 *
 * // Array access
 * data.set(0, new double[]{1.0, 2.0, 3.0, 4.0, 5.0});
 * double[] row = data.get(0).toArray();
 *
 * // Streaming
 * double sum = data.doubleStream().sum();
 * data.forEach(row -> System.out.println(row));
 * }</pre>
 *
 * <h2>Initialization Methods</h2>
 * <pre>{@code
 * PackedCollection data = new PackedCollection(100);
 *
 * data.fill(0.0);                      // Fill with constant
 * data.randFill();                     // Fill with uniform random [0,1)
 * data.randnFill();                    // Fill with normal distribution
 * data.identityFill();                 // Fill as identity matrix (2D only)
 * data.replace(x -> x * 2.0);          // Transform in-place
 * }</pre>
 *
 * <h2>Shape and Traversal</h2>
 * <p>
 * The {@link TraversalPolicy} defines the logical shape and how elements are accessed:
 * </p>
 * <pre>{@code
 * PackedCollection data = new PackedCollection(3, 4);
 * TraversalPolicy shape = data.getShape();
 *
 * shape.getDimensions();     // 2
 * shape.length(0);           // 3
 * shape.length(1);           // 4
 * shape.getTotalSize();      // 12
 * shape.getTraversalAxis();  // 0 (traverse rows)
 * }</pre>
 *
 * <h2>Memory Delegation</h2>
 * <p>
 * {@link PackedCollection} can wrap existing {@link MemoryData} without copying:
 * </p>
 * <pre>{@code
 * // Create a view into existing memory
 * MemoryData largeBuffer = ...;
 * PackedCollection subset = new PackedCollection(
 *     shape(10, 10),
 *     0,              // traversal axis
 *     largeBuffer,
 *     100             // offset into buffer
 * );
 *
 * // Changes to subset modify largeBuffer
 * subset.setMem(0, 5.0);
 * }</pre>
 *
 * <h2>I/O Operations</h2>
 * <pre>{@code
 * PackedCollection data = ...;
 *
 * // Save to file
 * data.save(new File("tensor.dat"));
 *
 * // Load the saved collections back from the file
 * for (PackedCollection loaded : PackedCollection.loadCollections(new File("tensor.dat"))) {
 *     // ... use loaded ...
 * }
 *
 * // Print for debugging
 * data.print();  // Pretty-printed to console
 * }</pre>
 *
 * <h2>Thread Safety</h2>
 * <p>
 * {@link PackedCollection} is <b>not thread-safe</b>. External synchronization is required
 * for concurrent access. For parallel operations, use the computation framework which handles
 * synchronization internally.
 * </p>
 *
 * @author  Michael Murray
 * @see TraversalPolicy
 * @see MemoryData
 * @see CollectionProducer
 * @see CollectionFeatures
 */
public class PackedCollection extends MemoryDataAdapter
		implements MemoryBank<PackedCollection>, Collection<PackedCollection, PackedCollection>, CollectionFeatures, MemoryDataFeatures, ConsoleFeatures, Cloneable {
	/**
	 * Whether a report of filling with zeros carries the stack it came from.
	 *
	 * <p>Off by default: the stack is only wanted while these are being hunted,
	 * and a trace per report would drown a log that is being read for anything
	 * else. Enabled with {@code AR_FILL_ORIGIN}, which is how a build that is
	 * hunting them turns it on without any code changing.</p>
	 */
	public static boolean enableFillOrigin =
			SystemUtils.isEnabled("AR_FILL_ORIGIN").orElse(false);

	/** How many calls a report names when asked where it came from. */
	private static final int ORIGIN_FRAMES = 12;

	/**
	 * The largest magnitude of integer that the double-backed storage represents exactly:
	 * {@code 2^53}. Every integer in {@code [-2^53, 2^53]} has an exact {@code double}
	 * representation; beyond it the gap between representable doubles exceeds one, so a
	 * {@code long} outside this range would be silently rounded when stored. The
	 * {@code long}-accepting ingest overloads reject such values rather than corrupt them.
	 */
	private static final long MAX_EXACT_INTEGER = 1L << 53;

	/**
	 * The largest ratio of covering backing-memory span to requested element count for which
	 * {@link #doubleStream(int, int)} still reads an irregular shape with a single bulk transfer.
	 * Beyond this ratio the span is so much wider than the window that one bulk read would allocate
	 * and transfer far more than requested (for a sparse permutation it can approach the whole
	 * backing buffer), so the stream falls back to element-by-element reads instead.
	 */
	private static final int BULK_STREAM_SPAN_LIMIT = 4;

	/** Shared hardware-accelerated evaluable for zeroing a single element, used by {@link #clear()}. */
	private static final Evaluable<PackedCollection> clear;

	static {
		clear = CollectionFeatures.getInstance().zeros(new TraversalPolicy(false, false, 1)).get();
	}

	/** The shape, traversal axis and layout of this collection; see {@link #setDelegate(MemoryData, int, TraversalOrdering)}. */
	private TraversalPolicy shape;

	/**
	 * The number of elements of backing memory, computed when the layout is set so that
	 * bounds checks on every write do not ask the ordering again (which may read its index
	 * collections back to the host); see {@link TraversalPolicy#getPhysicalLength()}.
	 */
	private long physicalLength;

	/** Optional factory function for creating sub-collection delegates at a given offset. */
	private Function<DelegateSpec, PackedCollection> supply;

	/**
	 * Creates a new collection with the given dimension lengths.
	 *
	 * @param shape the dimension lengths defining the collection shape
	 */
	public PackedCollection(int... shape) {
		this(new TraversalPolicy(shape));
	}

	/**
	 * Creates a new collection with the given traversal policy.
	 *
	 * @param shape the traversal policy defining shape and traversal axis
	 */
	public PackedCollection(TraversalPolicy shape) {
		this(shape, shape.getTraversalAxis(), null, 0);
	}

	/**
	 * Creates a deep copy of the given collection, copying all data via hardware-accelerated memory copy.
	 *
	 * <p>The copy has the shape, and so the layout, of {@code src}, and receives the
	 * {@link #getDelegatedLength() backing memory} that layout reads, which for an ordered
	 * collection or a view of one is not the same as its number of logical elements. That memory
	 * is copied by an {@link org.almostrealism.hardware.computations.Assignment} between
	 * {@link #delegate(int, int) flat views} of the two backing memories, which the compute
	 * context that manages this collection performs as a plain memory copy.</p>
	 *
	 * @param src the source collection to copy
	 */
	public PackedCollection(PackedCollection src) {
		this(src.getShape(), src.getShape().getTraversalAxis(), src.supply);
		int length = src.getDelegatedLength();
		copy("PackedCollection constructor", p(src.delegate(0, length)),
				p(delegate(0, length)), length).get().run();
	}

	/**
	 * Creates a new collection with the given shape and explicit traversal axis.
	 *
	 * @param shape the traversal policy defining collection shape
	 * @param traversalAxis the axis along which elements are traversed
	 */
	public PackedCollection(TraversalPolicy shape, int traversalAxis) {
		this(shape, traversalAxis, null);
	}

	/**
	 * Creates a new collection with the given shape, traversal axis, and supply function.
	 *
	 * @param shape the traversal policy defining collection shape
	 * @param traversalAxis the axis along which elements are traversed
	 * @param supply optional factory function for creating sub-collection delegates
	 */
	public PackedCollection(TraversalPolicy shape, int traversalAxis, Function<DelegateSpec, PackedCollection> supply) {
		this(shape, traversalAxis, supply, null, 0);
	}

	/**
	 * Creates a new collection with explicit shape, traversal axis, supply function, and delegate.
	 *
	 * @param shape the traversal policy defining collection shape
	 * @param traversalAxis the axis along which elements are traversed
	 * @param supply optional factory function for creating sub-collection delegates
	 * @param delegate the backing memory data delegate, or null for owned memory
	 * @param delegateOffset the element offset within the delegate
	 */
	public PackedCollection(TraversalPolicy shape, int traversalAxis, Function<DelegateSpec, PackedCollection> supply, MemoryData delegate, int delegateOffset) {
		this(shape, traversalAxis, delegate, delegateOffset);
		this.supply = supply;
	}

	/**
	 * Creates a new collection backed by the given delegate at the specified offset.
	 *
	 * @param shape the traversal policy defining collection shape
	 * @param traversalAxis the axis along which elements are traversed
	 * @param delegate the backing memory data delegate, or null for owned memory
	 * @param delegateOffset the element offset within the delegate
	 */
	public PackedCollection(TraversalPolicy shape, int traversalAxis, MemoryData delegate, int delegateOffset) {
		this(shape, traversalAxis, delegate, delegateOffset, null);
	}

	/**
	 * Creates a new collection with explicit shape, traversal axis, delegate, and traversal ordering.
	 *
	 * <p>The {@link #getShape() shape} of the collection is its layout. When the delegate has a
	 * {@link MemoryData#getMemOrdering() memory ordering}, this collection is a view of its
	 * logical elements from {@code delegateOffset} on: the shape carries the
	 * {@link MemoryData#getViewOrdering(TraversalOrdering, int, long) view ordering} the delegate
	 * gives it, and the delegate's memory is read from where the delegate reads it. Otherwise
	 * {@code delegateOffset} counts elements of the delegate's memory.</p>
	 *
	 * @param shape the traversal policy defining collection shape
	 * @param traversalAxis the axis along which elements are traversed
	 * @param delegate the backing memory data delegate, or null for owned memory
	 * @param delegateOffset the element offset within the delegate
	 * @param order optional traversal ordering to apply; null for default ordering
	 * @throws IllegalArgumentException if the shape has a total size of zero, or if the delegate
	 *                                  is ordered and this collection reaches beyond its elements
	 */
	public PackedCollection(TraversalPolicy shape, int traversalAxis, MemoryData delegate, int delegateOffset, TraversalOrdering order) {
		if (shape.getTotalSizeLong() == 0) {
			throw new IllegalArgumentException("Collection must have a non-zero size");
		}

		TraversalPolicy own = shape.traverse(order).traverse(traversalAxis);
		boolean inherits = delegate != null && delegate.getMemOrdering() != null;
		this.shape = inherits ? own.withOrder(delegate.getViewOrdering(own.getOrder(),
				delegateOffset, own.getTotalInputSizeLong())) : own;
		this.physicalLength = this.shape.getPhysicalLength();
		warnIfIdenticalTo(delegate);
		super.setDelegate(delegate, inherits ? 0 : delegateOffset, getMemOrdering());
		init();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Only the backing memory is bounded by {@code int}: the logical shape of a collection
	 * whose ordering addresses fewer elements, such as a sparse matrix, may be larger.</p>
	 */
	@Override
	protected void init() {
		if (physicalLength > Integer.MAX_VALUE) {
			throw new UnsupportedOperationException(String.valueOf(physicalLength));
		}

		super.init();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>This is the {@link TraversalPolicy#getPhysicalLength() length of the backing memory}
	 * of its shape, which is what is allocated for a collection that has no delegate.</p>
	 */
	@Override
	public int getDelegatedLength() {
		return Math.toIntExact(physicalLength);
	}

	/**
	 * Returns the member of this collection at the given index.
	 *
	 * <p>This is how membership is expressed. Computing the same view by hand —
	 * {@code range(shape(size), index * size)} — restates what this method already does,
	 * and leaves the next reader verifying arithmetic to work out that a member is what
	 * was meant. Prefer this, and do not wrap either form in a named accessor.</p>
	 *
	 * <p>The member is taken along the shape's traversal axis, so what counts as a member
	 * depends on how this collection is traversed. A {@code [rows, columns]} collection
	 * traverses axis 0 by default, where the single member is the whole collection; to
	 * address its rows, traverse axis 1 first:</p>
	 *
	 * <pre>{@code collection.traverse(1).get(row)}</pre>
	 *
	 * <p>Indexing without that gives an offset past the end of the data and fails with
	 * "Delegate offset is out of bounds" rather than silently returning the wrong view.
	 * Where the collection is flat, reshape before traversing.</p>
	 *
	 * @param index the zero-based index of the desired member
	 * @return a view of this collection covering that member
	 * @see #range(TraversalPolicy, int)
	 */
	@Override
	public PackedCollection get(int index) {
		if (shape.getTraversalAxis() == 1 && supply != null) {
			return supply.apply(new DelegateSpec(this, shape.size(1) * index));
		} else {
			return new PackedCollection(
					shape.subset(shape.getTraversalAxis()).withOrder(null), shape.getTraversalAxis(),
					null, this, shape.getSize() * index);
		}
	}

	/**
	 * Returns the sub-collection at the given index with an explicit member shape.
	 *
	 * @param index the zero-based index of the desired member
	 * @param memberShape the shape used to define the range of the returned sub-collection
	 * @return a view of this collection covering the member at the given index
	 */
	public PackedCollection get(int index, TraversalPolicy memberShape) {
		return range(memberShape, index * memberShape.getTotalSize());
	}

	@Override
	public void set(int index, PackedCollection value) {
		set(index, value.toArray(0, value.getMemLength()));
	}

	/**
	 * Writes the given double values into this collection at the specified element index.
	 *
	 * @param index the zero-based element index (multiplied by the atomic memory length to get the byte offset)
	 * @param values the values to write
	 * @throws IllegalArgumentException if the values would exceed the collection bounds
	 */
	public void set(int index, double... values) {
		if (index * getAtomicMemLength() + values.length > getMemLength()) {
			throw new IllegalArgumentException("Range exceeds collection size");
		}

		range(new TraversalPolicy(values.length), index * getAtomicMemLength()).setMem(values);
	}

	@Override
	public long getCountLong() {
		return shape.getCountLong();
	}

	@Override
	public int getMemLength() {
		return shape.getTotalInputSize();
	}

	@Override
	public int getAtomicMemLength() {
		return shape.getInputSize();
	}

	@Override
	public TraversalPolicy getShape() { return shape; }

	/** {@inheritDoc} The layout of a collection is the ordering of its {@link #getShape() shape}. */
	@Override
	public TraversalOrdering getMemOrdering() {
		return getShape().getOrder();
	}

	/** {@inheritDoc} A shape that repeats or permutes its elements is not regular. */
	@Override
	public boolean isRegularLayout() {
		return getShape().isRegular();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>As for any {@link MemoryDataAdapter}, {@code offset} counts elements of the memory of
	 * {@code m}, and a non-null {@code order} is the whole layout over that memory, which the
	 * {@link #getShape() shape} is given (as for an {@link #extract(IntFunction) extracted} entry
	 * of an ordered collection). A null {@code order} keeps the layout, so it is refused for
	 * ordered memory.</p>
	 *
	 * @throws IllegalArgumentException if {@code order} is null and this collection is or would
	 *                                  become a view of data with a memory ordering
	 */
	@Override
	public void setDelegate(MemoryData m, int offset, TraversalOrdering order) {
		if (order == null && m != null && (m.getMemOrdering() != null ||
				(getDelegate() != null && getDelegate().getMemOrdering() != null))) {
			throw new IllegalArgumentException("The layout of a view of ordered memory is fixed when it is created");
		}

		warnIfIdenticalTo(m);
		super.setDelegate(m, offset, order == null ? getMemOrdering() : order);
	}

	/** {@inheritDoc} The layout of a collection is the ordering of its {@link #getShape() shape}. */
	@Override
	protected void setLayout(TraversalOrdering order) {
		shape = shape.withOrder(order);
		physicalLength = shape.getPhysicalLength();
	}

	/**
	 * Warns when this collection, which is not a subclass, is about to become a view of a
	 * collection with the same shape, which is almost always a mistake.
	 *
	 * @param m the prospective delegate
	 */
	private void warnIfIdenticalTo(MemoryData m) {
		// Subclasses often have a valid reason for doing this
		if (getClass() == PackedCollection.class && m instanceof PackedCollection
				&& ((PackedCollection) m).getShape().equals(getShape())) {
			warn("Creating a collection identical to the delegate");
		}
	}

	/**
	 * Returns a {@link DoubleStream} over all elements of this collection.
	 *
	 * @return a stream of all double values in this collection
	 */
	@Override
	public DoubleStream doubleStream() {
		return doubleStream(0, getShape().getTotalSize());
	}

	/**
	 * Returns whether the given collection has the same shape and the same values as this one,
	 * in logical order. Values are compared as {@link Arrays#equals(double[], double[])} does.
	 *
	 * @param other the collection to compare with; may be null
	 * @return true if {@code other} has an equal shape and equal values
	 */
	public boolean contentEquals(PackedCollection other) {
		if (other == this) return true;
		if (other == null || !getShape().equals(other.getShape())) return false;
		return Arrays.equals(doubleStream().toArray(), other.doubleStream().toArray());
	}

	/**
	 * Returns a {@link DoubleStream} over a range of elements in this collection.
	 * Elements are streamed in the logical order of this collection's shape. A regular shape is a
	 * single direct read. An irregular shape (permuted, or otherwise mapped through its
	 * {@link TraversalPolicy}) is read with a single transfer of the span of backing memory the
	 * requested elements occupy, with each element then picked out of that span on the host &mdash;
	 * unless that span is more than {@link #BULK_STREAM_SPAN_LIMIT} times wider than the requested
	 * range (as it can be for a short logical range over a sparse permutation, where the mapped
	 * endpoints may lie near opposite ends of the backing buffer), in which case the bulk read would
	 * allocate and transfer far more than requested and the stream falls back to element-by-element
	 * reads. A collection whose memory carries a {@link TraversalOrdering} is always read element by
	 * element.
	 *
	 * @param offset the starting element index
	 * @param length the number of elements to stream
	 * @return a stream of double values in the specified range
	 */
	@Override
	public DoubleStream doubleStream(int offset, int length) {
		if (getMemOrdering() != null) {
			return IntStream.range(offset, offset + length).mapToDouble(this::toDouble);
		} else if (getShape().isRegular()) {
			return DoubleStream.of(toArray(offset, length));
		} else if (length == 0) {
			return DoubleStream.empty();
		}

		// Scan the covering span without retaining one index per logical element. A negative input
		// index lies outside the backing memory and reads as 0.0, as toDouble does.
		int lowest = Integer.MAX_VALUE;
		int highest = -1;
		for (int i = offset; i < offset + length; i++) {
			int index = getShape().inputIndex(i);
			if (index >= 0 && index < lowest) lowest = index;
			if (index + 1 > highest) highest = index + 1;
		}
		int start = lowest == Integer.MAX_VALUE ? 0 : lowest;
		int end = highest;
		long span = (long) end - start;
		if (span > (long) BULK_STREAM_SPAN_LIMIT * length) {
			// The covering span is far wider than the window, so read each element directly instead.
			return IntStream.range(offset, offset + length).mapToDouble(this::toDouble);
		}

		double[] window = span > 0 ? toArray(start, (int) span) : new double[0];
		return IntStream.range(offset, offset + length).map(getShape()::inputIndex)
				.mapToDouble(i -> i < 0 ? 0.0 : window[i - start]);
	}

	/**
	 * Returns the single double value held by this collection.
	 *
	 * @return the scalar double value
	 * @throws UnsupportedOperationException if this collection holds more than one element
	 */
	public double toDouble() {
		if (getShape().getTotalSizeLong() != 1) {
			throw new UnsupportedOperationException();
		}

		return toDouble(0);
	}

	@Override
	public double toDouble(int index) {
		if (getShape().isRegular()) return super.toDouble(index);
		return super.toDouble(getShape().inputIndex(index));
	}

	/**
	 * Returns a stream of sub-collections by iterating over the traversal count.
	 *
	 * @return a stream of sub-collections, one per traversal element
	 */
	public Stream<PackedCollection> stream() {
		return IntStream.range(0, getCount()).mapToObj(this::get);
	}

	/**
	 * Returns a stream of string representations of each row of this collection.
	 * Each string covers one atomic slice of width equal to {@link TraversalPolicy#getSize()}.
	 *
	 * @return a stream of string representations of each row
	 */
	public Stream<String> stringStream() {
		int colWidth = getShape().getSize();
		return IntStream.range(0, getCount()).mapToObj(r -> toArrayString(r * colWidth, colWidth));
	}

	/**
	 * Prints each row of this collection using the provided output consumer.
	 *
	 * @param out the consumer to receive each row string
	 */
	public void print(Consumer<String> out) {
		stringStream().forEach(out);
	}

	/**
	 * Prints each row of this collection to standard output.
	 */
	public void print() {
		print(this::log);
	}

	/**
	 * Fills all elements of this collection by cycling through the given values.
	 *
	 * <p>Filling with zeros is {@link #clear()} written the slow way: this method
	 * materializes the whole content on the host and writes it across, where
	 * {@code clear} runs a kernel. Zeros are therefore reported rather than
	 * silently accepted — but only where the difference is worth anything. A
	 * handful of values written from the host is not a kernel's worth of work,
	 * so reporting it says nothing a reader can act on and buries the reports
	 * that do.</p>
	 *
	 * <p>The threshold is set above the small fixed-size types this project
	 * builds on — {@link org.almostrealism.algebra.Pair} at two values and
	 * {@link org.almostrealism.algebra.Vector} at three. Those are zeroed in
	 * the ordinary course of things, and often not by anyone who chose to:
	 * arithmetic on a Vector writes its result back through here, so a
	 * multiply that happens to come out zero reports a call site that is not
	 * doing anything wrong and could only be silenced by rewriting the
	 * arithmetic. Anything larger is a tensor, where zeroing is a kernel's
	 * worth of work and the report is worth making.</p>
	 *
	 * <p>The elements filled are those of the backing memory, so a collection that defines its own
	 * ordering, over memory it owns or over plain memory it views (a compact or sparse collection,
	 * whose logical size may exceed what can be iterated), is filled entry by entry, in the order
	 * the ordering stores them, through the regular collection of
	 * its {@link #getLayoutMemory() memory}. A view of data that has a memory ordering fills only
	 * its own logical elements that are stored, element {@code i} with {@code value[i]} (cycling),
	 * and leaves the rest of the data it views untouched.</p>
	 *
	 * @param value the values to cycle through; repeated if shorter than the collection
	 * @return this collection
	 * @see #enableFillOrigin
	 */
	public PackedCollection fill(double... value) {
		int length = getDelegatedLength();
		if (length > 3 && DoubleStream.of(value).allMatch(v -> v == 0.0)) {
			reportFillWithZeros();
		}

		if (getDelegate() != null && getDelegate().getMemOrdering() != null) {
			setStoredMem(i -> value[i % value.length]);
			return this;
		}

		double[] data = IntStream.range(0, length).mapToDouble(i -> value[i % value.length]).toArray();
		PackedCollection memory = getMemOrdering() == null ? this :
				new PackedCollection(new TraversalPolicy(length), 0, getLayoutMemory(), 0);
		memory.setMem(data);
		return this;
	}

	/**
	 * Fills this collection with {@code int} values, cycling through them if there are fewer than
	 * the collection holds.
	 *
	 * <p>This overload exists for genuine integer data — tokenizer output above all — entering the
	 * system. Unlike {@link #fill(double...)}, an integer source carries no computed
	 * floating-point value and so cannot launder host-side math onto the device, which is why it is
	 * outside the host-ingest policy's scalar allowance on the double-accepting surfaces. (The
	 * lexical policy detector inspects argument <em>syntax</em>, not type, so an array argument to
	 * this method may still be reported; that is a limitation of the detector, not of this
	 * surface.)</p>
	 *
	 * @param value the {@code int} values to cycle through; repeated if shorter than the collection
	 * @return this collection
	 */
	public PackedCollection fill(int... value) {
		return fill(doubles(value));
	}

	/**
	 * Fills this collection with {@code long} values, cycling through them if there are fewer than
	 * the collection holds.
	 *
	 * <p>Like {@link #fill(int...)}, this overload is for genuine integer data entering the system
	 * and is outside the host-ingest policy's scalar allowance for the same reason.</p>
	 *
	 * <p><b>Precision.</b> The storage is {@code double}-backed, representing integers exactly only
	 * within {@code [-2^53, 2^53]}. A {@code long} beyond that range is rejected with an
	 * {@link IllegalArgumentException} rather than silently rounded; token ids and comparable
	 * integer data are far below the limit.</p>
	 *
	 * @param value the {@code long} values to cycle through; repeated if shorter than the collection
	 * @return this collection
	 * @throws IllegalArgumentException if any value's magnitude exceeds {@code 2^53}
	 */
	public PackedCollection fill(long... value) {
		return fill(doubles(value));
	}

	/**
	 * Reports a fill with zeros that a kernel should have done, saying where it
	 * came from when asked to.
	 *
	 * <p>The report alone names the collection and the cost, which is enough to
	 * know the call is worth replacing and not enough to find it. These reach
	 * the log in numbers, from call sites that have survived several passes of
	 * looking for them by hand, so the origin can be turned on and read
	 * directly.</p>
	 *
	 * <p>The origin is named in the message and not only in the stack, because
	 * repeated warnings are suppressed by message: without it, every call site
	 * filling a collection of the same size would report as the same warning
	 * and all but the first would be dropped — so turning the origin on would
	 * have shown one of them and hidden the rest, which is the opposite of
	 * what it is for.</p>
	 */
	private void reportFillWithZeros() {
		String message = "fill with zeros writes " + getMemLength()
				+ " values from the host; clear() does this with a kernel";

		if (!enableFillOrigin) {
			warn(message);
			return;
		}

		CallOrigin origin = new CallOrigin(PackedCollection.class, ORIGIN_FRAMES);
		warn(message + " (from " + origin.getOrigin() + ")" + origin.getCallers());
	}

	/**
	 * Replaces every element of this collection by applying the given operator to the existing value.
	 * With a memory ordering, the elements it leaves absent have no memory to write and stay absent;
	 * only the stored elements are replaced, each where it is read.
	 *
	 * @param f the operator that maps each existing value to a new value
	 * @return this collection
	 */
	public PackedCollection replace(DoubleUnaryOperator f) {
		double[] in = toArray(0, getMemLength());
		setStoredMem(i -> f.applyAsDouble(in[i]));
		return this;
	}

	/**
	 * Fills this collection as an identity-like tensor where all positions with equal
	 * indices along all dimensions receive 1.0 and all other positions receive 0.0.
	 *
	 * @return this collection
	 */
	public PackedCollection identityFill() {
		TraversalPolicy shape = getShape();
		double[] data = new double[getMemLength()];
		shape.stream()
				.filter(pos -> IntStream.of(pos).allMatch(p -> p == pos[0]))
				.forEach(pos -> data[shape.index(pos)] = 1.0);
		setStoredMem(i -> data[i]);
		return this;
	}

	/**
	 * Fills this collection with uniformly distributed random values in [0, 1).
	 *
	 * @return this collection
	 */
	public PackedCollection randFill() {
		rand(getShape()).get().into(this).evaluate();
		return this;
	}

	/**
	 * Fills this collection with uniformly distributed random values using the given source.
	 *
	 * @param source the random source to use for sampling
	 * @return this collection
	 */
	public PackedCollection randFill(Random source) {
		rand(getShape(), source).get().into(this).evaluate();
		return this;
	}

	/**
	 * Fills this collection with normally distributed random values (mean=0, std=1).
	 *
	 * @return this collection
	 */
	public PackedCollection randnFill() {
		randn(getShape()).get().into(this).evaluate();
		return this;
	}

	/**
	 * Fills this collection with normally distributed random values using the given source.
	 *
	 * @param source the random source to use for sampling
	 * @return this collection
	 */
	public PackedCollection randnFill(Random source) {
		randn(getShape(), source).get().into(this).evaluate();
		return this;
	}

	/**
	 * Applies the given consumer to each sub-collection obtained via {@link #stream()}.
	 *
	 * @param consumer the consumer to apply to each element
	 */
	public void forEach(Consumer<PackedCollection> consumer) {
		stream().forEach(consumer);
	}

	/**
	 * Returns the transpose of this 2D collection.
	 * Only valid for collections with exactly 2 dimensions.
	 *
	 * @return a new collection with rows and columns swapped
	 * @throws IllegalArgumentException if this collection does not have exactly 2 dimensions
	 */
	public PackedCollection transpose() {
		if (getShape().getDimensions() != 2) {
			throw new IllegalArgumentException();
		}

		PackedCollection result = new PackedCollection(
				getShape().length(1),
				getShape().length(0)).traverse(1);
		double[] data = toArray();
		result.setMem(IntStream.range(0, result.getShape().getTotalSize())
				.mapToObj(result.getShape()::position)
				.mapToInt(pos -> getShape().index(pos[1], pos[0]))
				.mapToDouble(i -> data[i])
				.toArray());
		return result;
	}

	/**
	 * Sets all elements of this collection to zero using a hardware-accelerated kernel.
	 */
	public void clear() {
		clear.into(this.traverseEach()).evaluate();
	}

	/**
	 * Returns a sub-collection view starting at position 0 with the given shape.
	 *
	 * <p>For one member of this collection, use {@link #get(int)} rather than this —
	 * see the note there on when a range is the wrong call.</p>
	 *
	 * @param shape the shape of the desired sub-collection
	 * @return a view backed by this collection
	 */
	public PackedCollection range(TraversalPolicy shape) {
		return range(shape, 0);
	}

	/**
	 * Returns a sub-collection view with the given shape starting at the specified element offset.
	 *
	 * <p><strong>This is not how you ask for a member.</strong> An offset of
	 * {@code index * size} against a shape of {@code size} is this collection's own
	 * membership, computed by hand; {@link #get(int)} already expresses it, and does so
	 * without the reader having to check the arithmetic. If {@code get} does not give
	 * the member because this collection is flat, the shape is what is wrong — reshape,
	 * then index. Never wrap either form in a named accessor: a private
	 * {@code columnAt(int)} or {@code rowOf(int)} introduces a second, class-local
	 * vocabulary for something the collection type already says.</p>
	 *
	 * <p>Use this method for regions that are genuinely not members: a prefix or suffix
	 * of one, a sliding window, or a placement offset that has nothing to do with member
	 * boundaries. The tell is the offset — a multiple of the member size is membership,
	 * anything else is a range.</p>
	 *
	 * @param shape the shape of the desired sub-collection
	 * @param start the element offset within this collection
	 * @return a view backed by this collection
	 * @throws IllegalArgumentException if the range exceeds the collection size
	 * @see #get(int)
	 */
	public PackedCollection range(TraversalPolicy shape, int start) {
		int required = shape.getOrder() == null ? shape.getTotalInputSize() :
				shape.getOrder().getLength().orElse(shape.getTotalInputSize());

		if (start + required > getShape().getTotalSize()) {
			throw new IllegalArgumentException("Range exceeds collection size");
		} else if (start == 0 && shape.equals(getShape())) {
			return this;
		}

		if (getDelegate() == null || getDelegateOffset() != 0 || getMemOrdering() != null) {
			return new PackedCollection(shape, shape.getTraversalAxis(), this, start);
		} else if (getDelegate() instanceof PackedCollection) {
			return ((PackedCollection) getDelegate()).range(shape, start + getDelegateOffset());
		} else {
			return new PackedCollection(shape, shape.getTraversalAxis(), getDelegate(), start);
		}
	}

	/**
	 * Creates a new PackedCollection with this collection's data repeated the specified number of times.
	 * 
	 * <p>This method creates a view of the current collection that appears to contain
	 * the same data repeated multiple times along a new leading dimension. The operation
	 * is memory-efficient as it doesn't actually duplicate the underlying data, but
	 * rather uses a {@link RepeatTraversalOrdering} to map indices appropriately.</p>
	 * 
	 * <h4>Shape Transformation:</h4>
	 * <ul>
	 * <li>Input shape: (d1, d2, ..., dn)</li>
	 * <li>Output shape: (count, d1, d2, ..., dn)</li>
	 * <li>Total size: count * original_size</li>
	 * </ul>
	 * 
	 * <h4>Usage Examples:</h4>
	 * <pre>{@code
	 * // Create a 2x3 collection
	 * PackedCollection original = new PackedCollection(shape(2, 3));
	 * integers(0, 6).into(original.traverseEach()).evaluate();  // [0, 1, 2, 3, 4, 5]
	 * 
	 * // Repeat it 4 times
	 * PackedCollection repeated = original.repeat(4);
	 * // Shape: (4, 2, 3)
	 * // Data appears as: [[0,1,2,3,4,5], [0,1,2,3,4,5], [0,1,2,3,4,5], [0,1,2,3,4,5]]
	 * 
	 * // Access repeated data
	 * double value = repeated.valueAt(2, 1, 0);  // Gets original.valueAt(1, 0)
	 * }</pre>
	 * 
	 * <h4>Performance Notes:</h4>
	 * <ul>
	 * <li>Memory efficient - no data duplication</li>
	 * <li>Fast creation - only creates a new view</li>
	 * <li>Access time depends on the underlying traversal ordering</li>
	 * </ul>
	 * 
	 * @param count the number of times to repeat this collection (must be positive)
	 * @return a new PackedCollection representing the repeated data
	 * 
	 * @see RepeatTraversalOrdering
	 * @see TraversalPolicy#prependDimension(int)
	 * @see #range(TraversalPolicy)
	 */
	public PackedCollection repeat(int count) {
		int len = getShape().getTotalSize();
		TraversalPolicy shape = getShape().prependDimension(count)
				.withOrder(new RepeatTraversalOrdering(len));
		return range(shape);
	}

	/**
	 * Returns a single-element view at the given element position.
	 *
	 * @param pos the element position within this collection
	 * @return a view covering exactly one element
	 */
	public PackedCollection value(int pos) {
		return range(new TraversalPolicy(1), pos);
	}

	/**
	 * Returns the double value at the given multi-dimensional position.
	 *
	 * @param pos the multi-dimensional position coordinates
	 * @return the scalar value at that position
	 */
	public double valueAt(int... pos) {
		return toDouble(getShape().extentShape().index(pos));
	}

	/**
	 * Sets the element at the given multi-dimensional position to the specified value.
	 *
	 * @param value the value to store
	 * @param pos the multi-dimensional position coordinates
	 */
	public void setValueAt(double value, int... pos) {
		setMem(getShape().index(pos), value);
	}

	/**
	 * Returns the squared Euclidean length of the elements in this collection.
	 *
	 * @return the sum of squares of all elements
	 * @deprecated No hardware-accelerated implementation; use Producer-based operations instead.
	 */
	// TODO  Accelerated version
	@Deprecated
	public double lengthSq() {
		double[] data = toArray(0, getMemLength());
		return IntStream.range(0, getMemLength())
				.mapToDouble(i -> data[i])
				.map(v -> v * v)
				.sum();
	}

	/**
	 * Returns the Euclidean length (L2 norm) of the elements in this collection.
	 *
	 * @return the square root of the sum of squares of all elements
	 * @deprecated No hardware-accelerated implementation; use Producer-based operations instead.
	 */
	// TODO  Accelerated version
	@Deprecated
	public double length() {
		return Math.sqrt(lengthSq());
	}

	/**
	 * Returns the index of the element with the largest value in this collection,
	 * as computed by {@link #argmax(double[])}.
	 *
	 * @return the zero-based index of the maximum element (the first one when the
	 *         maximum is tied), or -1 if the collection is empty
	 */
	public int argmax() {
		return argmax(doubleStream(0, getMemLength()).toArray());
	}

	@Override
	public PackedCollection traverse(int axis) {
		return reshape(getShape().traverse(axis));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The ordering of the new shape is composed with this collection's ordering, as for any
	 * view, unless it {@link TraversalPolicy#readsSameMembers reads the members} this
	 * collection's ordering reads (the same ordering, or the transpose of a sparse matrix). Such an
	 * ordering is a complete layout of this collection's memory rather than an ordering of its
	 * logical elements, so the result reads that memory through it directly: it is a view of
	 * this collection's delegate at the same offset when that delegate has no memory ordering,
	 * and otherwise of the {@link #getLayoutMemory() layout memory} of this collection.</p>
	 */
	@Override
	public PackedCollection reshape(TraversalPolicy shape) {
		if (shape.getTotalSizeLong() != getShape().getTotalInputSizeLong()) {
			throw new IllegalArgumentException("Shape size (" + shape.getTotalSizeLong() +
					") does not match collection size (" + getShape().getTotalInputSizeLong() + ")");
		} else if (getShape().equals(shape) && shape.getOrder() == getShape().getOrder()) {
			return this;
		}

		boolean physical = getShape().readsSameMembers(shape);
		boolean plainDelegate = getDelegate() != null && getDelegate().getMemOrdering() == null;
		MemoryData target = !physical ? this : plainDelegate ? getDelegate() : getLayoutMemory();
		int offset = physical && plainDelegate ? getDelegateOffset() : 0;
		int axis = shape.getTraversalAxis();

		if (axis == 1) {
			return new PackedCollection(shape, axis,
					delegateSpec ->
							new PackedCollection(shape.subset(1), 0,
									delegateSpec.getDelegate(), delegateSpec.getOffset()),
					target, offset);
		}

		// Other axes have no member supply yet; tracked as "provide a member supply for traversal axes other than 1"
		return new PackedCollection(shape, axis, target, offset);
	}

	/**
	 * Returns a stream of typed memory data views, each backed by a slice of this collection.
	 * Each element is created via the given factory function and assigned a delegate offset.
	 * A view is moved onto this collection after it is created. When this collection has a
	 * {@link #getMemOrdering() memory ordering}, the view is given the
	 * {@link #getViewOrdering(TraversalOrdering, int, long) ordering of its entry} over this
	 * collection's memory, so it reads the logical elements of that entry.
	 *
	 * @param <T> the type of memory data to extract into
	 * @param factory function that creates a new instance from the atomic element count
	 * @return a stream of typed views over atomic slices of this collection
	 */
	public <T extends MemoryData> Stream<T> extract(IntFunction<T> factory) {
		AtomicInteger idx = new AtomicInteger();

		return Stream.generate(() -> {
			T v = factory.apply(getAtomicMemLength() / getShape().size(getShape().getTraversalAxis() + 1));
			if (v.getMemLength() != getAtomicMemLength()) {
				throw new UnsupportedOperationException("Cannot extract entries of length " + getAtomicMemLength() +
														" into memory of length " + v.getMemLength());
			}
			// TODO  Reassigning the delegate after the MemoryData is constructed
			// TODO  results in memory being unnecessarily allocated and then left
			// TODO  unused. MemoryDataAdapter::init should be lazily invoked so
			// TODO  memory is not allocated until it is known to be needed
			int offset = idx.getAndIncrement() * getAtomicMemLength();
			if (getMemOrdering() == null) {
				v.setDelegate(this, offset);
			} else {
				v.setDelegate(this, 0, getViewOrdering(null, offset, getAtomicMemLength()));
			}

			return v;
		}).limit(getMemLength() / getAtomicMemLength());
	}

	/**
	 * Returns a flat view of {@code length} elements of the backing memory of this collection,
	 * starting {@code offset} elements into it. The view reads that memory in order, whatever
	 * {@link #getMemOrdering() ordering} this collection reads it through, so it is the view a
	 * copy of the memory itself assigns from and to.
	 *
	 * @param offset the starting element offset within the backing memory of this collection
	 * @param length the number of elements in the view
	 * @return a one-dimensional, regularly laid out view of the backing memory of this collection
	 */
	public PackedCollection delegate(int offset, int length) {
		return delegate(this, offset, length);
	}

	/**
	 * Returns a flat view of {@code length} elements of the backing memory of the given
	 * {@link MemoryData}, starting {@code offset} elements into it, read in order whatever
	 * {@link MemoryData#getMemOrdering() ordering} the data reads that memory through.
	 *
	 * @param data   the memory data whose backing memory is viewed
	 * @param offset the starting element offset within the backing memory of {@code data}
	 * @param length the number of elements in the view
	 * @return a one-dimensional, regularly laid out view of the backing memory of {@code data}
	 */
	public static PackedCollection delegate(MemoryData data, int offset, int length) {
		return new PackedCollection(new TraversalPolicy(length), 0, new Bytes(length, data, offset), 0);
	}

	/**
	 * Saves the contents of this collection to the given file in binary format.
	 *
	 * @param f the file to write to
	 * @throws IOException if an I/O error occurs
	 */
	public void save(File f) throws IOException {
		save(new FileOutputStream(f));
	}

	/**
	 * Serializes the shape and all double values of this collection to the given output stream.
	 *
	 * @param out the output stream to write to
	 * @throws IOException if an I/O error occurs
	 */
	public void save(OutputStream out) throws IOException {
		try (DataOutputStream dos = new DataOutputStream(out)) {
			getShape().store(dos);

			try {
				doubleStream().forEach(d -> {
					try {
						dos.writeDouble(d);
					} catch (IOException e) {
						throw new RuntimeException(e);
					}
				});
			} catch (RuntimeException e) {
				if (e.getCause() instanceof IOException) {
					throw (IOException) e.getCause();
				} else {
					throw e;
				}
			}

			dos.flush();
		}
	}

	@Override
	public void destroy() {
		if (getDelegate() != null && getDelegate().getMemLength() == getMemLength()) {
			// When attempting to destroy a collection which extends over the entire
			// space of its delegate, it is almost certainly expected that the delegate
			// will also be destroyed
			getDelegate().destroy();
			setDelegate(null, 0);
		}

		super.destroy();
	}

	@Override
	public String describe() {
		if (getShape().getTotalSize() == 1) {
			return NumberFormats.formatNumber(toDouble(0));
		} else {
			return getShape().toStringDetail();
		}
	}

	/**
	 * Returns a shallow clone of this collection with all data copied to new memory.
	 * What is copied is the backing memory, which the clone reads through the same
	 * ordering.
	 *
	 * @return a new collection with the same shape and values
	 */
	@Override
	public PackedCollection clone() {
		PackedCollection clone = new PackedCollection(getShape(), getShape().getTraversalAxis());
		clone.setFrom(0, this, 0, getDelegatedLength());
		return clone;
	}

	/**
	 * Creates a one-dimensional collection from the given list of double values.
	 *
	 * @param values the values to pack into the collection
	 * @return a new collection containing the given values
	 */
	public static PackedCollection of(List<Double> values) {
		return of(values.stream().mapToDouble(d -> d).toArray());
	}

	/**
	 * Creates a one-dimensional collection from the given array of double values.
	 *
	 * @param values the values to pack into the collection
	 * @return a new collection containing the given values
	 */
	public static PackedCollection of(double... values) {
		PackedCollection collection = factory().apply(values.length);
		collection.setMem(values);
		return collection;
	}

	/**
	 * Creates a one-dimensional collection from the given array of {@code int} values.
	 *
	 * <p>This overload exists for genuine integer data — above all tokenizer output, the
	 * {@code int[]} a tokenizer computes from text — entering the system. Unlike
	 * {@link #of(double...)}, an integer source carries no computed floating-point value and so
	 * cannot be used to launder host-side math onto the device: there is nothing in an
	 * {@code int} that a producer was supposed to have computed. That is why the host-ingest
	 * policy's scalar allowance, which caps the double-accepting surfaces, does not apply to it.
	 * (The lexical policy detector inspects argument <em>syntax</em>, not type, so an array
	 * argument to this method may still be reported; that is a known limitation of the detector,
	 * not a property of this surface.)</p>
	 *
	 * @param values the {@code int} values to pack into a collection
	 * @return a new {@link PackedCollection} containing the given values as doubles
	 */
	public static PackedCollection of(int... values) {
		return of(doubles(values));
	}

	/**
	 * Creates a one-dimensional collection from the given array of {@code long} values.
	 *
	 * <p>Like {@link #of(int...)}, this overload is for genuine integer data entering the system
	 * and is outside the host-ingest policy's scalar allowance for the same reason: an integer
	 * source cannot launder computed floating-point values onto the device.</p>
	 *
	 * <p><b>Precision.</b> The storage is {@code double}-backed, which represents integers exactly
	 * only within {@code [-2^53, 2^53]}. A {@code long} outside that range cannot be stored without
	 * silent rounding, so such a value is rejected with an {@link IllegalArgumentException} rather
	 * than quietly corrupted. Token ids and comparable integer data are far below the limit.</p>
	 *
	 * @param values the {@code long} values to pack into a collection
	 * @return a new {@link PackedCollection} containing the given values as doubles
	 * @throws IllegalArgumentException if any value's magnitude exceeds {@code 2^53}
	 */
	public static PackedCollection of(long... values) {
		return of(doubles(values));
	}

	/**
	 * Uploads the given integer positions, in one transfer, as the {@code (n, 2)} lane collection
	 * of a {@link SplitIndexTraversalOrdering} (see {@link SplitIndexTraversalOrdering#encode(int...)}).
	 * Unlike {@link #of(int...)}, positions above {@code 2^24} stay exact in FP32 memory.
	 *
	 * @param values the integer positions to store
	 * @return a new {@link PackedCollection} of shape {@code (values.length, 2)}
	 */
	public static PackedCollection ofSplitIndices(int... values) {
		return of(SplitIndexTraversalOrdering.encode(values))
				.reshape(new TraversalPolicy(values.length, SplitIndexTraversalOrdering.LANES));
	}

	/**
	 * Widens an {@code int[]} to a {@code double[]} for storage. Every {@code int} is within the
	 * exactly-representable range, so the conversion is lossless.
	 *
	 * @param values the integer values
	 * @return the values as doubles
	 */
	private static double[] doubles(int... values) {
		return IntStream.range(0, values.length).mapToDouble(i -> values[i]).toArray();
	}

	/**
	 * Widens a {@code long[]} to a {@code double[]} for storage, rejecting any value whose magnitude
	 * exceeds {@link #MAX_EXACT_INTEGER} because it could not be represented exactly.
	 *
	 * @param values the long values
	 * @return the values as doubles
	 * @throws IllegalArgumentException if any value's magnitude exceeds {@code 2^53}
	 */
	private static double[] doubles(long... values) {
		return IntStream.range(0, values.length).mapToDouble(i -> exactDouble(values[i])).toArray();
	}

	/**
	 * Converts a single {@code long} to a {@code double}, failing when the value cannot be
	 * represented exactly by the double-backed storage.
	 *
	 * @param value the long value
	 * @return the value as a double
	 * @throws IllegalArgumentException if {@code |value|} exceeds {@code 2^53}
	 */
	private static double exactDouble(long value) {
		if (value < -MAX_EXACT_INTEGER || value > MAX_EXACT_INTEGER) {
			throw new IllegalArgumentException("long value " + value
					+ " exceeds the 2^53 exact-integer limit of double-backed storage");
		}

		return value;
	}

	/**
	 * Returns a factory that allocates collections using the default heap or standard allocation.
	 *
	 * @return an {@link IntFunction} that creates collections of the given size
	 */
	public static IntFunction<PackedCollection> factory() {
		Heap heap = Heap.getDefault();
		return heap == null ? PackedCollection::new : factory(heap::allocate);
	}

	/**
	 * Returns a factory that allocates collections using the provided byte allocator.
	 *
	 * @param allocator the byte-level allocator used to obtain backing memory
	 * @return an {@link IntFunction} that creates delegate-backed collections
	 */
	public static IntFunction<PackedCollection> factory(IntFunction<Bytes> allocator) {
		return len -> {
			Bytes data = allocator.apply(len);
			return new PackedCollection(new TraversalPolicy(len), 0, data.getDelegate(), data.getDelegateOffset());
		};
	}

	/**
	 * Creates a view of the given memory data with the specified shape starting at the given element offset.
	 *
	 * @param data the backing memory data
	 * @param shape the desired traversal policy for the result
	 * @param start the element offset within the data
	 * @return a collection backed by the given memory data
	 * @throws IllegalArgumentException if the range exceeds the data length
	 */
	public static PackedCollection range(MemoryData data, TraversalPolicy shape, int start) {
		if (start + shape.getTotalSize() > data.getMemLength()) {
			throw new IllegalArgumentException("Range exceeds collection size");
		}

		return new PackedCollection(shape, shape.getTraversalAxis(), data, start);
	}

	/**
	 * Creates a collection of the given shape over a native staging allocation filled from one or
	 * more buffers of single-precision values, converting to the local hardware's precision on the
	 * way in. With a single source this is a straight copy of the source's values; with several,
	 * one value is drawn from each source in turn, as for a tensor stored as separate planes and
	 * consumed interleaved.
	 *
	 * <p>This is for values that entered the process from outside it in a format of their own — a
	 * foreign checkpoint, a capture callback — and arrived as bytes. It is not a route for values
	 * computed by Java code, which belong in a {@link io.almostrealism.relation.Producer}; nor for
	 * values this project itself serialized, which are protobuf collection data, read by
	 * {@code CollectionEncoder} through a mapping of the file rather than staged into an allocation
	 * of their own.</p>
	 *
	 * @param shape   the shape of the resulting collection
	 * @param sources one or more buffers holding the values, positioned at the first value
	 * @return a collection rooted over the staging allocation
	 * @throws IllegalArgumentException if no sources are given, or the shape's size is not
	 *                                   divisible by the source count
	 * @throws UnsupportedOperationException if the local hardware's native buffer provider
	 *                                        addresses values at {@link Precision#FP16}
	 *                                        (bfloat16), which {@link ByteBufferTransfer} cannot
	 *                                        convert into
	 */
	public static PackedCollection load(TraversalPolicy shape, ByteBuffer... sources) {
		if (sources.length == 0) {
			throw new IllegalArgumentException("At least one source is required");
		}

		int total = shape.getTotalSize();
		if (total % sources.length != 0) {
			throw new IllegalArgumentException("Shape size " + total +
					" is not divisible by the " + sources.length + " sources");
		}

		MemoryProvider<? extends RAM> provider =
				Hardware.getLocalHardware().getNativeBufferMemoryProvider();

		Precision destination = Precision.ofBytes(provider.getNumberSize());
		if (destination == Precision.FP16) {
			throw new UnsupportedOperationException("Cannot stage values into a provider " +
					"that addresses " + destination + " (bfloat16) precision");
		}

		RAM mem = provider.allocate(total);

		try {
			ByteBuffer staging = ((DirectMemory) mem).asByteBuffer();

			ByteBufferTransfer transfers[] = new ByteBufferTransfer[sources.length];
			for (int i = 0; i < sources.length; i++) {
				transfers[i] = new ByteBufferTransfer(sources[i], Precision.FP32, staging, destination);
			}

			if (transfers.length == 1) {
				transfers[0].copy(total);
			} else {
				for (int i = 0; i < total; i += transfers.length) {
					for (ByteBufferTransfer transfer : transfers) {
						transfer.copyNext();
					}
				}
			}
		} catch (RuntimeException e) {
			mem.getProvider().deallocate(total, mem);
			throw e;
		}

		return new PackedCollection(shape, shape.getTraversalAxis(), Bytes.of(mem, total), 0);
	}

	/**
	 * Reads one collection written by {@link #save(OutputStream)}: its shape, then its values,
	 * which {@link #read(InputStream)} reads in full before any reach the collection. A stream
	 * that ends part of the way through them fails without yielding a partly filled collection,
	 * and the collection allocated for it is released rather than left holding native memory.
	 *
	 * @param in the stream to read from, positioned at the start of a saved collection
	 * @return the collection read
	 * @throws java.io.EOFException if the stream ends before the collection does
	 * @throws IOException if the stream cannot be read
	 */
	public static PackedCollection load(DataInputStream in) throws IOException {
		PackedCollection collection = new PackedCollection(TraversalPolicy.load(in));

		try {
			collection.read(in);
		} catch (IOException | RuntimeException e) {
			collection.destroy();
			throw e;
		}

		return collection;
	}

	/**
	 * Loads all collections serialized in the given file. Collections are read
	 * lazily as the returned {@link Iterable} is traversed, and every iterator opens
	 * the file afresh; see {@link SerializedCollections}.
	 *
	 * @param src the file to load collections from
	 * @return an iterable of the deserialized collections
	 */
	public static SerializedCollections loadCollections(File src) {
		return new SerializedCollections(src);
	}

	/**
	 * Loads all collections serialized in the given input stream. The stream can be
	 * iterated once and is closed when the iteration ends; see {@link SerializedCollections}.
	 *
	 * @param in the input stream to read collections from
	 * @return an iterable of the deserialized collections
	 */
	public static SerializedCollections loadCollections(InputStream in) {
		return new SerializedCollections(in);
	}

	/**
	 * Creates a {@link DynamicCollectionProducer} that generates blank (zero-filled) collections
	 * with the specified dimensions. This is a convenience method for creating collections
	 * that are initialized to zero values.
	 * 
	 * @param dims The dimensions of the collection to create
	 * @return A DynamicCollectionProducer that generates zero-filled collections with the specified dimensions
	 * 
	 * @see #blank(TraversalPolicy)
	 */
	public static DynamicCollectionProducer blank(int... dims) {
		return blank(new TraversalPolicy(dims));
	}

	/**
	 * Creates a {@link DynamicCollectionProducer} that generates blank (zero-filled) collections
	 * with the specified shape. The producer will create new PackedCollections with the given
	 * shape and default (zero) values each time it is evaluated.
	 * 
	 * <p>This is useful for creating placeholder collections or initializing collections
	 * that will be populated by subsequent operations.</p>
	 * 
	 * @param shape The {@link TraversalPolicy} defining the shape of collections to create
	 * @return A DynamicCollectionProducer that generates zero-filled collections with the specified shape
	 * 
	 * @see DynamicCollectionProducer
	 */
	public static DynamicCollectionProducer blank(TraversalPolicy shape) {
		return new DynamicCollectionProducer(shape, args -> new PackedCollection(shape));
	}

	/**
	 * Returns a factory that creates memory banks of collections, each with the given atomic shape
	 * prepended by the bank length dimension.
	 *
	 * @param atomicShape the shape of each element in the bank
	 * @return a factory function mapping bank length to a memory bank
	 */
	public static IntFunction<MemoryBank<PackedCollection>> bank(TraversalPolicy atomicShape) {
		return len -> new PackedCollection(atomicShape.prependDimension(len));
	}

	/**
	 * Returns a factory that creates two-dimensional memory banks (tables) with the given atomic shape.
	 *
	 * @param atomicShape the shape of each element (innermost dimensions)
	 * @return a factory function mapping (width, count) to a two-dimensional memory bank
	 */
	public static BiFunction<Integer, Integer, MemoryBank<PackedCollection>> table(TraversalPolicy atomicShape) {
		return (width, count) -> new PackedCollection(atomicShape.prependDimension(width).prependDimension(count));
	}

	/**
	 * Returns a factory that creates two-dimensional memory banks with a custom delegate supply function.
	 *
	 * @param atomicShape the shape of each element (innermost dimensions)
	 * @param supply the function used to create sub-collection delegates given a {@link DelegateSpec} and width
	 * @return a factory function mapping (width, count) to a two-dimensional memory bank
	 */
	public static BiFunction<Integer, Integer, MemoryBank<PackedCollection>> table(TraversalPolicy atomicShape, BiFunction<DelegateSpec, Integer, PackedCollection> supply) {
		return (width, count) -> new PackedCollection(atomicShape.prependDimension(width).prependDimension(count), 1, delegateSpec -> supply.apply(delegateSpec, width));
	}
}
