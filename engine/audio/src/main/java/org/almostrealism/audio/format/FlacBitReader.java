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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads a byte stream as a sequence of big-endian bit fields, the way a FLAC
 * stream is laid out. Up to 33 bits can be read at once (the widest field in a
 * FLAC stream is a side-channel sample of 32-bit audio).
 */
final class FlacBitReader {
	/** The underlying (buffered) stream. */
	private final InputStream in;

	/** Bits read from the stream but not yet consumed, in the low {@link #available} bits. */
	private long buffer;

	/** Number of valid, unconsumed bits in {@link #buffer}. */
	private int available;

	/**
	 * Creates a reader positioned at the first bit of the stream.
	 *
	 * @param in the stream; should be buffered
	 */
	FlacBitReader(InputStream in) {
		this.in = in;
	}

	/**
	 * Returns whether the stream has ended at a byte boundary.
	 *
	 * @return true if no bits remain
	 * @throws IOException if the stream cannot be read
	 */
	boolean atEnd() throws IOException {
		if (available > 0) return false;

		in.mark(1);
		int next = in.read();
		in.reset();
		return next < 0;
	}

	/**
	 * Returns whether the next two bytes, at a byte boundary, begin with the
	 * 14-bit FLAC frame sync code, without consuming them.
	 *
	 * @return true if an audio frame header follows
	 * @throws IOException if the stream cannot be read
	 */
	boolean atFrameSync() throws IOException {
		if (available > 0) return false;

		in.mark(2);
		int first = in.read();
		int second = in.read();
		in.reset();
		return first == 0xFF && second >= 0 && (second & 0xFC) == 0xF8;
	}

	/**
	 * Discards bits up to the next byte boundary.
	 */
	void alignToByte() {
		available -= available % 8;
	}

	/**
	 * Reads an unsigned field.
	 *
	 * @param bits the width, 0 to 32
	 * @return the value
	 * @throws IOException if the stream ends first
	 */
	int readUnsigned(int bits) throws IOException {
		return (int) readBits(bits);
	}

	/**
	 * Reads a two's-complement field.
	 *
	 * @param bits the width, 0 to 33
	 * @return the sign-extended value
	 * @throws IOException if the stream ends first
	 */
	long readSigned(int bits) throws IOException {
		if (bits == 0) return 0;
		int shift = 64 - bits;
		return (readBits(bits) << shift) >> shift;
	}

	/**
	 * Reads a unary-coded value: the number of zero bits before the next one bit.
	 *
	 * @return the number of zero bits
	 * @throws IOException if the stream ends first
	 */
	int readUnary() throws IOException {
		int zeros = 0;

		while (true) {
			if (available == 0) fill();

			long window = buffer & mask(available);
			if (window == 0) {
				zeros += available;
				available = 0;
			} else {
				int leading = Long.numberOfLeadingZeros(window) - (64 - available);
				zeros += leading;
				available -= leading + 1;
				return zeros;
			}
		}
	}

	/**
	 * Reads a Rice-coded signed value.
	 *
	 * @param parameter the Rice parameter (number of low bits)
	 * @return the decoded value
	 * @throws IOException if the stream ends first
	 */
	long readRice(int parameter) throws IOException {
		long quotient = readUnary();
		long folded = (quotient << parameter) | readBits(parameter);
		return (folded >>> 1) ^ -(folded & 1);
	}

	/**
	 * Reads an unsigned field of up to 33 bits.
	 *
	 * @param bits the width
	 * @return the value
	 * @throws IOException if the stream ends first
	 */
	private long readBits(int bits) throws IOException {
		if (bits == 0) return 0;

		while (available < bits) fill();

		available -= bits;
		return (buffer >>> available) & mask(bits);
	}

	/**
	 * Appends one byte from the stream to {@link #buffer}.
	 *
	 * @throws IOException if the stream has ended
	 */
	private void fill() throws IOException {
		int next = in.read();
		if (next < 0) throw new EOFException("Unexpected end of FLAC stream");

		buffer = (buffer << 8) | next;
		available += 8;
	}

	/**
	 * Returns a mask of the low {@code bits} bits.
	 *
	 * @param bits the number of bits, 0 to 64
	 * @return the mask
	 */
	private static long mask(int bits) {
		return bits >= 64 ? -1L : (1L << bits) - 1;
	}
}
