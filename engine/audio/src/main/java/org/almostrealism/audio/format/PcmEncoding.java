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
 * A byte layout of interleaved PCM samples, and the conversion from it to the
 * normalised values every decoder produces. It is the one place that conversion
 * is defined: the AIFF and MP3 decoders convert whole blocks with
 * {@link #deinterleave(byte[], int, int, float[][], int)}, and
 * {@link org.almostrealism.audio.WavFile} converts each sample it reads with
 * {@link #toNormalised(long, int)}.
 *
 * <p>Integer samples stored in {@code n} bytes are divided by {@code 2^(8n - 1)},
 * so full scale maps to {@code [-1.0, 1.0)} and the same master read from WAV and
 * from another lossless container analyses the same. A sample narrower than its
 * container (for example 12 bits in two bytes) is stored left-justified, so
 * dividing by the container's range is correct for it too. Floating-point samples
 * are stored normalised and are decoded without scaling.</p>
 */
public enum PcmEncoding {
	/** Two's-complement integers, most significant byte first. */
	SIGNED_BIG_ENDIAN,

	/** Two's-complement integers, least significant byte first. */
	SIGNED_LITTLE_ENDIAN,

	/** IEEE 754 floating point (4 or 8 bytes), most significant byte first. */
	FLOAT_BIG_ENDIAN,

	/** IEEE 754 floating point (4 or 8 bytes), least significant byte first. */
	FLOAT_LITTLE_ENDIAN;

	/**
	 * Converts interleaved samples to normalised planar floats.
	 *
	 * @param data           the interleaved sample bytes
	 * @param frames         the number of frames in {@code data} to convert
	 * @param bytesPerSample the size of one sample in bytes
	 * @param out            the destination, indexed {@code [channel][frame]};
	 *                       its length is the channel count
	 * @param outOffset      the first destination frame to write
	 */
	void deinterleave(byte[] data, int frames, int bytesPerSample, float[][] out, int outOffset) {
		int channels = out.length;
		int position = 0;

		for (int f = 0; f < frames; f++) {
			for (int c = 0; c < channels; c++) {
				out[c][outOffset + f] = (float) toNormalised(bits(data, position, bytesPerSample), bytesPerSample);
				position += bytesPerSample;
			}
		}
	}

	/**
	 * Assembles the stored bits of one sample in this encoding's byte order.
	 *
	 * @param data           the sample bytes
	 * @param position       the index of the sample's first byte
	 * @param bytesPerSample the size of the sample in bytes
	 * @return the sample's bits, zero-extended
	 */
	private long bits(byte[] data, int position, int bytesPerSample) {
		long bits = 0;

		if (isLittleEndian()) {
			for (int b = bytesPerSample - 1; b >= 0; b--) {
				bits = (bits << 8) | (data[position + b] & 0xFF);
			}
		} else {
			for (int b = 0; b < bytesPerSample; b++) {
				bits = (bits << 8) | (data[position + b] & 0xFF);
			}
		}

		return bits;
	}

	/**
	 * Converts the stored bits of one sample to its normalised value. Integer bits
	 * may be zero- or sign-extended from the sample's width; they are sign-extended
	 * here either way. Floating-point bits are the 4- or 8-byte IEEE 754 pattern.
	 *
	 * @param bits           the sample's bits, in the low {@code 8 * bytesPerSample} bits
	 * @param bytesPerSample the size of the sample in bytes, at most 8
	 * @return the normalised sample
	 */
	public double toNormalised(long bits, int bytesPerSample) {
		if (isFloatingPoint()) {
			return bytesPerSample == Double.BYTES
					? Double.longBitsToDouble(bits)
					: Float.intBitsToFloat((int) bits);
		}

		int shift = 64 - 8 * bytesPerSample;
		return Math.scalb((double) ((bits << shift) >> shift), 1 - 8 * bytesPerSample);
	}

	/** Returns whether samples in this encoding are IEEE 754 floating point. */
	public boolean isFloatingPoint() {
		return this == FLOAT_BIG_ENDIAN || this == FLOAT_LITTLE_ENDIAN;
	}

	/** Returns whether the least significant byte of a sample is stored first. */
	public boolean isLittleEndian() {
		return this == SIGNED_LITTLE_ENDIAN || this == FLOAT_LITTLE_ENDIAN;
	}
}
