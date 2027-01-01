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

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Encodes PCM as FLAC, so the tests can make their FLAC inputs from the same
 * samples as the WAV they are compared with.
 *
 * <p>The stream is what a general-purpose encoder writes: a {@code STREAMINFO}
 * block with the sample total and the MD5 of the audio, a comment block, and
 * fixed-size blocks of {@value #BLOCK} frames (the last one shorter). Every
 * channel of a block is coded by whichever of the constant, verbatim, fixed and
 * linear-prediction subframes is smallest, with a partitioned Rice residual, and
 * stereo blocks by the smallest of the four channel assignments.</p>
 */
final class FlacEncoder {
	/** Frames in every block but the last. */
	static final int BLOCK = 4096;

	/** Order of the linear predictor. */
	private static final int LPC_ORDER = 8;

	/** Bits of each quantised linear-prediction coefficient. */
	private static final int LPC_PRECISION = 14;

	/** Largest Rice partition order tried. */
	private static final int MAX_PARTITION_ORDER = 6;

	/** Coefficients of the fixed predictors, by order. */
	private static final int[][] FIXED = { {}, { 1 }, { 2, -1 }, { 3, -3, 1 }, { 4, -6, 4, -1 } };

	/** The audio. */
	private final PcmAudio audio;

	/**
	 * Creates an encoder.
	 *
	 * @param audio one or two channels of 16- or 24-bit audio at 44.1 or 48 kHz
	 */
	FlacEncoder(PcmAudio audio) {
		if (audio.channels() > 2 || (audio.bits() != 16 && audio.bits() != 24)
				|| (audio.rate() != 44100 && audio.rate() != 48000) || audio.frames() > 128 * BLOCK) {
			throw new IllegalArgumentException("Unsupported audio");
		}

		this.audio = audio;
	}

	/**
	 * Encodes the audio.
	 *
	 * @return the file's bytes
	 */
	byte[] encode() {
		BitWriter out = new BitWriter();
		out.write("fLaC".getBytes(StandardCharsets.US_ASCII));
		writeMetadata(out);

		for (int start = 0; start < audio.frames(); start += BLOCK) {
			out.write(frame(start / BLOCK, start, Math.min(BLOCK, audio.frames() - start)));
		}

		return out.toByteArray();
	}

	/**
	 * Writes the {@code STREAMINFO} block and an empty comment block.
	 *
	 * @param out the stream
	 */
	private void writeMetadata(BitWriter out) {
		out.write(0, 8);
		out.write(34, 24);
		out.write(BLOCK, 16);
		out.write(BLOCK, 16);
		// Smallest and largest frame size, 0 for unknown
		out.write(0, 48);
		out.write(audio.rate(), 20);
		out.write(audio.channels() - 1, 3);
		out.write(audio.bits() - 1, 5);
		out.write(audio.frames(), 36);

		try {
			out.write(MessageDigest.getInstance("MD5").digest(audio.interleaved(ByteOrder.LITTLE_ENDIAN)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}

		// Last block: a comment with no vendor text and no fields
		out.write(0x84, 8);
		out.write(8, 24);
		out.write(0, 64);
	}

	/**
	 * Encodes one block.
	 *
	 * @param index the block's index
	 * @param start its first frame
	 * @param size  its length in frames
	 * @return the encoded frame
	 */
	private byte[] frame(int index, int start, int size) {
		int bits = audio.bits();
		long[] left = new long[size];
		long[] right = new long[size];
		for (int i = 0; i < size; i++) {
			left[i] = audio.samples()[0][start + i];
			right[i] = audio.samples()[audio.channels() - 1][start + i];
		}

		int assignment = audio.channels() - 1;
		List<BitWriter> subframes = List.of(subframe(left, bits));

		if (audio.channels() == 2) {
			long[] mid = new long[size];
			long[] side = new long[size];
			for (int i = 0; i < size; i++) {
				mid[i] = (left[i] + right[i]) >> 1;
				side[i] = left[i] - right[i];
			}

			BitWriter first = subframes.get(0);
			BitWriter second = subframe(right, bits);
			BitWriter middle = subframe(mid, bits);
			BitWriter difference = subframe(side, bits + 1);
			subframes = List.of(first, second);
			List<List<BitWriter>> joint = List.of(
					List.of(first, difference), List.of(difference, second), List.of(middle, difference));

			for (int i = 0; i < joint.size(); i++) {
				if (length(joint.get(i)) < length(subframes)) {
					subframes = joint.get(i);
					assignment = 8 + i;
				}
			}
		}

		BitWriter out = new BitWriter();
		out.write(0x3FFE, 14);
		out.write(0, 2);
		out.write(size == BLOCK ? 12 : 7, 4);
		out.write(audio.rate() == 44100 ? 9 : 10, 4);
		out.write(assignment, 4);
		out.write(bits == 16 ? 4 : 6, 3);
		out.write(0, 1);
		out.write(index, 8);
		if (size != BLOCK) out.write(size - 1, 16);
		out.write(out.crc(8, 0x07, 0), 8);

		for (BitWriter subframe : subframes) out.append(subframe);
		out.align();
		out.write(out.crc(16, 0x8005, 0), 16);
		return out.toByteArray();
	}

	/**
	 * Encodes one channel of a block in the smallest subframe.
	 *
	 * @param samples the samples
	 * @param bits    their size in bits
	 * @return the subframe
	 */
	private static BitWriter subframe(long[] samples, int bits) {
		boolean constant = true;
		for (long sample : samples) constant &= sample == samples[0];

		BitWriter best = new BitWriter();
		best.write(constant ? 0 : 1 << 1, 8);
		if (constant) {
			best.write(samples[0], bits);
			return best;
		}

		for (long sample : samples) best.write(sample, bits);

		for (int order = 0; order < FIXED.length && order < samples.length; order++) {
			BitWriter fixed = new BitWriter();
			fixed.write((8 + order) << 1, 8);
			for (int i = 0; i < order; i++) fixed.write(samples[i], bits);
			writeResidual(fixed, residual(samples, FIXED[order], 0), order);
			if (fixed.length() < best.length()) best = fixed;
		}

		if (samples.length > LPC_ORDER) {
			BitWriter linear = linearPrediction(samples, bits);
			if (linear.length() < best.length()) best = linear;
		}

		return best;
	}

	/**
	 * Encodes a channel by linear prediction: the predictor is found from the
	 * windowed autocorrelation by the Levinson-Durbin recursion.
	 *
	 * @param samples the samples, not all equal
	 * @param bits    their size in bits
	 * @return the subframe
	 */
	private static BitWriter linearPrediction(long[] samples, int bits) {
		double[] windowed = new double[samples.length];
		for (int i = 0; i < samples.length; i++) {
			windowed[i] = samples[i] * Math.sin(Math.PI * (i + 0.5) / samples.length);
		}

		double[] correlation = new double[LPC_ORDER + 1];
		for (int lag = 0; lag <= LPC_ORDER; lag++) {
			for (int i = lag; i < samples.length; i++) correlation[lag] += windowed[i] * windowed[i - lag];
		}

		double[] predictor = new double[LPC_ORDER];
		double error = correlation[0] * (1 + 1e-9);
		for (int order = 0; order < LPC_ORDER; order++) {
			double reflection = correlation[order + 1];
			for (int j = 0; j < order; j++) reflection -= predictor[j] * correlation[order - j];
			reflection /= error;

			double[] previous = predictor.clone();
			predictor[order] = reflection;
			for (int j = 0; j < order; j++) predictor[j] -= reflection * previous[order - 1 - j];
			error *= 1 - reflection * reflection;
		}

		double largest = 0;
		for (double coefficient : predictor) largest = Math.max(largest, Math.abs(coefficient));
		int shift = Math.max(0, Math.min(15, LPC_PRECISION - 2 - Math.getExponent(largest)));
		int limit = (1 << (LPC_PRECISION - 1)) - 1;
		int[] coefficients = new int[LPC_ORDER];
		for (int j = 0; j < LPC_ORDER; j++) {
			coefficients[j] = (int) Math.max(-limit, Math.min(limit, Math.rint(Math.scalb(predictor[j], shift))));
		}

		BitWriter out = new BitWriter();
		out.write((31 + LPC_ORDER) << 1, 8);
		for (int i = 0; i < LPC_ORDER; i++) out.write(samples[i], bits);
		out.write(LPC_PRECISION - 1, 4);
		out.write(shift, 5);
		for (int coefficient : coefficients) out.write(coefficient, LPC_PRECISION);
		writeResidual(out, residual(samples, coefficients, shift), LPC_ORDER);
		return out;
	}

	/**
	 * Returns what a predictor leaves of each sample.
	 *
	 * @param samples      the samples
	 * @param coefficients the predictor, nearest sample first
	 * @param shift        its quantisation shift
	 * @return the residual, zero for the samples before the predictor has its history
	 */
	private static long[] residual(long[] samples, int[] coefficients, int shift) {
		long[] out = new long[samples.length];
		for (int i = coefficients.length; i < samples.length; i++) {
			long sum = 0;
			for (int j = 0; j < coefficients.length; j++) sum += coefficients[j] * samples[i - 1 - j];
			out[i] = samples[i] - (sum >> shift);
		}
		return out;
	}

	/**
	 * Writes a Rice-coded residual with the partition order that is smallest.
	 *
	 * @param out      the subframe
	 * @param residual the residual of the whole block
	 * @param order    the number of leading samples that have none
	 */
	private static void writeResidual(BitWriter out, long[] residual, int order) {
		BitWriter best = null;

		for (int p = 0; p <= MAX_PARTITION_ORDER; p++) {
			int size = residual.length >> p;
			if (size << p != residual.length || size <= order) break;

			BitWriter coded = new BitWriter();
			// Coding method 1, whose Rice parameters have 5 bits
			coded.write(1, 2);
			coded.write(p, 4);
			for (int start = 0; start < residual.length; start += size) {
				writePartition(coded, residual, Math.max(start, order), start + size);
			}

			if (best == null || coded.length() < best.length()) best = coded;
		}

		out.append(best);
	}

	/**
	 * Writes one partition of a residual with its best Rice parameter.
	 *
	 * @param out      the residual
	 * @param residual the residual of the whole block
	 * @param start    the partition's first sample
	 * @param end      the index just past its last sample
	 */
	private static void writePartition(BitWriter out, long[] residual, int start, int end) {
		int parameter = 0;
		long smallest = Long.MAX_VALUE;
		for (int k = 0; k < 31; k++) {
			long length = (long) (end - start) * (k + 1);
			for (int i = start; i < end; i++) length += zigzag(residual[i]) >>> k;
			if (length < smallest) {
				smallest = length;
				parameter = k;
			}
		}

		out.write(parameter, 5);
		for (int i = start; i < end; i++) {
			long folded = zigzag(residual[i]);
			out.writeUnary(folded >>> parameter);
			out.write(folded, parameter);
		}
	}

	/**
	 * Folds a signed value into an unsigned one, small magnitudes first.
	 *
	 * @param value the value
	 * @return the folded value
	 */
	private static long zigzag(long value) {
		return (value << 1) ^ (value >> 63);
	}

	/**
	 * Returns the total length of a block's subframes.
	 *
	 * @param subframes the subframes
	 * @return their length in bits
	 */
	private static int length(List<BitWriter> subframes) {
		return subframes.stream().mapToInt(BitWriter::length).sum();
	}
}
