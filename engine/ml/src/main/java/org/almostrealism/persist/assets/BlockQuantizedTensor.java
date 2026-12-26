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

	/** The decoded planes, in {@link GgmlType#getPlanes()} order. */
	private List<PackedCollection> planes;

	/**
	 * Creates a quantised tensor from its planes.
	 *
	 * @param type   the element type
	 * @param shape  the tensor's shape
	 * @param planes the decoded planes, in {@link GgmlType#getPlanes()} order
	 */
	public BlockQuantizedTensor(GgmlType type, TraversalPolicy shape, List<PackedCollection> planes) {
		this.type = type;
		this.shape = shape;
		this.planes = planes;
	}

	/** Returns the element type the tensor is stored as. */
	public GgmlType getType() { return type; }

	/** Returns the tensor's shape. */
	public TraversalPolicy getShape() { return shape; }

	/**
	 * Returns the stored planes, in {@link GgmlType#getPlanes()} order: each the decoded values of
	 * one field, unless a subclass stores a plane in another arrangement, which its
	 * {@link #expand} then reads.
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
	 * Expands a plane so it holds one value per element of the tensor: each of its values, in the
	 * plane's order whatever its shape, is repeated for the consecutive elements of the part of a
	 * block it applies to. A tensor whose planes are stored in another arrangement than one value
	 * per part of a block (its codes packed two to a byte, for example) overrides this to compute
	 * that plane's values from what it stores, on the device like the rest of the dequantisation.
	 *
	 * @param index    the plane's position in {@link GgmlType#getPlanes()} order
	 * @param elements the number of elements in the tensor
	 * @return a producer of shape {@code [elements]}
	 */
	protected CollectionProducer expand(int index, int elements) {
		PackedCollection plane = planes.get(index);
		int count = plane.getShape().getTotalSize();
		CollectionProducer values = cp(plane).reshape(count);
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
}
