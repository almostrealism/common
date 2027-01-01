/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.audio.format;

/**
 * Reads big-endian bit fields from a region of a byte array, as MPEG audio
 * stores its side information, scalefactors and Huffman codes.
 *
 * <p>Reading past the limit returns zero rather than failing (the position
 * still advances, so the caller can tell that the data ran out by comparing
 * {@link #position()} with {@link #limit()}), which is how a damaged frame's
 * oversized length fields are contained.</p>
 *
 * <p>This is separate from {@link FlacBitReader}, which consumes a stream of
 * unknown length once and fails at its end: layer III data is addressed by bit
 * position, looked at before it is consumed, and read on past its end.</p>
 */
final class MpegBitReader {
	/** The bytes read. */
	private byte[] buffer;

	/** Offset in {@link #buffer} of bit position zero. */
	private int offset;

	/** The next bit to read, relative to {@link #offset}. */
	private int position;

	/** The number of readable bits from {@link #offset}. */
	private int limit;

	/**
	 * Points the reader at a region of bytes, positioned at its first bit.
	 *
	 * @param buffer the bytes
	 * @param offset the offset of the first byte of the region
	 * @param bytes  the length of the region in bytes
	 */
	void reset(byte[] buffer, int offset, int bytes) {
		this.buffer = buffer;
		this.offset = offset;
		this.position = 0;
		this.limit = bytes * 8;
	}

	/**
	 * Reads an unsigned field.
	 *
	 * @param n the width of the field in bits, at most 24
	 * @return the field, or 0 if it runs past the limit
	 */
	int bits(int n) {
		int s = position & 7;
		int shl = n + s;
		int p = offset + (position >> 3);
		position += n;
		if (position > limit) return 0;

		int cache = 0;
		int next = buffer[p++] & (255 >> s);
		while ((shl -= 8) > 0) {
			cache |= next << shl;
			next = buffer[p++] & 0xFF;
		}

		return cache | (next >>> -shl);
	}

	/**
	 * Reads a sign bit, set for a negative value.
	 *
	 * @param magnitude the magnitude of the value the sign belongs to
	 * @return the value
	 */
	float signed(float magnitude) { return bits(1) != 0 ? -magnitude : magnitude; }

	/**
	 * Returns the next bits without consuming them. Unlike {@link #bits(int)},
	 * a field that runs past the limit keeps its bits before the limit, followed
	 * by zeros, because a variable-length code may be shorter than the field
	 * looked at.
	 *
	 * @param n the number of bits, 1 to 24
	 * @return the bits
	 */
	int peek(int n) {
		int end = offset + (limit >> 3);
		int p = offset + (position >> 3);
		int next = 0;

		for (int i = 0; i < 4; i++, p++) {
			next = (next << 8) | (p < end ? buffer[p] & 0xFF : 0);
		}

		return (next << (position & 7)) >>> (32 - n);
	}

	/**
	 * Consumes bits without reading them.
	 *
	 * @param n the number of bits
	 */
	void skip(int n) { position += n; }

	/**
	 * Returns the position of the next bit to read.
	 *
	 * @return the bit position from the start of the region
	 */
	int position() { return position; }

	/**
	 * Moves the reading position.
	 *
	 * @param position the bit position from the start of the region
	 */
	void seek(int position) { this.position = position; }

	/**
	 * Returns the number of readable bits.
	 *
	 * @return the region's length in bits
	 */
	int limit() { return limit; }
}
