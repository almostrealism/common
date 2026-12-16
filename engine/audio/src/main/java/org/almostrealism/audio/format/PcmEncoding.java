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
 * normalised planar floats every decoder produces.
 *
 * <p>Integer samples are scaled exactly as {@link org.almostrealism.audio.WavFile}
 * scales signed samples: a sample stored in {@code n} bytes is divided by
 * {@code 2^(8n - 1)}, so full scale maps to {@code [-1.0, 1.0)} and the same
 * master read from WAV and from another lossless container analyses the same.
 * A sample narrower than its container (for example 12 bits in two bytes) is
 * stored left-justified, so dividing by the container's range is correct for it
 * too.</p>
 */
enum PcmEncoding {
	/** Two's-complement integers, most significant byte first. */
	SIGNED_BIG_ENDIAN,

	/** Two's-complement integers, least significant byte first. */
	SIGNED_LITTLE_ENDIAN,

	/** IEEE 754 floating point (4 or 8 bytes), most significant byte first. */
	FLOAT_BIG_ENDIAN;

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
		double scale = Math.scalb(1.0, 8 * bytesPerSample - 1);
		int position = 0;

		for (int f = 0; f < frames; f++) {
			for (int c = 0; c < channels; c++) {
				out[c][outOffset + f] = sample(data, position, bytesPerSample, scale);
				position += bytesPerSample;
			}
		}
	}

	/**
	 * Reads one sample.
	 *
	 * @param data           the sample bytes
	 * @param position       the index of the sample's first byte
	 * @param bytesPerSample the size of the sample in bytes
	 * @param scale          the integer full-scale divisor
	 * @return the normalised sample
	 */
	private float sample(byte[] data, int position, int bytesPerSample, double scale) {
		long bits = 0;

		if (this == SIGNED_LITTLE_ENDIAN) {
			for (int b = bytesPerSample - 1; b >= 0; b--) {
				bits = (bits << 8) | (data[position + b] & 0xFF);
			}
		} else {
			for (int b = 0; b < bytesPerSample; b++) {
				bits = (bits << 8) | (data[position + b] & 0xFF);
			}
		}

		if (this == FLOAT_BIG_ENDIAN) {
			return bytesPerSample == 8
					? (float) Double.longBitsToDouble(bits)
					: Float.intBitsToFloat((int) bits);
		}

		int shift = 64 - 8 * bytesPerSample;
		long signed = (bits << shift) >> shift;
		return (float) (signed / scale);
	}
}
