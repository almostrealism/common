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

import java.util.Arrays;

/**
 * Decodes the spectrum of one layer III granule: the Huffman-coded spectral
 * values, requantised by the gains of each channel's {@link Layer3GranuleInfo},
 * and the joint-stereo processing that turns the coded channels into left and
 * right.
 *
 * <p>Ported from the public-domain (CC0) minimp3 decoder by Lieff. The spectrum of both channels is held in one
 * array of 1152 values, the second channel starting at 576, the layout the
 * joint-stereo steps rely on.</p>
 */
final class Layer3Spectrum {
	/** Number of spectral values per channel in a granule. */
	static final int GRANULE = 576;

	/** x^(4/3) for x from 0 to 128. */
	private static final float[] POW43 = {
			0, 1, 2.519842f, 4.326749f, 6.349604f, 8.549880f, 10.902724f, 13.390518f, 16.000000f, 18.720754f,
			21.544347f, 24.463781f, 27.473142f, 30.567351f, 33.741992f, 36.993181f, 40.317474f, 43.711787f,
			47.173345f, 50.699631f, 54.288352f, 57.937408f, 61.644865f, 65.408941f, 69.227979f, 73.100443f,
			77.024898f, 81.000000f, 85.024491f, 89.097188f, 93.216975f, 97.382800f, 101.593667f, 105.848633f,
			110.146801f, 114.487321f, 118.869381f, 123.292209f, 127.755065f, 132.257246f, 136.798076f,
			141.376907f, 145.993119f, 150.646117f, 155.335327f, 160.060199f, 164.820202f, 169.614826f,
			174.443577f, 179.305980f, 184.201575f, 189.129918f, 194.090580f, 199.083145f, 204.107210f,
			209.162385f, 214.248292f, 219.364564f, 224.510845f, 229.686789f, 234.892058f, 240.126328f,
			245.389280f, 250.680604f, 256.000000f, 261.347174f, 266.721841f, 272.123723f, 277.552547f,
			283.008049f, 288.489971f, 293.998060f, 299.532071f, 305.091761f, 310.676898f, 316.287249f,
			321.922592f, 327.582707f, 333.267377f, 338.976394f, 344.709550f, 350.466646f, 356.247482f,
			362.051866f, 367.879608f, 373.730522f, 379.604427f, 385.501143f, 391.420496f, 397.362314f,
			403.326427f, 409.312672f, 415.320884f, 421.350905f, 427.402579f, 433.475750f, 439.570269f,
			445.685987f, 451.822757f, 457.980436f, 464.158883f, 470.357960f, 476.577530f, 482.817459f,
			489.077615f, 495.357868f, 501.658090f, 507.978156f, 514.317941f, 520.677324f, 527.056184f,
			533.454404f, 539.871867f, 546.308458f, 552.764065f, 559.238575f, 565.731879f, 572.243870f,
			578.774440f, 585.323483f, 591.890898f, 598.476581f, 605.080431f, 611.702349f, 618.342238f,
			625.000000f, 631.675540f, 638.368763f, 645.079578f };

	/** The Huffman code tables. */
	private final Layer3HuffmanTables tables = new Layer3HuffmanTables();

	/** The spectrum of both channels, the second starting at {@link #GRANULE}. */
	private final float[] spectrum = new float[2 * GRANULE];

	/**
	 * Returns the decoded spectrum.
	 *
	 * @return both channels, the second starting at {@link #GRANULE}; shared, not copied
	 */
	float[] spectrum() { return spectrum; }

	/**
	 * Decodes one granule of every channel of a frame into {@link #spectrum()}.
	 *
	 * @param header the frame header
	 * @param bits   the main data, positioned at the granule's first channel
	 * @param first  the side information of each channel in the frame's first granule
	 * @param info   the side information of each channel, which takes its scalefactors
	 */
	void decode(MpegHeader header, MpegBitReader bits, Layer3GranuleInfo[] first, Layer3GranuleInfo[] info) {
		Arrays.fill(spectrum, 0);

		for (int ch = 0; ch < header.channels(); ch++) {
			int limit = bits.position() + info[ch].getPart23Length();
			info[ch].readScalefactors(first[ch], header.isIntensity() && ch != 0, header.isMidSide(), bits);
			huffman(ch * GRANULE, bits, info[ch], limit);
		}

		if (header.isIntensity()) {
			intensityStereo(info[0], info[1], header.isMidSide());
		} else if (header.isMidSide()) {
			midSide(0, GRANULE);
		}
	}

	/**
	 * Returns x^(4/3) for a non-negative quantised value, by table below 129 and
	 * by a second-order expansion around a table entry above it.
	 *
	 * @param x the value
	 * @return x^(4/3)
	 */
	private static float pow43(int x) {
		if (x < 129) return POW43[x];

		int mult = 256;
		if (x < 1024) {
			mult = 16;
			x <<= 3;
		}

		int sign = 2 * x & 64;
		float frac = (float) ((x & 63) - sign) / ((x & ~63) + sign);
		return POW43[(x + sign) >> 6] * (1.f + frac * ((4.f / 3) + frac * (2.f / 9))) * mult;
	}

	/**
	 * Decodes the Huffman-coded spectral values of one channel and requantises
	 * them by the scalefactor gains, leaving the reader at the end of the
	 * channel's data.
	 *
	 * @param dst   the index in {@link #spectrum} of the channel's first value
	 * @param bits  the main data
	 * @param gr    the channel's side information
	 * @param limit the bit position where the channel's data ends
	 */
	private void huffman(int dst, MpegBitReader bits, Layer3GranuleInfo gr, int limit) {
		int band = 0;
		float one = 0;
		int region = 0;
		int bigValues = gr.getBigValues();

		while (bigValues > 0 && bits.position() <= limit) {
			int table = gr.getTableSelect(region);
			int bandCount = gr.getRegionCount(region++);
			int linbits = tables.linbits(table);
			int np;

			do {
				np = gr.getBandWidth(band) / 2;
				one = gr.getGain(band++);

				for (int pairs = Math.min(bigValues, np); pairs > 0 && bits.position() <= limit; pairs--) {
					int pair = tables.decodePair(table, bits);

					for (int j = 0; j < 2; j++, dst++, pair >>= 4) {
						int value = pair & 0x0F;
						if (value == 15 && linbits != 0) {
							value += bits.peek(linbits);
							bits.skip(linbits);
						}

						if (value != 0) spectrum[dst] = bits.signed(one * pow43(value));
					}
				}
			} while ((bigValues -= np) > 0 && --bandCount >= 0);
		}

		int np = 1 - bigValues;

		quadruples:
		for (;; dst += 4) {
			int flags = tables.decodeQuadruple(gr.getCount1Table(), bits);
			if (bits.position() > limit) break;

			for (int half = 0; half < 2; half++) {
				if (--np == 0) {
					np = gr.getBandWidth(band) / 2;
					if (np == 0) break quadruples;
					one = gr.getGain(band++);
				}

				for (int i = 2 * half; i < 2 * half + 2; i++) {
					if ((flags & (8 >> i)) != 0) spectrum[dst + i] = bits.signed(one);
				}
			}
		}

		bits.seek(limit);
	}

	/**
	 * Converts mid/side coding to left and right over a range of values.
	 *
	 * @param left  the index of the first left (mid) value
	 * @param count the number of values
	 */
	private void midSide(int left, int count) {
		for (int i = left; i < left + count; i++) {
			float a = spectrum[i];
			float b = spectrum[i + GRANULE];
			spectrum[i] = a + b;
			spectrum[i + GRANULE] = a - b;
		}
	}

	/**
	 * Applies intensity stereo: above the highest band in which the right
	 * channel carries values, each band of the left channel is split between
	 * the channels by the right channel's intensity position. Each window of short
	 * blocks has a highest band of its own. Bands below that, or with an illegal
	 * position, get mid/side processing if it is on.
	 *
	 * @param left    the side information of the left channel
	 * @param right   the side information of the right channel
	 * @param midSide whether mid/side coding is on
	 */
	private void intensityStereo(Layer3GranuleInfo left, Layer3GranuleInfo right, boolean midSide) {
		int[] maxBand = topBands(left);
		int highest = Math.max(Math.max(maxBand[0], maxBand[1]), maxBand[2]);
		int firstShort = left.getFirstShortBand();
		right.completeIntensityPositions(maxBand);
		int start = 0;

		for (int i = 0; left.getBandWidth(i) != 0; i++) {
			int width = left.getBandWidth(i);
			int top = i < firstShort ? highest : maxBand[(i - firstShort) % 3];

			if (i > top && right.hasIntensityPosition(i)) {
				float s = midSide ? 1.41421356f : 1;
				float gainLeft = right.getIntensityGain(i, false) * s;
				float gainRight = right.getIntensityGain(i, true) * s;
				for (int j = start; j < start + width; j++) {
					spectrum[j + GRANULE] = spectrum[j] * gainRight;
					spectrum[j] = spectrum[j] * gainLeft;
				}
			} else if (midSide) {
				midSide(start, width);
			}

			start += width;
		}
	}

	/**
	 * Finds, for each of the three short windows, the highest band in which the
	 * right channel has a non-zero value. A long band counts for every window.
	 *
	 * @param gr the side information that gives the bands
	 * @return the highest such band per window, or -1 where there is none
	 */
	private int[] topBands(Layer3GranuleInfo gr) {
		int[] maxBand = { -1, -1, -1 };
		int right = GRANULE;

		for (int i = 0; i < gr.getBandCount(); i++) {
			int width = gr.getBandWidth(i);

			for (int k = 0; k < width; k += 2) {
				if (spectrum[right + k] != 0 || spectrum[right + k + 1] != 0) {
					if (i < gr.getFirstShortBand()) {
						Arrays.fill(maxBand, i);
					} else {
						maxBand[(i - gr.getFirstShortBand()) % 3] = i;
					}

					break;
				}
			}

			right += width;
		}

		return maxBand;
	}
}
