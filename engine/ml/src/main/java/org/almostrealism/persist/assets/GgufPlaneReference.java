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

import io.almostrealism.code.NumberSystem;
import io.almostrealism.collect.TraversalPolicy;

import java.nio.ByteBuffer;

/**
 * One {@link GgmlType.Plane plane} of a tensor in a GGUF file, located but not read: the values
 * one field of the tensor's blocks holds, decoded from their bits as something reads them.
 *
 * <p>This is a {@link CollectionDataReference} like any other, so the values are read through a
 * mapping of the file ({@link MappedCollectionDataMemory}) and reach a device, in bounded chunks,
 * only when a kernel reads them. What differs is how one value is found: the reference spans the
 * whole tensor's bytes, and value {@code k} is the field's {@code k % perBlock}-th value in block
 * {@code k / perBlock}. For an unquantised tensor the single plane is the tensor's values.</p>
 *
 * <p>The decoding done here is the host side of the line {@link GgmlType} draws: bits become the
 * number they denote, and nothing more.</p>
 */
public class GgufPlaneReference extends CollectionDataReference {
	/** The tensor's element type, whose block size locates each block. */
	private final GgmlType type;

	/** The field this plane decodes. */
	private final GgmlType.Plane plane;

	/** Number of bytes the whole tensor occupies, which is what is mapped. */
	private final long tensorBytes;

	/**
	 * Creates a reference to one plane of a located tensor.
	 *
	 * @param shape       the plane's shape: the tensor's for its values, or one axis of the
	 *                    plane's value count for a scale
	 * @param encoding    the number system recorded for the values
	 * @param tensorStart byte position of the tensor's first block within the file
	 * @param tensorBytes number of bytes the tensor occupies
	 * @param type        the tensor's element type
	 * @param plane       the field this plane decodes
	 */
	protected GgufPlaneReference(TraversalPolicy shape, NumberSystem encoding, long tensorStart,
								 long tensorBytes, GgmlType type, GgmlType.Plane plane) {
		super(shape, encoding, tensorStart, shape.getTotalSize());
		this.type = type;
		this.plane = plane;
		this.tensorBytes = tensorBytes;
	}

	/** Returns the field this plane decodes. */
	public GgmlType.Plane getPlane() { return plane; }

	/** Returns the number of bytes mapped for this plane: the whole tensor's. */
	@Override
	public long getValueLength() { return tensorBytes; }

	/**
	 * Decodes one value of this plane from the tensor's bytes.
	 *
	 * @param values the tensor's bytes, position 0 being its first block's first byte
	 * @param index  the value's position within this plane
	 * @return the value the field's bits denote
	 */
	@Override
	protected double valueAt(ByteBuffer values, int index) {
		int block = index / plane.perBlock();
		return plane.field().read(values, block * type.getTypeSize(), index % plane.perBlock());
	}
}
