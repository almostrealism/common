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
import java.util.stream.Collectors;

/**
 * The types a GGUF metadata value can have: {@code gguf_metadata_value_type} of the GGUF
 * specification ({@code docs/gguf.md} in the ggml repository), with the code each is identified by
 * in the file.
 *
 * <p>Each type reads its own values from a {@link GgufFile.Cursor}, which refuses every read the
 * remaining file cannot satisfy. A scalar integer of any width is read as a {@link Long}: an
 * unsigned 64-bit value above {@link Long#MAX_VALUE} keeps its bits, and {@link GgufMetadata}
 * reports such a value as out of range rather than as a negative number. An array is read as a
 * {@link GgufArray} whose values are held at the width the file stores them in.</p>
 */
public enum GgufValueType {
	/** 8-bit unsigned integer. */
	UINT8(0, 1, false),
	/** 8-bit signed integer. */
	INT8(1, 1, true),
	/** 16-bit unsigned little-endian integer. */
	UINT16(2, 2, false),
	/** 16-bit signed little-endian integer. */
	INT16(3, 2, true),
	/** 32-bit unsigned little-endian integer. */
	UINT32(4, 4, false),
	/** 32-bit signed little-endian integer. */
	INT32(5, 4, true),
	/** 32-bit IEEE 754 floating point number. */
	FLOAT32(6, 4, true),
	/** One byte, 0 for false and 1 for true; the specification calls any other value invalid. */
	BOOL(7, 1, false),
	/** UTF-8 string with a 64-bit length prepended. */
	STRING(8, 8, false),
	/** An element type, a 64-bit element count and that many values of the element type. */
	ARRAY(9, 12, false),
	/** 64-bit unsigned little-endian integer. */
	UINT64(10, 8, false),
	/** 64-bit signed little-endian integer. */
	INT64(11, 8, true),
	/** 64-bit IEEE 754 floating point number. */
	FLOAT64(12, 8, true);

	/** The code identifying the type in the file. */
	private final int code;

	/**
	 * The fewest bytes a value of this type occupies: its width for a scalar, the length prefix
	 * for a string, and the element type and count for an array. An element count is checked
	 * against this before anything is allocated for it.
	 */
	private final int minimumBytes;

	/** Whether an integer value of this type is signed. */
	private final boolean signed;

	/**
	 * Creates a value type.
	 *
	 * @param code         the code identifying the type in the file
	 * @param minimumBytes the fewest bytes a value occupies
	 * @param signed       whether an integer value is signed
	 */
	GgufValueType(int code, int minimumBytes, boolean signed) {
		this.code = code;
		this.minimumBytes = minimumBytes;
		this.signed = signed;
	}

	/** Returns the code identifying the type in the file. */
	public int getCode() { return code; }

	/** Returns the fewest bytes a value of this type occupies. */
	public int getMinimumBytes() { return minimumBytes; }

	/** Returns whether this is one of the integer types. */
	public boolean isInteger() {
		return this != FLOAT32 && this != FLOAT64 && this != BOOL && this != STRING && this != ARRAY;
	}

	/** Returns whether this is an unsigned integer type. */
	public boolean isUnsigned() { return isInteger() && !signed; }

	/**
	 * Reads one value of this type.
	 *
	 * @param in    the cursor, positioned at the value
	 * @param what  what is being read, for failure messages
	 * @param depth how many arrays enclose the value
	 * @return the value: a {@link Long}, {@link Float}, {@link Double}, {@link Boolean},
	 *         {@link String} or {@link GgufArray}
	 * @throws IllegalArgumentException if the value is malformed or the file ends inside it
	 */
	Object parse(GgufFile.Cursor in, String what, int depth) {
		switch (this) {
			case UINT8: return (long) (in.u8(what) & 0xFF);
			case INT8: return (long) in.u8(what);
			case UINT16: return (long) (in.i16(what) & 0xFFFF);
			case INT16: return (long) in.i16(what);
			case UINT32: return in.i32(what) & 0xFFFFFFFFL;
			case INT32: return (long) in.i32(what);
			case UINT64:
			case INT64: return in.i64(what);
			case FLOAT32: return in.f32(what);
			case FLOAT64: return in.f64(what);
			case BOOL: return in.bool(what);
			case STRING: return in.string(what, Integer.MAX_VALUE - 8);
			default: return GgufArray.parse(in, what, depth + 1);
		}
	}

	/**
	 * Returns the value type with the given code.
	 *
	 * @param code the code read from the file
	 * @param what what the type belongs to, for the failure message
	 * @return the type
	 * @throws IllegalArgumentException if no value type has that code
	 */
	static GgufValueType of(long code, String what) {
		for (GgufValueType type : values()) {
			if (type.code == code) return type;
		}

		throw new IllegalArgumentException(what + " has value type " + code
				+ ", which is not a GGUF metadata value type; the types are "
				+ Arrays.stream(values()).map(t -> t.name() + "=" + t.code)
						.collect(Collectors.joining(", ")));
	}
}
