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

import java.util.Arrays;
import java.util.List;

/**
 * An array value of GGUF metadata: an element type and the elements, held at the width the file
 * stores them in, so that an array of a million bytes costs a million bytes and not eight million.
 *
 * <p>The elements are held as one of {@code byte[]} (8-bit integers and booleans, as 0 or 1),
 * {@code short[]}, {@code int[]}, {@code long[]}, {@code float[]}, {@code double[]},
 * {@code String[]} or {@code GgufArray[]} (the specification allows arrays of arrays). An unsigned
 * element is held in the signed array of its width and read back through {@link #getLong} with its
 * unsigned value.</p>
 */
public class GgufArray {
	/** The type of every element. */
	private final GgufValueType elementType;

	/** The elements, in a Java array of the element type's width. */
	private final Object elements;

	/** The number of elements. */
	private final int length;

	/**
	 * Creates an array value.
	 *
	 * @param elementType the type of every element
	 * @param elements    the elements, in a Java array of the element type's width
	 * @param length      the number of elements
	 */
	private GgufArray(GgufValueType elementType, Object elements, int length) {
		this.elementType = elementType;
		this.elements = elements;
		this.length = length;
	}

	/** Returns the type of every element. */
	public GgufValueType getElementType() { return elementType; }

	/** Returns the number of elements. */
	public int length() { return length; }

	/**
	 * Returns an integer element with its value, unsigned elements included.
	 *
	 * @param index the element
	 * @return the value
	 * @throws IllegalStateException if the elements are not integers, or an unsigned 64-bit
	 *                               element is above {@link Long#MAX_VALUE}
	 */
	public long getLong(int index) {
		long value;
		boolean unsigned = elementType.isUnsigned();
		if (elements instanceof byte[] && elementType.isInteger()) {
			byte b = ((byte[]) elements)[index];
			value = unsigned ? b & 0xFFL : b;
		} else if (elements instanceof short[]) {
			short s = ((short[]) elements)[index];
			value = unsigned ? s & 0xFFFFL : s;
		} else if (elements instanceof int[]) {
			int i = ((int[]) elements)[index];
			value = unsigned ? i & 0xFFFFFFFFL : i;
		} else if (elements instanceof long[]) {
			value = ((long[]) elements)[index];
			if (unsigned && value < 0) {
				throw new IllegalStateException("element " + index + " is the unsigned value "
						+ Long.toUnsignedString(value) + ", which exceeds " + Long.MAX_VALUE);
			}
		} else {
			throw new IllegalStateException("an array of " + elementType + " has no integer elements");
		}
		return value;
	}

	/**
	 * Returns every element as an {@code int}, as a token type or token id list is read.
	 *
	 * @return the elements
	 * @throws IllegalStateException if the elements are not integers or one is out of
	 *                               {@code int} range
	 */
	public int[] toIntArray() {
		int[] values = new int[length];
		for (int i = 0; i < length; i++) {
			long value = getLong(i);
			if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
				throw new IllegalStateException("element " + i + " is " + value
						+ ", which is out of the range of an int");
			}
			values[i] = (int) value;
		}
		return values;
	}

	/**
	 * Returns every element as a {@code float}, as token scores are read.
	 *
	 * @return the elements
	 * @throws IllegalStateException if the elements are not {@link GgufValueType#FLOAT32}
	 */
	public float[] toFloatArray() {
		if (!(elements instanceof float[])) {
			throw new IllegalStateException("an array of " + elementType + " is not an array of FLOAT32");
		}
		return ((float[]) elements).clone();
	}

	/**
	 * Returns every element as a {@code String}, as a vocabulary or a merge list is read.
	 *
	 * @return the elements, in order
	 * @throws IllegalStateException if the elements are not strings
	 */
	public List<String> toStringList() {
		if (!(elements instanceof String[])) {
			throw new IllegalStateException("an array of " + elementType + " is not an array of STRING");
		}
		return List.of((String[]) elements);
	}

	/**
	 * Returns every element as a nested array.
	 *
	 * @return the elements, in order
	 * @throws IllegalStateException if the elements are not arrays
	 */
	public List<GgufArray> toArrayList() {
		if (!(elements instanceof GgufArray[])) {
			throw new IllegalStateException("an array of " + elementType + " is not an array of ARRAY");
		}
		return Arrays.asList(((GgufArray[]) elements).clone());
	}

	@Override
	public String toString() {
		return "ARRAY[" + elementType + "; " + length + "]";
	}

	/**
	 * Reads an array value: its element type, its element count, and the elements. The count is
	 * checked before anything is allocated for it: it must be no more than the elements the rest
	 * of the file could hold at the element type's {@link GgufValueType#getMinimumBytes() minimum
	 * size}, and must fit within the cursor's budget of metadata elements, so an absurd count fails
	 * with a message instead of exhausting memory.
	 *
	 * @param in    the cursor, positioned at the array's element type
	 * @param what  what is being read, for failure messages
	 * @param depth how many arrays enclose this one, counting itself
	 * @return the array
	 * @throws IllegalArgumentException if the array is nested too deeply, its element type is
	 *         unknown, its count is negative or more than the file could hold, or the file ends
	 *         inside it
	 */
	static GgufArray parse(GgufFile.Cursor in, String what, int depth) {
		if (depth > GgufFile.MAX_ARRAY_DEPTH) {
			throw new IllegalArgumentException(what + " nests arrays more than "
					+ GgufFile.MAX_ARRAY_DEPTH + " deep");
		}

		GgufValueType type = GgufValueType.of(in.i32(what) & 0xFFFFFFFFL, what);
		long count = in.i64(what);
		long limit = in.remaining() / type.getMinimumBytes();
		if (count < 0 || count > limit) {
			throw new IllegalArgumentException(what + " declares " + Long.toUnsignedString(count)
					+ " elements of " + type + ", but the " + in.remaining()
					+ " bytes left in the file hold at most " + limit);
		}
		in.claimElements(count, what);

		int n = (int) count;
		String element = what + " element";
		switch (type) {
			case UINT8:
			case INT8:
			case BOOL:
				byte[] bytes = in.bytes(n, what);
				if (type == GgufValueType.BOOL) {
					for (byte b : bytes) in.requireBool(b, element);
				}
				return new GgufArray(type, bytes, n);
			case UINT16:
			case INT16:
				short[] shorts = new short[n];
				for (int i = 0; i < n; i++) shorts[i] = in.i16(element);
				return new GgufArray(type, shorts, n);
			case UINT32:
			case INT32:
				int[] ints = new int[n];
				for (int i = 0; i < n; i++) ints[i] = in.i32(element);
				return new GgufArray(type, ints, n);
			case UINT64:
			case INT64:
				long[] longs = new long[n];
				for (int i = 0; i < n; i++) longs[i] = in.i64(element);
				return new GgufArray(type, longs, n);
			case FLOAT32:
				float[] floats = new float[n];
				for (int i = 0; i < n; i++) floats[i] = in.f32(element);
				return new GgufArray(type, floats, n);
			case FLOAT64:
				double[] doubles = new double[n];
				for (int i = 0; i < n; i++) doubles[i] = in.f64(element);
				return new GgufArray(type, doubles, n);
			case STRING:
				String[] strings = new String[n];
				for (int i = 0; i < n; i++) strings[i] = in.string(element, Integer.MAX_VALUE - 8);
				return new GgufArray(type, strings, n);
			default:
				GgufArray[] arrays = new GgufArray[n];
				for (int i = 0; i < n; i++) arrays[i] = parse(in, element, depth + 1);
				return new GgufArray(type, arrays, n);
		}
	}
}
