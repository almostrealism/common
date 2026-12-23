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
	 * Returns one byte of the region.
	 *
	 * @param index the byte's index from the start of the region
	 * @return the byte as an unsigned value
	 */
	int byteAt(int index) {
		return buffer[offset + index] & 0xFF;
	}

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

	/**
	 * Returns the bytes the reader reads.
	 *
	 * @return the backing array, shared, not copied
	 */
	byte[] buffer() { return buffer; }

	/**
	 * Returns where the region starts in {@link #buffer()}.
	 *
	 * @return the offset of the region's first byte
	 */
	int offset() { return offset; }
}
