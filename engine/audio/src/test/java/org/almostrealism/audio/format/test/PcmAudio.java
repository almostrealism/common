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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Integer PCM audio synthesised by a test, and its uncompressed containers. The
 * bytes are laid out here field by field rather than by the module's own
 * writers, so a reader is never tested against its own counterpart.
 *
 * @param rate    the sample rate in Hz
 * @param bits    the sample size in bits, a multiple of 8
 * @param samples the samples, indexed {@code [channel][frame]}
 */
record PcmAudio(int rate, int bits, int[][] samples) {

	/**
	 * Quantises normalised channels, rounding to nearest and saturating.
	 *
	 * @param rate     the sample rate in Hz
	 * @param bits     the sample size in bits
	 * @param channels the channels, in {@code [-1.0, 1.0]}
	 * @return the audio
	 */
	static PcmAudio quantize(int rate, int bits, double[]... channels) {
		double scale = Math.scalb(1.0, bits - 1);
		int[][] samples = new int[channels.length][channels[0].length];

		for (int c = 0; c < channels.length; c++) {
			for (int i = 0; i < samples[c].length; i++) {
				samples[c][i] = (int) Math.max(-scale, Math.min(scale - 1, Math.rint(channels[c][i] * scale)));
			}
		}

		return new PcmAudio(rate, bits, samples);
	}

	/**
	 * Returns the channel count.
	 *
	 * @return the number of channels
	 */
	int channels() { return samples.length; }

	/**
	 * Returns the length.
	 *
	 * @return the number of samples per channel
	 */
	int frames() { return samples[0].length; }

	/**
	 * Returns one channel, normalised.
	 *
	 * @param channel the channel
	 * @return the samples, in {@code [-1.0, 1.0)}
	 */
	double[] normalized(int channel) {
		double[] out = new double[frames()];
		for (int i = 0; i < out.length; i++) out[i] = Math.scalb((double) samples[channel][i], 1 - bits);
		return out;
	}

	/**
	 * Returns the samples interleaved in the byte order of a container.
	 *
	 * @param order the byte order
	 * @return the sample bytes
	 */
	byte[] interleaved(ByteOrder order) {
		int width = bits / 8;
		byte[] out = new byte[frames() * channels() * width];
		int position = 0;

		for (int i = 0; i < frames(); i++) {
			for (int[] channel : samples) {
				for (int b = 0; b < width; b++) {
					int shift = 8 * (order == ByteOrder.LITTLE_ENDIAN ? b : width - 1 - b);
					out[position++] = (byte) (channel[i] >> shift);
				}
			}
		}

		return out;
	}

	/**
	 * Returns the audio as a WAV file with a 16-byte integer PCM format chunk.
	 *
	 * @return the file's bytes
	 */
	byte[] toWav() {
		byte[] data = interleaved(ByteOrder.LITTLE_ENDIAN);
		int pad = data.length & 1;
		ByteBuffer out = ByteBuffer.allocate(44 + data.length + pad).order(ByteOrder.LITTLE_ENDIAN);
		out.put(ascii("RIFF")).putInt(36 + data.length + pad).put(ascii("WAVE"));
		out.put(ascii("fmt ")).putInt(16).putShort((short) 1).putShort((short) channels());
		out.putInt(rate).putInt(rate * channels() * bits / 8);
		out.putShort((short) (channels() * bits / 8)).putShort((short) bits);
		out.put(ascii("data")).putInt(data.length).put(data);
		return out.array();
	}

	/**
	 * Returns the audio as an uncompressed AIFF file.
	 *
	 * @return the file's bytes
	 */
	byte[] toAiff() {
		byte[] data = interleaved(ByteOrder.BIG_ENDIAN);
		int pad = data.length & 1;
		int exponent = 31 - Integer.numberOfLeadingZeros(rate);
		ByteBuffer out = ByteBuffer.allocate(54 + data.length + pad).order(ByteOrder.BIG_ENDIAN);
		out.put(ascii("FORM")).putInt(46 + data.length + pad).put(ascii("AIFF"));
		out.put(ascii("COMM")).putInt(18).putShort((short) channels()).putInt(frames()).putShort((short) bits);
		// The rate is an 80-bit extended float: a biased exponent and an explicit leading one
		out.putShort((short) (16383 + exponent)).putLong((long) rate << (63 - exponent));
		out.put(ascii("SSND")).putInt(8 + data.length).putInt(0).putInt(0).put(data);
		return out.array();
	}

	/**
	 * Returns the ASCII bytes of a chunk identifier.
	 *
	 * @param text the identifier
	 * @return its bytes
	 */
	private static byte[] ascii(String text) {
		return text.getBytes(StandardCharsets.US_ASCII);
	}
}
