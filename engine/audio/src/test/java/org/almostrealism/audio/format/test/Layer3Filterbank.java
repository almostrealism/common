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

import java.util.List;

/**
 * The hybrid filterbank of layer III in both directions, written from the
 * defining sums of the standard in double precision: a 32-band polyphase
 * filterbank, and an MDCT of each band with alias reduction.
 *
 * <p>It shares nothing with the module's decoder, which uses fast factored
 * transforms in single precision, so its synthesis is an independent reference
 * for that decoder; {@link Layer3EncoderTest} holds it to a third-party one.</p>
 */
final class Layer3Filterbank {
	/** Number of subbands. */
	private static final int BANDS = 32;

	/** Number of samples of each subband in a granule. */
	private static final int SLOTS = 18;

	/** Coefficients the alias-reduction butterflies are defined by. */
	private static final double[] ALIAS = { -0.6, -0.535, -0.33, -0.185, -0.095, -0.041, -0.0142, -0.0037 };

	/** First half and centre of the 512-point synthesis window, times 65536. */
	private static final int[] HALF_WINDOW = {
			0, -1, -1, -1, -1, -1, -1, -2, -2, -2, -2, -3, -3, -4, -4, -5,
			-5, -6, -7, -7, -8, -9, -10, -11, -13, -14, -16, -17, -19, -21, -24, -26,
			-29, -31, -35, -38, -41, -45, -49, -53, -58, -63, -68, -73, -79, -85, -91, -97,
			-104, -111, -117, -125, -132, -139, -147, -154, -161, -169, -176, -183, -190, -196, -202, -208,
			213, 218, 222, 225, 227, 228, 228, 227, 224, 221, 215, 208, 200, 189, 177, 163,
			146, 127, 106, 83, 57, 29, -2, -36, -72, -111, -153, -197, -244, -294, -347, -401,
			-459, -519, -581, -645, -711, -779, -848, -919, -991, -1064, -1137, -1210, -1283, -1356, -1428, -1498,
			-1567, -1634, -1698, -1759, -1817, -1870, -1919, -1962, -2001, -2032, -2057, -2075, -2085, -2087, -2080, -2063,
			2037, 2000, 1952, 1893, 1822, 1739, 1644, 1535, 1414, 1280, 1131, 970, 794, 605, 402, 185,
			-45, -288, -545, -814, -1095, -1388, -1692, -2006, -2330, -2663, -3004, -3351, -3705, -4063, -4425, -4788,
			-5153, -5517, -5879, -6237, -6589, -6935, -7271, -7597, -7910, -8209, -8491, -8755, -8998, -9219, -9416, -9585,
			-9727, -9838, -9916, -9959, -9966, -9935, -9863, -9750, -9592, -9389, -9139, -8840, -8492, -8092, -7640, -7134,
			6574, 5959, 5288, 4561, 3776, 2935, 2037, 1082, 70, -998, -2122, -3300, -4533, -5818, -7154, -8540,
			-9975, -11455, -12980, -14548, -16155, -17799, -19478, -21189, -22929, -24694, -26482, -28289, -30112, -31947,
			-33791, -35640,
			-37489, -39336, -41176, -43006, -44821, -46617, -48390, -50137, -51853, -53534, -55178, -56778, -58333, -59838,
			-61289, -62684,
			-64019, -65290, -66494, -67629, -68692, -69679, -70590, -71420, -72169, -72835, -73415, -73908, -74313, -74630,
			-74856, -74992,
			75038 };

	/** The synthesis window; the analysis window is a 32nd of it. */
	private static final double[] WINDOW = new double[512];

	static {
		for (int i = 0; i < HALF_WINDOW.length; i++) {
			WINDOW[i] = HALF_WINDOW[i] / 65536.0;
			// The window is symmetric but for the alternating signs of its 64-point segments
			if (i > 0) WINDOW[512 - i] = i % 64 == 0 ? WINDOW[i] : -WINDOW[i];
		}
	}

	/** Not instantiable. */
	private Layer3Filterbank() { }

	/**
	 * Splits a signal into subbands, with every odd sample of every odd subband
	 * negated as the MDCT expects.
	 *
	 * @param samples the signal, taken as zero outside its length
	 * @param delay   the number of zeros to put before it
	 * @param slots   the number of samples to produce for each subband
	 * @return the subband samples, indexed {@code [slot][subband]}
	 */
	static double[][] analyze(double[] samples, int delay, int slots) {
		double[][] out = new double[slots][BANDS];

		for (int t = 0; t < slots; t++) {
			double[] folded = new double[64];
			for (int i = 0; i < WINDOW.length; i++) {
				int index = BANDS * t + BANDS - 1 - i - delay;
				if (index >= 0 && index < samples.length) folded[i % 64] += samples[index] * WINDOW[i] / BANDS;
			}

			for (int band = 0; band < BANDS; band++) {
				double sum = 0;
				for (int i = 0; i < 64; i++) sum += folded[i] * Math.cos((2 * band + 1) * (i - 16) * Math.PI / 64);
				out[t][band] = (t & band & 1) == 0 ? sum : -sum;
			}
		}

		return out;
	}

	/**
	 * Transforms a granule of subband samples and the one before it to a spectrum.
	 *
	 * @param subbands  the subband samples from {@link #analyze(double[], int, int)}
	 * @param granule   the granule's index
	 * @param blockType its block type, which is not mixed
	 * @return the spectrum, laid out as {@link Layer3Granule} describes
	 */
	static double[] forward(double[][] subbands, int granule, int blockType) {
		double[] spectrum = new double[Layer3Format.GRANULE];
		double[] block = new double[2 * SLOTS];

		for (int band = 0; band < BANDS; band++) {
			for (int i = 0; i < block.length; i++) {
				int slot = (granule - 1) * SLOTS + i;
				block[i] = slot < 0 ? 0 : subbands[slot][band];
			}

			if (blockType == Layer3Format.SHORT) {
				for (int w = 0; w < 3; w++) {
					for (int k = 0; k < 6; k++) {
						double sum = 0;
						for (int i = 0; i < 12; i++) {
							sum += block[6 + 6 * w + i] * window(blockType, i) * basis(12, i, k);
						}
						spectrum[192 * w + 6 * band + k] = sum / 3;
					}
				}
			} else {
				for (int k = 0; k < SLOTS; k++) {
					double sum = 0;
					for (int i = 0; i < 36; i++) sum += block[i] * window(blockType, i) * basis(36, i, k);
					spectrum[SLOTS * band + k] = sum / 9;
				}
			}
		}

		if (blockType != Layer3Format.SHORT) butterflies(spectrum, spectrum.length, 1);
		return spectrum;
	}

	/**
	 * Synthesises one channel of a stream.
	 *
	 * @param format     the stream's format, which sets the long part of mixed blocks
	 * @param spectra    the spectrum of every granule
	 * @param blockTypes the block type of every granule
	 * @return 576 samples per granule
	 */
	static double[] synthesize(Layer3Format format, List<double[]> spectra, List<Integer> blockTypes) {
		double[][] subbands = new double[(spectra.size() + 1) * SLOTS][BANDS];
		for (int g = 0; g < spectra.size(); g++) {
			int blockType = blockTypes.get(g);
			inverse(spectra.get(g).clone(), blockType, format.longLines(blockType), subbands, g * SLOTS);
		}

		double[] out = new double[spectra.size() * Layer3Format.GRANULE];
		double[][] history = new double[16][64];

		for (int t = 0; t < spectra.size() * SLOTS; t++) {
			double[] vector = history[t % 16];
			for (int i = 0; i < 64; i++) {
				vector[i] = 0;
				for (int band = 0; band < BANDS; band++) {
					double sample = (t & band & 1) == 0 ? subbands[t][band] : -subbands[t][band];
					vector[i] += sample * Math.cos((16 + i) * (2 * band + 1) * Math.PI / 64);
				}
			}

			for (int j = 0; j < BANDS; j++) {
				double sum = 0;
				for (int i = 0; i < 8; i++) {
					sum += history[(t - 2 * i + 16) % 16][j] * WINDOW[64 * i + j];
					sum += history[(t - 2 * i + 15) % 16][32 + j] * WINDOW[64 * i + 32 + j];
				}
				out[BANDS * t + j] = sum;
			}
		}

		return out;
	}

	/**
	 * Adds the inverse transform of a spectrum to the subband samples it overlaps.
	 *
	 * @param spectrum  the spectrum, modified
	 * @param blockType the block type
	 * @param longLines the number of lines in a long block, below any short ones
	 * @param subbands  the subband samples, indexed {@code [slot][subband]}
	 * @param start     the first of the 36 slots the granule covers
	 */
	private static void inverse(double[] spectrum, int blockType, int longLines, double[][] subbands, int start) {
		butterflies(spectrum, longLines, -1);
		int windowLines = (spectrum.length - longLines) / 3;

		for (int band = 0; band < BANDS; band++) {
			if (SLOTS * band >= longLines) {
				int first = longLines + 6 * band - longLines / 3;
				for (int w = 0; w < 3; w++) {
					for (int i = 0; i < 12; i++) {
						double sum = 0;
						for (int k = 0; k < 6; k++) sum += spectrum[windowLines * w + first + k] * basis(12, i, k);
						subbands[start + 6 + 6 * w + i][band] += sum * window(Layer3Format.SHORT, i);
					}
				}
			} else {
				// The long part of a mixed block has the window of a normal long block
				int type = blockType == Layer3Format.MIXED ? 0 : blockType;
				for (int i = 0; i < 36; i++) {
					double sum = 0;
					for (int k = 0; k < SLOTS; k++) sum += spectrum[SLOTS * band + k] * basis(36, i, k);
					subbands[start + i][band] += sum * window(type, i);
				}
			}
		}
	}

	/**
	 * Applies the alias-reduction butterflies between adjacent subbands, or undoes them.
	 *
	 * @param spectrum  the spectrum
	 * @param longLines the number of lines in a long block, the only ones affected
	 * @param direction 1 to encode, -1 to decode
	 */
	private static void butterflies(double[] spectrum, int longLines, int direction) {
		for (int edge = SLOTS; edge < longLines; edge += SLOTS) {
			for (int i = 0; i < ALIAS.length; i++) {
				double cs = 1 / Math.sqrt(1 + ALIAS[i] * ALIAS[i]);
				double ca = direction * ALIAS[i] * cs;
				double below = spectrum[edge - 1 - i];
				double above = spectrum[edge + i];
				spectrum[edge - 1 - i] = below * cs + above * ca;
				spectrum[edge + i] = above * cs - below * ca;
			}
		}
	}

	/**
	 * Returns a value of an MDCT basis function.
	 *
	 * @param size the number of samples in a block
	 * @param i    the sample
	 * @param k    the coefficient
	 * @return the value
	 */
	private static double basis(int size, int i, int k) {
		return Math.cos(Math.PI / (2 * size) * (2 * i + 1 + size / 2) * (2 * k + 1));
	}

	/**
	 * Returns a value of the window of a block type.
	 *
	 * @param blockType the block type
	 * @param i         the sample, below 12 for a short block and 36 for any other
	 * @return the value
	 */
	private static double window(int blockType, int i) {
		if (blockType == Layer3Format.SHORT) return Math.sin(Math.PI / 12 * (i + 0.5));

		int position = blockType == 3 ? 35 - i : i;
		if (blockType == 0 || position < 18) return Math.sin(Math.PI / 36 * (i + 0.5));
		if (position < 24) return 1;
		return position < 30 ? Math.sin(Math.PI / 12 * (position - 18 + 0.5)) : 0;
	}
}
