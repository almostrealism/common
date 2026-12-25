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
 * Decodes the spectrum of one layer III granule of a low-sampling-frequency
 * (MPEG-2 or MPEG-2.5) frame: the scalefactors, the Huffman-coded spectral
 * values requantised by them, and the joint-stereo processing that turns the
 * coded channels into left and right.
 *
 * <p>Ported from the public-domain (CC0) minimp3 decoder by Lieff, restricted to
 * the low-sampling-frequency case. The spectrum of both channels is held in one
 * array of 1152 values, the second channel starting at 576, the layout the
 * joint-stereo steps rely on.</p>
 */
final class Layer3Spectrum {
	/** Number of spectral values per channel in a granule. */
	static final int GRANULE = 576;

	/** Dequantiser output scaling exponent (in quarter steps of the scalefactor exponent). */
	private static final int BITS_DEQUANTIZER_OUT = -1;

	/** Largest exponent of a scalefactor gain, rounded up to a multiple of 4. */
	private static final int MAX_SCFI = (255 + BITS_DEQUANTIZER_OUT * 4 - 210 + 3) & ~3;

	/** Fractional powers of 2 by quarter steps, used by {@link #ldexpQ2(float, int)}. */
	private static final float[] EXPFRAC = { 9.31322575e-10f, 7.83145814e-10f, 6.58544508e-10f, 5.53767716e-10f };

	/**
	 * Numbers of scalefactors in each of four partitions, in groups of four:
	 * the first group is unused here, then three groups for the non-intensity
	 * coding and three for the intensity-coded right channel; one row each for
	 * long, mixed and short blocks.
	 */
	private static final int[][] SCF_PARTITIONS = {
			{ 6, 5, 5, 5, 6, 5, 5, 5, 6, 5, 7, 3, 11, 10, 0, 0, 7, 7, 7, 0, 6, 6, 6, 3, 8, 8, 5, 0 },
			{ 8, 9, 6, 12, 6, 9, 9, 9, 6, 9, 12, 6, 15, 18, 0, 0, 6, 15, 12, 0, 6, 12, 9, 6, 6, 18, 9, 0 },
			{ 9, 9, 6, 12, 9, 9, 9, 9, 9, 9, 12, 6, 18, 18, 0, 0, 12, 12, 12, 0, 12, 9, 9, 6, 15, 12, 9, 0 } };

	/** Moduli that split {@code scalefac_compress} into four scalefactor bit widths. */
	private static final int[] SCF_MODULI = { 5, 5, 4, 4, 5, 5, 4, 1, 4, 3, 1, 1, 5, 6, 6, 1, 4, 4, 4, 1, 4, 3, 1, 1 };

	/** Pre-emphasis added to long-block scalefactors 11 to 20 when {@code preflag} is set. */
	private static final int[] PREAMP = { 1, 1, 1, 1, 2, 2, 3, 3, 3, 2 };

	/** x^(4/3) for x from -15 to 128 (index {@code 16 + x}; entry 0 unused). */
	private static final float[] POW43 = {
			0, -1, -2.519842f, -4.326749f, -6.349604f, -8.549880f, -10.902724f, -13.390518f, -16.000000f,
			-18.720754f, -21.544347f, -24.463781f, -27.473142f, -30.567351f, -33.741992f, -36.993181f,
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

	/** The spectrum of both channels, the second starting at {@link #GRANULE}. */
	private final float[] spectrum = new float[2 * GRANULE];

	/** The scalefactor gains of the channel being decoded, one per band. */
	private final float[] gains = new float[40];

	/** The integer scalefactors of the channel being decoded. */
	private final int[] scalefactors = new int[40];

	/**
	 * Intensity positions of each channel by band, 255 where none is coded; the
	 * right channel's drive intensity stereo.
	 */
	private final int[][] intensity = new int[2][39];

	/** The Huffman bit cache: the next bits of the stream, most significant first. */
	private int cache;

	/** Bits consumed from {@link #cache} beyond the bytes loaded, minus 8 (negative when a byte may be loaded). */
	private int shift;

	/** Index of the next byte to load into {@link #cache}. */
	private int next;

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
	 * @param info   the side information of each channel
	 */
	void decode(int header, MpegBitReader bits, Layer3GranuleInfo[] info) {
		int channels = MpegHeader.channels(header);
		Arrays.fill(spectrum, 0);
		for (int[] positions : intensity) Arrays.fill(positions, 0);

		for (int ch = 0; ch < channels; ch++) {
			int limit = bits.position() + info[ch].part23Length;
			decodeScalefactors(header, intensity[ch], bits, info[ch], ch);
			huffman(ch * GRANULE, bits, info[ch], limit);
		}

		if (MpegHeader.isIntensity(header)) {
			intensityStereo(intensity[1], info, header);
		} else if (MpegHeader.isMidSide(header)) {
			midSide(0, GRANULE);
		}
	}

	/**
	 * Reads the scalefactors of one channel and converts them, with the global
	 * gain and any subblock gain or pre-emphasis, to a gain per band.
	 *
	 * @param header   the frame header
	 * @param istPos   receives the channel's intensity positions
	 * @param bits     the main data
	 * @param gr       the channel's side information
	 * @param ch       the channel
	 */
	private void decodeScalefactors(int header, int[] istPos, MpegBitReader bits, Layer3GranuleInfo gr, int ch) {
		int[] partition = SCF_PARTITIONS[(gr.shortBands != 0 ? 1 : 0) + (gr.longBands == 0 ? 1 : 0)];
		int[] sizes = new int[4];
		int shiftScf = gr.scalefacScale + 1;

		int ist = MpegHeader.isIntensity(header) && ch != 0 ? 1 : 0;
		int sfc = gr.scalefacCompress >> ist;
		int k = ist * 3 * 4;
		while (sfc >= 0) {
			int modprod = 1;
			for (int i = 3; i >= 0; i--) {
				sizes[i] = sfc / modprod % SCF_MODULI[k + i];
				modprod *= SCF_MODULI[k + i];
			}

			sfc -= modprod;
			k += 4;
		}

		readScalefactors(istPos, sizes, partition, k, bits);

		if (gr.shortBands != 0) {
			int sh = 3 - shiftScf;
			for (int i = 0; i < gr.shortBands; i += 3) {
				scalefactors[gr.longBands + i] += gr.subblockGain[0] << sh;
				scalefactors[gr.longBands + i + 1] += gr.subblockGain[1] << sh;
				scalefactors[gr.longBands + i + 2] += gr.subblockGain[2] << sh;
			}
		} else if (gr.preflag) {
			for (int i = 0; i < PREAMP.length; i++) scalefactors[11 + i] += PREAMP[i];
		}

		int gainExp = gr.globalGain + BITS_DEQUANTIZER_OUT * 4 - 210 - (MpegHeader.isMidSide(header) ? 2 : 0);
		float gain = ldexpQ2(1 << (MAX_SCFI / 4), MAX_SCFI - gainExp);
		for (int i = 0; i < gr.longBands + gr.shortBands; i++) {
			gains[i] = ldexpQ2(gain, scalefactors[i] << shiftScf);
		}
	}

	/**
	 * Reads the scalefactors of up to four partitions. A scalefactor at the
	 * largest value of its width marks an illegal intensity position (255).
	 *
	 * @param istPos    receives the intensity positions
	 * @param sizes     the bit width of each partition
	 * @param counts    the table of scalefactor counts
	 * @param offset    the index in {@code counts} of the first partition's count
	 * @param bits      the main data
	 */
	private void readScalefactors(int[] istPos, int[] sizes, int[] counts, int offset, MpegBitReader bits) {
		int index = 0;

		for (int i = 0; i < 4 && counts[offset + i] != 0; i++) {
			int count = counts[offset + i];
			int width = sizes[i];

			if (width == 0) {
				Arrays.fill(scalefactors, index, index + count, 0);
				Arrays.fill(istPos, index, index + count, 0);
			} else {
				int max = (1 << width) - 1;
				for (int j = 0; j < count; j++) {
					int s = bits.bits(width);
					istPos[index + j] = s == max ? 255 : s;
					scalefactors[index + j] = s;
				}
			}

			index += count;
		}

		scalefactors[index] = 0;
		scalefactors[index + 1] = 0;
		scalefactors[index + 2] = 0;
	}

	/**
	 * Multiplies by a power of 2 given in quarter steps, {@code y * 2^(-exp/4)}
	 * up to the fixed scaling of {@link #EXPFRAC}.
	 *
	 * @param y   the value
	 * @param exp the exponent in quarter steps, at least 0
	 * @return the scaled value
	 */
	static float ldexpQ2(float y, int exp) {
		int e;
		do {
			e = Math.min(30 * 4, exp);
			y *= EXPFRAC[e & 3] * (float) ((1 << 30) >>> (e >> 2));
		} while ((exp -= e) > 0);
		return y;
	}

	/**
	 * Returns x^(4/3) for a non-negative quantised value, by table below 129 and
	 * by a second-order expansion around a table entry above it.
	 *
	 * @param x the value
	 * @return x^(4/3)
	 */
	private static float pow43(int x) {
		if (x < 129) return POW43[16 + x];

		int mult = 256;
		if (x < 1024) {
			mult = 16;
			x <<= 3;
		}

		int sign = 2 * x & 64;
		float frac = (float) ((x & 63) - sign) / ((x & ~63) + sign);
		return POW43[16 + ((x + sign) >> 6)] * (1.f + frac * ((4.f / 3) + frac * (2.f / 9))) * mult;
	}

	/**
	 * Returns the next {@code n} bits of the cache without consuming them.
	 *
	 * @param n the number of bits, 1 to 31
	 * @return the bits
	 */
	private int peek(int n) {
		return cache >>> (32 - n);
	}

	/**
	 * Consumes bits from the cache.
	 *
	 * @param n the number of bits
	 */
	private void flush(int n) {
		cache <<= n;
		shift += n;
	}

	/**
	 * Loads whole bytes into the cache while there is room, reading zeros past
	 * the end of the data.
	 *
	 * @param buffer the bytes
	 * @param end    the index just past the last byte of the data
	 */
	private void refill(byte[] buffer, int end) {
		while (shift >= 0 && next < end) {
			cache |= (buffer[next++] & 0xFF) << shift;
			shift -= 8;
		}
	}

	/**
	 * Returns the bit position of the cache in the main data.
	 *
	 * @param base the index of the main data's first byte
	 * @return the position of the next unconsumed bit, from the main data's start
	 */
	private int position(int base) {
		return (next - base) * 8 - 24 + shift;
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
		byte[] buffer = bits.buffer();
		int base = bits.offset();
		int end = base + bits.limit() / 8;
		int pos = bits.position();
		int[] sfb = gr.sfbWidths;
		int sfbIndex = 0;
		int scfIndex = 0;
		float one = 0;
		int region = 0;
		int bigValues = gr.bigValues;

		next = base + pos / 8;
		cache = 0;
		for (int i = 0; i < 4; i++) cache = (cache << 8) | (next + i < end ? buffer[next + i] & 0xFF : 0);
		cache <<= pos & 7;
		shift = (pos & 7) - 8;
		next += 4;

		while (bigValues > 0 && position(base) <= limit) {
			int table = gr.tableSelect[region];
			int sfbCount = gr.regionCount[region++];
			int codebook = Layer3HuffmanTables.TABLE_OFFSETS[table];
			int linbits = Layer3HuffmanTables.LINBITS[table];
			int np;

			do {
				np = sfb[sfbIndex++] / 2;
				int pairs = Math.min(bigValues, np);
				one = gains[scfIndex++];

				do {
					int w = 5;
					int leaf = Layer3HuffmanTables.TABLES[codebook + peek(w)];
					if (position(base) > limit) break;

					while (leaf < 0) {
						flush(w);
						w = leaf & 7;
						leaf = Layer3HuffmanTables.TABLES[codebook + peek(w) - (leaf >> 3)];
					}

					flush(leaf >> 8);

					for (int j = 0; j < 2; j++, dst++, leaf >>= 4) {
						int lsb = leaf & 0x0F;
						if (linbits != 0 && lsb == 15) {
							lsb += peek(linbits);
							flush(linbits);
							refill(buffer, end);
							spectrum[dst] = one * pow43(lsb) * (cache < 0 ? -1 : 1);
						} else {
							spectrum[dst] = POW43[16 + lsb - 16 * (cache >>> 31)] * one;
						}

						flush(lsb != 0 ? 1 : 0);
					}

					refill(buffer, end);
				} while (--pairs != 0);
			} while ((bigValues -= np) > 0 && --sfbCount >= 0);
		}

		int[] count1 = gr.count1Table != 0 ? Layer3HuffmanTables.COUNT1_B : Layer3HuffmanTables.COUNT1_A;
		int np = 1 - bigValues;

		quadruples:
		for (;; dst += 4) {
			int leaf = count1[peek(4)];
			if ((leaf & 8) == 0) {
				leaf = count1[(leaf >> 3) + ((cache << 4) >>> (32 - (leaf & 3)))];
			}

			flush(leaf & 7);
			if (position(base) > limit) break;

			for (int half = 0; half < 2; half++) {
				if (--np == 0) {
					np = sfb[sfbIndex++] / 2;
					if (np == 0) break quadruples;
					one = gains[scfIndex++];
				}

				for (int s = 2 * half; s < 2 * half + 2; s++) {
					if ((leaf & (128 >> s)) != 0) {
						spectrum[dst + s] = cache < 0 ? -one : one;
						flush(1);
					}
				}
			}

			refill(buffer, end);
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
	 * the channels by the right channel's intensity position. Bands below that,
	 * or with an illegal position, get mid/side processing if it is on.
	 *
	 * @param istPos the right channel's intensity positions
	 * @param info   the side information of both channels
	 * @param header the frame header
	 */
	private void intensityStereo(int[] istPos, Layer3GranuleInfo[] info, int header) {
		Layer3GranuleInfo gr = info[0];
		int bands = gr.longBands + gr.shortBands;
		int blocks = gr.shortBands != 0 ? 3 : 1;
		int[] maxBand = topBands(gr.sfbWidths, bands);

		if (gr.longBands != 0) {
			int max = Math.max(Math.max(maxBand[0], maxBand[1]), maxBand[2]);
			Arrays.fill(maxBand, max);
		}

		for (int i = 0; i < blocks; i++) {
			int top = bands - blocks + i;
			int prev = top - blocks;
			istPos[top] = maxBand[i] >= prev ? 0 : istPos[prev];
		}

		int mpeg2Shift = info[1].scalefacCompress & 1;
		int[] sfb = gr.sfbWidths;
		int left = 0;

		for (int i = 0; sfb[i] != 0; i++) {
			int ipos = istPos[i];
			if (i > maxBand[i % 3] && ipos < 64) {
				float s = MpegHeader.isMidSide(header) ? 1.41421356f : 1;
				float kl = 1;
				float kr = ldexpQ2(1, (ipos + 1) >> 1 << mpeg2Shift);
				if ((ipos & 1) != 0) {
					kl = kr;
					kr = 1;
				}

				float gainLeft = kl * s;
				float gainRight = kr * s;
				for (int j = left; j < left + sfb[i]; j++) {
					spectrum[j + GRANULE] = spectrum[j] * gainRight;
					spectrum[j] = spectrum[j] * gainLeft;
				}
			} else if (MpegHeader.isMidSide(header)) {
				midSide(left, sfb[i]);
			}

			left += sfb[i];
		}
	}

	/**
	 * Finds, for each of the three short windows (or for every band, when
	 * long), the highest band in which the right channel has a non-zero value.
	 *
	 * @param sfb   the band widths
	 * @param bands the number of bands
	 * @return the highest such band per window, or -1 where there is none
	 */
	private int[] topBands(int[] sfb, int bands) {
		int[] maxBand = { -1, -1, -1 };
		int right = GRANULE;

		for (int i = 0; i < bands; i++) {
			for (int k = 0; k < sfb[i]; k += 2) {
				if (spectrum[right + k] != 0 || spectrum[right + k + 1] != 0) {
					maxBand[i % 3] = i;
					break;
				}
			}

			right += sfb[i];
		}

		return maxBand;
	}
}
