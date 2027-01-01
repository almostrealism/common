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

package org.almostrealism.audio.format.test;

import java.util.Arrays;

/**
 * Writes big-endian bit fields into a growing byte array, the order in which
 * FLAC frames and MPEG audio store them.
 */
final class BitWriter {
	/** The bytes written so far; bits past {@link #position} are zero. */
	private byte[] bytes = new byte[256];

	/** The number of bits written. */
	private int position;

	/**
	 * Writes the low bits of a value, most significant first.
	 *
	 * @param value the value; bits above {@code width} are ignored
	 * @param width the number of bits, 0 to 64
	 */
	void write(long value, int width) {
		if ((position + width + 7) / 8 > bytes.length) bytes = Arrays.copyOf(bytes, bytes.length * 2);

		for (int i = width - 1; i >= 0; i--, position++) {
			if (((value >>> i) & 1) != 0) bytes[position >> 3] |= (byte) (0x80 >>> (position & 7));
		}
	}

	/**
	 * Writes whole bytes.
	 *
	 * @param values the bytes
	 */
	void write(byte[] values) {
		for (byte value : values) write(value, 8);
	}

	/**
	 * Writes a unary number: zeros, then a one.
	 *
	 * @param zeros the number of zeros
	 */
	void writeUnary(long zeros) {
		for (long i = 0; i < zeros; i++) write(0, 1);
		write(1, 1);
	}

	/**
	 * Writes the bits another writer holds.
	 *
	 * @param other the other writer
	 */
	void append(BitWriter other) {
		for (int i = 0; i < other.position; i += 8) {
			int width = Math.min(8, other.position - i);
			write((other.bytes[i / 8] & 0xFF) >> (8 - width), width);
		}
	}

	/** Writes zeros up to the next byte boundary. */
	void align() {
		write(0, -position & 7);
	}

	/**
	 * Returns the number of bits written.
	 *
	 * @return the length in bits
	 */
	int length() { return position; }

	/**
	 * Returns the CRC of what was written, most significant bit first.
	 *
	 * @param width      the width of the CRC in bits, 8 or 16
	 * @param polynomial its polynomial
	 * @param initial    the value it starts from
	 * @return the CRC
	 */
	int crc(int width, int polynomial, int initial) {
		int crc = initial;
		for (byte b : toByteArray()) {
			crc ^= (b & 0xFF) << (width - 8);
			for (int i = 0; i < 8; i++) {
				crc <<= 1;
				if ((crc >> width) != 0) crc ^= (1 << width) | polynomial;
			}
		}
		return crc;
	}

	/**
	 * Returns what was written, the last byte completed with zeros.
	 *
	 * @return a copy of the bytes
	 */
	byte[] toByteArray() { return Arrays.copyOf(bytes, (position + 7) / 8); }
}
