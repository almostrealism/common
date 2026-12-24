/*
 * Copyright 2025 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.persist.assets;

import io.almostrealism.code.NumberSystem;
import io.almostrealism.code.Precision;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.protobuf.Collections;

import java.io.File;
import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * Utility class for encoding and decoding {@link PackedCollection} tensors to and from
 * the protobuf {@link Collections.CollectionData} wire format.
 *
 * <p>Encoding preserves the tensor's shape ({@link TraversalPolicy}) and numeric data at
 * either FP64 or FP32 precision. Decoding reconstructs a {@link PackedCollection} —
 * optionally writing into an existing destination buffer at a given offset.</p>
 *
 * @see PackedCollection
 */
public class CollectionEncoder {
	/** How a corrupt shape is reported when the caller has no name for the tensor it belongs to. */
	static final String UNNAMED = "Stored collection";

	/**
	 * Encodes a {@link PackedCollection} to protobuf format at FP64 (double) precision.
	 *
	 * @param c The collection to encode; must not be {@code null}
	 * @return A {@link Collections.CollectionData} message representing the collection
	 */
	public static Collections.CollectionData encode(PackedCollection c) {
		return encode(c, Precision.FP64);
	}

	/**
	 * Encodes a {@link PackedCollection} to protobuf format at the specified precision.
	 *
	 * <p>If {@code c} is {@code null}, the default (empty) instance of
	 * {@link Collections.CollectionData} is returned.</p>
	 *
	 * @param c         The collection to encode
	 * @param precision {@link Precision#FP64} stores doubles; {@link Precision#FP32} stores floats
	 * @return A {@link Collections.CollectionData} message, or the default instance if {@code c} is null
	 * @throws IllegalArgumentException if {@code precision} is not FP32 or FP64
	 */
	public static Collections.CollectionData encode(PackedCollection c, Precision precision) {
		if (precision == Precision.FP64) {
			return encode(c, NumberSystem.F64);
		} else if (precision == Precision.FP32) {
			return encode(c, NumberSystem.F32);
		}

		throw new IllegalArgumentException(precision + " has no collection data payload");
	}

	/**
	 * Encodes a {@link PackedCollection} to protobuf format as the given number system's payload.
	 *
	 * <p>If {@code c} is {@code null}, the default (empty) instance of
	 * {@link Collections.CollectionData} is returned. An integer system ({@link NumberSystem#I32}
	 * or {@link NumberSystem#I64}) requires every value to be a whole number in range for its
	 * width, failing rather than truncating a value that is not; a value is exact in the collection
	 * only to the limits the system documents (an {@code int64} to &plusmn;2<sup>53</sup>).</p>
	 *
	 * @param c        The collection to encode
	 * @param encoding The number system to store the values as; must have a protobuf payload
	 * @return A {@link Collections.CollectionData} message, or the default instance if {@code c} is null
	 * @throws IllegalArgumentException if {@code encoding} has no protobuf payload, or an integer
	 *         system is asked to store a value that is not a whole number in range
	 */
	public static Collections.CollectionData encode(PackedCollection c, NumberSystem encoding) {
		if (c == null) return Collections.CollectionData.getDefaultInstance();

		Collections.CollectionData.Builder data = Collections.CollectionData.newBuilder();
		data.setTraversalPolicy(encode(c.getShape()));
		CollectionDataPayload.of(encoding).write(c, data);
		return data.build();
	}

	/**
	 * Encodes a {@link TraversalPolicy} shape to its protobuf representation.
	 *
	 * @param shape The traversal policy to encode
	 * @return A {@link Collections.TraversalPolicyData} message capturing dimensions and traversal axis
	 */
	public static Collections.TraversalPolicyData encode(TraversalPolicy shape) {
		Collections.TraversalPolicyData.Builder data = Collections.TraversalPolicyData.newBuilder();
		IntStream.range(0, shape.getDimensions()).forEach(i -> data.addDims(shape.length(i)));
		data.setTraversalAxis(shape.getTraversalAxis());
		return data.build();
	}

	/**
	 * Decodes a {@link Collections.CollectionData} message into a new {@link PackedCollection}.
	 *
	 * <p>Returns {@code null} if the encoded collection has zero total size — a shape with no
	 * dimensions (the collection was null when encoded) or one carrying a zero-length axis (such as
	 * an SA3 {@code [1, 0, 1]} bottleneck buffer). A {@link PackedCollection} cannot hold zero
	 * elements, so such a collection resolves to {@code null} rather than throwing.</p>
	 *
	 * @param data The protobuf message to decode
	 * @return A new {@link PackedCollection} with the encoded shape and values, or {@code null}
	 */
	public static PackedCollection decode(Collections.CollectionData data) {
		return decode(data, false);
	}

	/**
	 * Decodes a {@link Collections.CollectionData} message into a {@link PackedCollection},
	 * either deferred over the message itself or materialized into freshly
	 * allocated memory.
	 *
	 * <p>When {@code materialize} is {@code false}, the collection's root is a
	 * {@link org.almostrealism.hardware.mem.Bytes} over
	 * {@link CollectionDataMemoryProvider} memory: no host array is created and
	 * no device memory is allocated here — values are read from the message on
	 * demand, and the framework migrates the data to the compute device only
	 * when a kernel first requires it. Data that is only ever read on the host
	 * never reaches a device at all. Migration is one-way, so the returned
	 * collection must be treated as read-only until it has migrated.</p>
	 *
	 * <p>When {@code materialize} is {@code true}, a collection is allocated
	 * the normal way and the deferred collection is copied into it with
	 * {@link PackedCollection#setFrom}, producing ordinary writable storage.</p>
	 *
	 * <p>A collection with zero total size — a shape with no dimensions, or one carrying a
	 * zero-length axis — resolves to {@code null} in either mode. A {@link PackedCollection} cannot
	 * hold zero elements, so materializing one would throw; returning {@code null} lets a caller
	 * reading a library of tensors omit the single empty entry rather than losing the whole file.
	 * This mirrors the deferred reader ({@link CollectionDataReference#of}).</p>
	 *
	 * @param data The protobuf message to decode
	 * @param materialize whether to copy the values into freshly allocated memory
	 * @return A collection with the encoded shape,
	 *         or {@code null} if the encoded collection has zero total size
	 */
	public static PackedCollection decode(Collections.CollectionData data, boolean materialize) {
		return decode(UNNAMED, data, materialize);
	}

	/**
	 * Decodes the collection data of the named tensor, as
	 * {@link #decode(Collections.CollectionData, boolean)} does, naming the tensor if its stored
	 * shape is corrupt.
	 *
	 * @param tensor      the name of the tensor, used to report a corrupt shape
	 * @param data        the protobuf message to decode
	 * @param materialize whether to copy the values into freshly allocated memory
	 * @return a collection with the encoded shape,
	 *         or {@code null} if the encoded collection has zero total size
	 * @throws IllegalArgumentException if a dimension of the stored shape is negative
	 */
	public static PackedCollection decode(String tensor, Collections.CollectionData data,
										  boolean materialize) {
		TraversalPolicy shape = decode(tensor, data.getTraversalPolicy());
		if (shape.getTotalSizeLong() == 0) return null;

		CollectionDataMemory mem = (CollectionDataMemory)
				CollectionDataMemoryProvider.getInstance().allocate(data);
		return decode(shape, mem, materialize);
	}

	/**
	 * Decodes collection data that is still in a file, without parsing it.
	 *
	 * <p>The values are read from the file when something reads them. Until
	 * then they cost nothing: not a parsed message, not a host array, not a
	 * device allocation. This is what the deferred forms of {@code decode} were
	 * always for — a collection that has not been read yet — reached without
	 * first reading the thing it is deferring.</p>
	 *
	 * @param reference   where the values are, and what they are
	 * @param file        the file holding them
	 * @param materialize whether to copy the values into freshly allocated
	 *                    memory rather than reading them from the file
	 * @return a collection with the referenced shape
	 */
	public static PackedCollection decode(CollectionDataReference reference,
										  File file, boolean materialize) {
		CollectionDataMemory mem = (CollectionDataMemory)
				CollectionDataMemoryProvider.getInstance().allocate(reference, file);
		return decode(reference.getShape(), mem, materialize);
	}

	/**
	 * Builds a collection over the given memory, either reading through it or
	 * copying out of it.
	 *
	 * @param shape       shape of the collection
	 * @param mem         the memory holding its values
	 * @param materialize whether to copy the values into freshly allocated
	 *                    memory
	 * @return a collection with the given shape
	 */
	private static PackedCollection decode(TraversalPolicy shape,
										   CollectionDataMemory mem,
										   boolean materialize) {
		if (!materialize) {
			return new PackedCollection(shape, shape.getTraversalAxis(),
					Bytes.of(mem, mem.getLength()), 0);
		}

		PackedCollection result = new PackedCollection(shape);
		copyInto(result, shape, mem);
		return result;
	}

	/**
	 * Copies the values of message-backed memory into the given destination, which must already be
	 * the shape those values fill. The deferred collection built over the memory is read through
	 * once by {@link PackedCollection#setFrom} and then released.
	 *
	 * @param destination the collection to copy into, written from element 0
	 * @param shape       the shape of the values
	 * @param mem         the memory holding the values
	 */
	private static void copyInto(PackedCollection destination, TraversalPolicy shape,
								 CollectionDataMemory mem) {
		PackedCollection deferred = new PackedCollection(shape, shape.getTraversalAxis(),
				Bytes.of(mem, mem.getLength()), 0);
		destination.setFrom(0, deferred, 0, mem.getLength());
		deferred.getRootDelegate().destroy();
	}

	/**
	 * Decodes a {@link Collections.CollectionData} message into an existing destination collection.
	 *
	 * @param data        The protobuf message to decode
	 * @param destination The collection to write decoded values into, starting at offset 0
	 * @return A range view of {@code destination} shaped according to the encoded shape,
	 *         or {@code null} if the encoded collection has zero total size
	 */
	public static PackedCollection decode(Collections.CollectionData data,
											 PackedCollection destination) {
		return decode(data, destination, 0);
	}

	/**
	 * Decodes a {@link Collections.CollectionData} message into an existing destination collection at the given offset.
	 *
	 * <p>Returns {@code null} if the encoded collection has zero total size — a shape with no
	 * dimensions or one carrying a zero-length axis (such as an SA3 {@code [1, 0, 1]} bottleneck
	 * buffer). A zero-size range cannot be written, so such a collection resolves to {@code null}
	 * rather than reaching {@link PackedCollection#range} and throwing. This matches the guard on
	 * {@link #decode(Collections.CollectionData, boolean)} and the deferred reader
	 * ({@link CollectionDataReference#of}).</p>
	 *
	 * @param data              The protobuf message to decode
	 * @param destination       The collection to write decoded values into
	 * @param destinationOffset Element offset within {@code destination} at which writing begins
	 * @return A range view of {@code destination} shaped according to the encoded shape,
	 *         or {@code null} if the encoded collection has zero total size
	 */
	public static PackedCollection decode(Collections.CollectionData data,
											 PackedCollection destination,
											 int destinationOffset) {
		TraversalPolicy shape = decode(data.getTraversalPolicy());
		if (shape.getTotalSizeLong() == 0) return null;

		CollectionDataMemory mem = (CollectionDataMemory)
				CollectionDataMemoryProvider.getInstance().allocate(data);
		PackedCollection decoded = destination.range(shape, destinationOffset);
		copyInto(decoded, shape, mem);
		return decoded;
	}

	/**
	 * Decodes a {@link Collections.TraversalPolicyData} message back into a {@link TraversalPolicy}.
	 * A shape carrying a negative dimension is rejected as {@link #decode(String,
	 * Collections.TraversalPolicyData)} describes, the tensor being described only as stored.
	 *
	 * @param data The protobuf shape message
	 * @return The reconstructed {@link TraversalPolicy}
	 * @throws IllegalArgumentException if a dimension of the stored shape is negative
	 */
	public static TraversalPolicy decode(Collections.TraversalPolicyData data) {
		return decode(UNNAMED, data);
	}

	/**
	 * Decodes the stored shape of the named tensor back into a {@link TraversalPolicy}.
	 *
	 * <p>No valid encoding has a negative dimension, so one is corrupt data and is rejected here,
	 * before any shape is constructed, with a message naming the tensor and the axis. This
	 * matters beyond the message: a negative dimension beside a zero-length axis gives a total
	 * size of zero, which a valid shape uses for an empty collection, so it would otherwise be
	 * read as an empty tensor rather than reported.</p>
	 *
	 * @param tensor the name of the tensor the shape belongs to, used to report a corrupt shape
	 * @param data   the protobuf shape message
	 * @return the reconstructed {@link TraversalPolicy}
	 * @throws IllegalArgumentException if a dimension of the stored shape is negative
	 */
	public static TraversalPolicy decode(String tensor, Collections.TraversalPolicyData data) {
		int[] dims = data.getDimsList().stream().mapToInt(i -> i).toArray();

		for (int axis = 0; axis < dims.length; axis++) {
			if (dims[axis] < 0) {
				throw new IllegalArgumentException(tensor + " has a negative length " + dims[axis]
						+ " at axis " + axis + " of its stored shape " + Arrays.toString(dims));
			}
		}

		return new TraversalPolicy(true, dims).traverse(data.getTraversalAxis());
	}
}
