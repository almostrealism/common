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

import io.almostrealism.collect.TraversalPolicy;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The descriptor of one tensor in a GGUF file ({@code gguf_tensor_info_t} of the specification):
 * its name, its dimensions, its {@link GgmlType}, and where its data is.
 *
 * <p>GGUF lists dimensions fastest-varying first: {@code dimensions[0]} is the length of a row,
 * the axis whose elements are contiguous and along which quantisation blocks run (the reference
 * reader, {@code src/gguf.cpp}, sets the byte stride of axis 0 to one element and requires its
 * length to be a multiple of the block size). The framework lists axes slowest-varying first, so
 * {@link #getShape()} is the dimensions in reverse: a GGUF {@code [4096, 32000]} embedding is a
 * {@code [32000, 4096]} collection, one row per token.</p>
 *
 * <p>A descriptor is only created from validated values: every dimension positive, the element
 * count free of overflow and within what a collection can hold, a row a whole number of blocks.
 * Its position in the file is checked by {@link GgufFile} once the data section is located.</p>
 */
public class GgufTensorInfo {
	/** The tensor's name. */
	private final String name;

	/** The dimensions, fastest-varying first, as the file lists them. */
	private final long[] dimensions;

	/** The element type. */
	private final GgmlType type;

	/** Byte position of the data relative to the start of the data section. */
	private final long offset;

	/** Number of elements. */
	private final int elementCount;

	/** Number of bytes the data occupies. */
	private final long byteLength;

	/**
	 * Creates a descriptor from validated values.
	 *
	 * @param name         the tensor's name
	 * @param dimensions   the dimensions, fastest-varying first
	 * @param type         the element type
	 * @param offset       byte position of the data relative to the data section
	 * @param elementCount number of elements
	 * @param byteLength   number of bytes the data occupies
	 */
	private GgufTensorInfo(String name, long[] dimensions, GgmlType type, long offset,
						   int elementCount, long byteLength) {
		this.name = name;
		this.dimensions = dimensions;
		this.type = type;
		this.offset = offset;
		this.elementCount = elementCount;
		this.byteLength = byteLength;
	}

	/** Returns the tensor's name. */
	public String getName() { return name; }

	/** Returns the dimensions, fastest-varying first, as the file lists them. */
	public long[] getDimensions() { return dimensions.clone(); }

	/** Returns the element type. */
	public GgmlType getType() { return type; }

	/** Returns the byte position of the data relative to the start of the data section. */
	public long getOffset() { return offset; }

	/** Returns the number of elements. */
	public int getElementCount() { return elementCount; }

	/** Returns the number of bytes the data occupies. */
	public long getByteLength() { return byteLength; }

	/**
	 * Returns the tensor's shape in the framework's order, slowest-varying axis first. A tensor
	 * with no dimensions is a scalar of shape {@code [1]}.
	 *
	 * <p>Trailing dimensions of length 1 are dropped, keeping at least one: the reference writer in
	 * {@code src/gguf.cpp} ({@code write_tensor_meta}) always writes all four dimensions, so a
	 * matrix is stored as {@code [n, m, 1, 1]}, and ggml itself counts a tensor's dimensions this
	 * way ({@code ggml_n_dims} in {@code src/ggml.c}).</p>
	 *
	 * @return the shape
	 */
	public TraversalPolicy getShape() {
		int count = dimensions.length;
		while (count > 1 && dimensions[count - 1] == 1) count--;
		if (count == 0) return new TraversalPolicy(1);

		int[] shape = new int[count];
		for (int i = 0; i < count; i++) {
			shape[i] = (int) dimensions[count - 1 - i];
		}
		return new TraversalPolicy(shape);
	}

	/**
	 * Returns references to each {@link GgmlType.Plane plane} of this tensor's data. An unquantised
	 * tensor has one plane, its values, with the tensor's shape; each plane of a quantised tensor
	 * is a single axis of its value count.
	 *
	 * @param dataStart byte position of the file's data section
	 * @return the planes, in {@link GgmlType#getPlanes()} order
	 * @throws IllegalArgumentException if this reader cannot decode the tensor's type
	 */
	public List<GgufPlaneReference> planes(long dataStart) {
		requireSupported();

		int blocks = elementCount / type.getBlockSize();
		return type.getPlanes().stream().map(plane -> new GgufPlaneReference(
				type.isQuantized() ? new TraversalPolicy(blocks * plane.perBlock()) : getShape(),
				type.getSystem(), dataStart + offset, byteLength, type, plane))
				.collect(Collectors.toList());
	}

	/**
	 * Requires this reader to be able to decode the tensor's type, so that a tensor of a type it
	 * cannot decode is reported by name and type instead of being read as zeros or garbage.
	 *
	 * @throws IllegalArgumentException if the type's values cannot be decoded
	 */
	public void requireSupported() {
		if (!type.isSupported()) {
			throw new IllegalArgumentException("The tensor " + name + " is stored as " + type
					+ ", which this reader cannot decode; the supported types are "
					+ GgmlType.supportedNames());
		}
	}

	@Override
	public String toString() {
		return name + " " + type + " " + Arrays.toString(dimensions);
	}

	/**
	 * Reads a descriptor, validating each value before it is used: the name's length and
	 * encoding, the number of dimensions, each dimension, their product, the element type and the
	 * row length against the type's block size. The data offset is read as stored; it is checked
	 * against the data section by {@link GgufFile}.
	 *
	 * @param in    the cursor, positioned at the descriptor
	 * @param index the descriptor's position among the file's tensors, for failure messages
	 * @return the descriptor
	 * @throws IllegalArgumentException if any value is invalid or the file ends inside the
	 *                                  descriptor
	 */
	static GgufTensorInfo parse(GgufFile.Cursor in, long index) {
		String what = "tensor " + index;
		String name = in.string(what + " name", GgufFile.MAX_TENSOR_NAME_BYTES);
		what = "tensor " + index + " (" + name + ")";

		long dimensionCount = in.i32(what + " dimension count") & 0xFFFFFFFFL;
		if (dimensionCount > GgufFile.MAX_DIMENSIONS) {
			throw new IllegalArgumentException(what + " has " + dimensionCount
					+ " dimensions, but a GGUF tensor has at most " + GgufFile.MAX_DIMENSIONS);
		}

		long[] dimensions = new long[(int) dimensionCount];
		long elements = 1;
		for (int i = 0; i < dimensions.length; i++) {
			dimensions[i] = in.i64(what + " dimension " + i);
			if (dimensions[i] <= 0) {
				throw new IllegalArgumentException(what + " has dimension " + i + " of length "
						+ Long.toUnsignedString(dimensions[i]) + "; every dimension must be positive");
			}
			try {
				elements = Math.multiplyExact(elements, dimensions[i]);
			} catch (ArithmeticException e) {
				throw new IllegalArgumentException(what + " has dimensions "
						+ Arrays.toString(Arrays.copyOf(dimensions, i + 1))
						+ " whose product overflows a 64-bit count", e);
			}
		}
		if (elements > Integer.MAX_VALUE) {
			throw new IllegalArgumentException(what + " has " + elements
					+ " elements, more than the " + Integer.MAX_VALUE + " a collection can hold");
		}

		long code = in.i32(what + " type") & 0xFFFFFFFFL;
		GgmlType type;
		try {
			type = GgmlType.of(code);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException(what + ": " + e.getMessage(), e);
		}

		long row = dimensions.length == 0 ? 1 : dimensions[0];
		if (row % type.getBlockSize() != 0) {
			throw new IllegalArgumentException(what + " is stored as " + type + " with rows of " + row
					+ " elements, which is not a multiple of its block size " + type.getBlockSize());
		}

		long byteLength = (elements / type.getBlockSize()) * type.getTypeSize();
		long offset = in.i64(what + " offset");
		return new GgufTensorInfo(name, dimensions, type, offset, (int) elements, byteLength);
	}
}
