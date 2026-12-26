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

package org.almostrealism.persist.assets;

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A tensor stored in one of the block-quantised {@link GgmlType}s, held as the decoded
 * {@link GgmlType.Plane planes} of its blocks rather than as its values.
 *
 * <p>Each plane is a collection read through a mapping of the file it came from, so holding a
 * quantised tensor costs neither the Java heap nor a device until something reads it. Its values
 * exist only as the {@link CollectionProducer} {@link #dequantize()} returns: the planes, each
 * expanded to one value per element, combined by the type's arithmetic. A computation that reads
 * the tensor embeds that producer, so dequantisation runs on the device as part of whatever kernel
 * consumes the tensor, and a caller that wants the values in memory of their own evaluates the
 * producer once.</p>
 *
 * @see GgufFile#quantized(String)
 */
public class BlockQuantizedTensor implements CollectionFeatures, Destroyable {
	/** The element type the tensor is stored as. */
	private final GgmlType type;

	/** The tensor's shape. */
	private final TraversalPolicy shape;

	/** The stored planes, in {@link GgmlType#getPlanes()} order. */
	private List<PackedCollection> planes;

	/** How each plane is stored, in {@link GgmlType#getPlanes()} order. */
	private final List<PlaneStorage> storage;

	/**
	 * Creates a quantised tensor from its decoded planes.
	 *
	 * @param type   the element type
	 * @param shape  the tensor's shape
	 * @param planes the decoded planes, in {@link GgmlType#getPlanes()} order
	 */
	public BlockQuantizedTensor(GgmlType type, TraversalPolicy shape, List<PackedCollection> planes) {
		this(type, shape, planes, Collections.nCopies(planes.size(), PlaneStorage.DECODED));
	}

	/**
	 * Creates a quantised tensor from its planes, each stored as {@code storage} says.
	 *
	 * @param type    the element type
	 * @param shape   the tensor's shape
	 * @param planes  the stored planes, in {@link GgmlType#getPlanes()} order
	 * @param storage how each plane is stored, in the same order
	 * @throws IllegalArgumentException if there is not one storage for each plane
	 */
	public BlockQuantizedTensor(GgmlType type, TraversalPolicy shape, List<PackedCollection> planes,
								List<PlaneStorage> storage) {
		if (storage.size() != planes.size()) {
			throw new IllegalArgumentException(type + " tensor has " + planes.size()
					+ " planes but " + storage.size() + " storages");
		}

		this.type = type;
		this.shape = shape;
		this.planes = planes;
		this.storage = List.copyOf(storage);
	}

	/**
	 * Creates a {@link GgmlType#MXFP4} tensor in the arrangement safetensors checkpoints publish
	 * it in, as gpt-oss stores its expert weights: the scales and the packed codes of the blocks
	 * as two separate tensors of byte values, rather than the interleaved blocks of a GGUF file.
	 * <ul>
	 *   <li>{@code scales}, {@code [..., groups]}: the exponent byte {@code e} of each block, the
	 *       type's {@code e} plane as it is stored;</li>
	 *   <li>{@code blocks}, {@code [..., groups, 16]}: the type's {@code qs} plane stored as
	 *       {@link PlaneStorage#NIBBLES}, byte {@code j} of a block holding code {@code 2j} in its
	 *       low four bits and code {@code 2j + 1} in its high four bits.</li>
	 * </ul>
	 * <p>The tensor's shape is that of the scales with the last axis widened to the
	 * {@link GgmlType#getBlockSize() 32} values of each block. It holds the two collections as its
	 * planes, so destroying it releases them; a tensor built over the collections of a dictionary
	 * that owns them is read, not destroyed.</p>
	 *
	 * @param blocks the packed codes, {@code [..., groups, 16]}
	 * @param scales the scale exponents, {@code [..., groups]}
	 * @return the tensor
	 * @throws IllegalArgumentException if the blocks are not the scales' shape with an axis of
	 *                                  {@link GgmlType#MXFP4_BLOCK_BYTES} bytes appended
	 */
	public static BlockQuantizedTensor mxfp4(PackedCollection blocks, PackedCollection scales) {
		TraversalPolicy scaleShape = scales.getShape();
		Shape.requireShape("MXFP4 blocks", blocks, scaleShape.appendDimension(GgmlType.MXFP4_BLOCK_BYTES));
		int last = scaleShape.getDimensions() - 1;
		TraversalPolicy shape = scaleShape.replaceDimension(last,
				scaleShape.length(last) * GgmlType.MXFP4.getBlockSize());
		return new BlockQuantizedTensor(GgmlType.MXFP4, shape, List.of(scales, blocks),
				List.of(PlaneStorage.DECODED, PlaneStorage.NIBBLES));
	}

	/** Returns the element type the tensor is stored as. */
	public GgmlType getType() { return type; }

	/** Returns the tensor's shape. */
	public TraversalPolicy getShape() { return shape; }

	/**
	 * Returns the stored planes, in {@link GgmlType#getPlanes()} order, each stored as its
	 * {@link PlaneStorage} says.
	 */
	public List<PackedCollection> getPlanes() { return planes; }

	/**
	 * Returns the tensor's values: each plane expanded so that every element reads the value of
	 * the part of its block it belongs to, combined by {@link GgmlType#dequantize}, and shaped as
	 * the tensor. Nothing is computed until the producer is evaluated or embedded in a kernel.
	 *
	 * @return a producer of the tensor's values
	 * @throws IllegalStateException if the tensor has been destroyed
	 */
	public CollectionProducer dequantize() {
		if (planes == null) {
			throw new IllegalStateException("The quantised tensor has been destroyed");
		}

		int elements = shape.getTotalSize();
		List<CollectionProducer> expanded = IntStream.range(0, planes.size())
				.mapToObj(index -> expand(index, elements)).collect(Collectors.toList());
		return type.dequantize(expanded).reshape(shape);
	}

	/**
	 * Returns the operation that writes the tensor's {@link #dequantize() values} into a
	 * collection of its shape, on the device. Nothing is written until the operation runs; a
	 * caller that decodes a tensor once into memory of its own (a checkpoint whose model reads
	 * decoded weights, for example) runs it as part of its setup.
	 *
	 * @param description the short description of the operation, for profiles and logs
	 * @param destination the collection the values are written to, of the tensor's shape
	 * @return the decoding operation
	 * @throws IllegalArgumentException if {@code destination} is not of the tensor's shape
	 * @throws IllegalStateException    if the tensor has been destroyed
	 */
	public Supplier<Runnable> decodeTo(String description, PackedCollection destination) {
		Shape.requireShape(description, destination, shape);
		return a(description, p(destination), dequantize());
	}

	/**
	 * Expands a plane so it holds one value per element of the tensor. A plane stored as
	 * {@link PlaneStorage#NIBBLES} is first split, on the device, into its codes: the low and then
	 * the high four bits of each byte. Each of the plane's values, in the plane's order whatever
	 * its shape, is then repeated for the consecutive elements of the part of a block it applies
	 * to.
	 *
	 * @param index    the plane's position in {@link GgmlType#getPlanes()} order
	 * @param elements the number of elements in the tensor
	 * @return a producer of shape {@code [elements]}
	 */
	private CollectionProducer expand(int index, int elements) {
		PackedCollection plane = planes.get(index);
		int count = plane.getShape().getTotalSize();
		CollectionProducer values = cp(plane).reshape(count);
		if (storage.get(index) == PlaneStorage.NIBBLES) {
			CollectionProducer packed = values.reshape(shape(count, 1));
			values = concat(1, packed.mod(16.0), floor(packed.divide(c(16.0)))).reshape(2 * count);
			count = 2 * count;
		}

		if (count == elements) return values;

		int repeat = elements / count;
		return values.traverse(1).repeat(repeat).reshape(elements);
	}

	/** Releases the planes' claims on the file. */
	@Override
	public void destroy() {
		if (planes != null) {
			planes.forEach(PackedCollection::destroy);
			planes = null;
		}
	}

	/** How a plane of a {@link BlockQuantizedTensor} is stored. */
	public enum PlaneStorage {
		/** One value of the plane per stored element. */
		DECODED,

		/** Two 4-bit values of the plane per stored byte value, the low four bits first. */
		NIBBLES
	}
}
