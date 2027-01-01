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
 * The side information of one channel of one layer III granule, with the
 * scalefactors it describes: what is needed to decode and synthesise the
 * channel's spectral values.
 *
 * <p>Ported from the public-domain (CC0) minimp3 decoder by Lieff. The versions of
 * MPEG audio differ here and nowhere later in the decoding: MPEG-1 has a 4-bit
 * {@code scalefac_compress}, an explicit pre-emphasis flag, seven intensity
 * positions, and a second granule in each frame that may reuse scalefactors of
 * the first. MPEG-2 and MPEG-2.5 (low sampling frequencies) have a 9-bit
 * {@code scalefac_compress} that also implies the pre-emphasis, and finer
 * intensity positions.</p>
 *
 * <p>The layout of a mixed block follows from those of the other blocks, so it has
 * no table: the long bands below the first short band used, then the short bands.
 * Unlike minimp3, that gives 8 kHz six long bands of 12 values, as its scalefactor
 * counts require, and in MPEG-2 and MPEG-2.5 ends the first Huffman region of a
 * mixed block with its long bands.</p>
 */
final class Layer3GranuleInfo {
	/** Block type of the long block that begins a run of short blocks. */
	private static final int START_BLOCK_TYPE = 1;

	/** Block type of a granule of three short blocks. */
	private static final int SHORT_BLOCK_TYPE = 2;

	/** Block type of the long block that ends a run of short blocks. */
	private static final int STOP_BLOCK_TYPE = 3;

	/** Row of the scalefactor band tables for a sample rate of 8 kHz. */
	private static final int RATE_ROW_8K = 1;

	/** Bands of a short block, counting each window, that a mixed block has long bands in place of. */
	private static final int MIXED_REPLACED_BANDS = 9;

	/**
	 * Widths of the long-block scalefactor bands, terminated by 0, indexed by
	 * the rate row (see {@link #rateRow(MpegHeader)}).
	 */
	private static final int[][] SFB_LONG = {
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 20, 24, 28, 32, 38, 46, 52, 60, 68, 58, 54, 0 },
			{ 12, 12, 12, 12, 12, 12, 16, 20, 24, 28, 32, 40, 48, 56, 64, 76, 90, 2, 2, 2, 2, 2, 0 },
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 20, 24, 28, 32, 38, 46, 52, 60, 68, 58, 54, 0 },
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 18, 22, 26, 32, 38, 46, 54, 62, 70, 76, 36, 0 },
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 20, 24, 28, 32, 38, 46, 52, 60, 68, 58, 54, 0 },
			{ 4, 4, 4, 4, 4, 4, 6, 6, 8, 8, 10, 12, 16, 20, 24, 28, 34, 42, 50, 54, 76, 158, 0 },
			{ 4, 4, 4, 4, 4, 4, 6, 6, 6, 8, 10, 12, 16, 18, 22, 28, 34, 40, 46, 54, 54, 192, 0 },
			{ 4, 4, 4, 4, 4, 4, 6, 6, 8, 10, 12, 16, 20, 24, 30, 38, 46, 56, 68, 84, 102, 26, 0 } };

	/** Widths of the short-block scalefactor bands (three windows each), by rate row. */
	private static final int[][] SFB_SHORT = {
			{ 4, 4, 4, 4, 4, 4, 4, 4, 4, 6, 6, 6, 8, 8, 8, 10, 10, 10, 12, 12, 12, 14, 14, 14,
					18, 18, 18, 24, 24, 24, 30, 30, 30, 40, 40, 40, 18, 18, 18, 0 },
			{ 8, 8, 8, 8, 8, 8, 8, 8, 8, 12, 12, 12, 16, 16, 16, 20, 20, 20, 24, 24, 24, 28, 28, 28,
					36, 36, 36, 2, 2, 2, 2, 2, 2, 2, 2, 2, 26, 26, 26, 0 },
			{ 4, 4, 4, 4, 4, 4, 4, 4, 4, 6, 6, 6, 6, 6, 6, 8, 8, 8, 10, 10, 10, 14, 14, 14,
					18, 18, 18, 26, 26, 26, 32, 32, 32, 42, 42, 42, 18, 18, 18, 0 },
			{ 4, 4, 4, 4, 4, 4, 4, 4, 4, 6, 6, 6, 8, 8, 8, 10, 10, 10, 12, 12, 12, 14, 14, 14,
					18, 18, 18, 24, 24, 24, 32, 32, 32, 44, 44, 44, 12, 12, 12, 0 },
			{ 4, 4, 4, 4, 4, 4, 4, 4, 4, 6, 6, 6, 8, 8, 8, 10, 10, 10, 12, 12, 12, 14, 14, 14,
					18, 18, 18, 24, 24, 24, 30, 30, 30, 40, 40, 40, 18, 18, 18, 0 },
			{ 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 6, 6, 6, 8, 8, 8, 10, 10, 10, 12, 12, 12,
					14, 14, 14, 18, 18, 18, 22, 22, 22, 30, 30, 30, 56, 56, 56, 0 },
			{ 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 6, 6, 6, 6, 6, 6, 10, 10, 10, 12, 12, 12,
					14, 14, 14, 16, 16, 16, 20, 20, 20, 26, 26, 26, 66, 66, 66, 0 },
			{ 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 6, 6, 6, 8, 8, 8, 12, 12, 12, 16, 16, 16,
					20, 20, 20, 26, 26, 26, 34, 34, 34, 42, 42, 42, 12, 12, 12, 0 } };

	/** Dequantiser output scaling exponent (in quarter steps of the scalefactor exponent). */
	private static final int BITS_DEQUANTIZER_OUT = -1;

	/** Largest exponent of a scalefactor gain, rounded up to a multiple of 4. */
	private static final int MAX_SCFI = (255 + BITS_DEQUANTIZER_OUT * 4 - 210 + 3) & ~3;

	/** Fractional powers of 2 by quarter steps, used by {@link #ldexpQ2(float, int)}. */
	private static final float[] EXPFRAC = { 9.31322575e-10f, 7.83145814e-10f, 6.58544508e-10f, 5.53767716e-10f };

	/**
	 * Numbers of scalefactors in each of four partitions, in groups of four:
	 * the first group is for MPEG-1, then for MPEG-2 and MPEG-2.5 three groups for
	 * the non-intensity coding and three for the intensity-coded right channel; one
	 * row each for long, mixed and short blocks.
	 */
	private static final int[][] SCF_PARTITIONS = {
			{ 6, 5, 5, 5, 6, 5, 5, 5, 6, 5, 7, 3, 11, 10, 0, 0, 7, 7, 7, 0, 6, 6, 6, 3, 8, 8, 5, 0 },
			{ 8, 9, 6, 12, 6, 9, 9, 9, 6, 9, 12, 6, 15, 18, 0, 0, 6, 15, 12, 0, 6, 12, 9, 6, 6, 18, 9, 0 },
			{ 9, 9, 6, 12, 9, 9, 9, 9, 9, 9, 12, 6, 18, 18, 0, 0, 12, 12, 12, 0, 12, 9, 9, 6, 15, 12, 9, 0 } };

	/** Moduli that split {@code scalefac_compress} into four scalefactor bit widths. */
	private static final int[] SCF_MODULI = { 5, 5, 4, 4, 5, 5, 4, 1, 4, 3, 1, 1, 5, 6, 6, 1, 4, 4, 4, 1, 4, 3, 1, 1 };

	/** Scalefactor widths of MPEG-1 for the lower and the upper bands, by {@code scalefac_compress}. */
	private static final int[][] MPEG1_SCF_SIZES = {
			{ 0, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 3, 0 }, { 1, 1 }, { 1, 2 }, { 1, 3 },
			{ 2, 1 }, { 2, 2 }, { 2, 3 }, { 3, 1 }, { 3, 2 }, { 3, 3 }, { 4, 2 }, { 4, 3 } };

	/** Share of the left channel at each MPEG-1 intensity position; the right channel has the rest. */
	private static final float[] MPEG1_PAN = {
			0, 0.21132487f, 0.36602540f, 0.5f, 0.63397460f, 0.78867513f, 1 };

	/** Pre-emphasis added to long-block scalefactors 11 to 20 when {@code preflag} is set. */
	private static final int[] PREAMP = { 1, 1, 1, 1, 2, 2, 3, 3, 3, 2 };

	/** Whether the granule is from an MPEG-1 stream. */
	private boolean mpeg1;

	/** The scalefactor partitions taken from the frame's first granule, the first partition in bit 3. */
	private int shared;

	/** The scalefactor band widths in effect, terminated by 0. */
	private int[] sfbWidths;

	/** Number of bits of scalefactors and Huffman data in the granule. */
	private int part23Length;

	/** Number of pairs of spectral values in the big-values region. */
	private int bigValues;

	/** The scalefactor length code: 4 bits in MPEG-1, otherwise 9. */
	private int scalefacCompress;

	/** Quantiser step size. */
	private int globalGain;

	/** Block type: 0 normal, 1 start, 2 short, 3 stop. */
	private int blockType;

	/** Number of subbands (of 18 values) coded as long blocks where the mixed-block flag is set, otherwise 0. */
	private int mixedSubbands;

	/** Number of long scalefactor bands. */
	private int longBands;

	/** Number of short scalefactor bands (counting each window). */
	private int shortBands;

	/** Huffman table of each big-values region. */
	private final int[] tableSelect = new int[3];

	/** Number of scalefactor bands in each big-values region (255 for the rest). */
	private final int[] regionCount = new int[3];

	/** Gain offset of each short window. */
	private final int[] subblockGain = new int[3];

	/** Whether the pre-emphasis table is added to the scalefactors. */
	private boolean preflag;

	/** Scalefactor step: 0 for a factor of sqrt(2), 1 for 2. */
	private int scalefacScale;

	/** Which count1 Huffman table (A or B) is used. */
	private int count1Table;

	/** The integer scalefactor of each band. */
	private final int[] scalefactors = new int[40];

	/** The gain of each band, from its scalefactor. */
	private final float[] gains = new float[40];

	/**
	 * The coded scalefactor of each band, before any gain or pre-emphasis is added,
	 * which is the band's intensity position where intensity stereo is on. In MPEG-2
	 * and MPEG-2.5 it is 255 where the code stands for an illegal position.
	 */
	private final int[] coded = new int[39];

	/**
	 * Reads the side information of the channel.
	 *
	 * @param header the frame header
	 * @param shared the {@code scfsi} flags, set for each partition of scalefactors
	 *               that is that of the frame's first granule, the first partition in
	 *               bit 3; 0 for the first granule
	 * @param bits   the frame's side information, positioned at this channel's
	 * @return false if the side information is invalid
	 */
	boolean read(MpegHeader header, int shared, MpegBitReader bits) {
		int row = rateRow(header);
		this.mpeg1 = header.isMpeg1();
		this.shared = shared;

		part23Length = bits.bits(12);
		bigValues = bits.bits(9);
		if (bigValues > 288) return false;

		globalGain = bits.bits(8);
		scalefacCompress = bits.bits(mpeg1 ? 4 : 9);
		sfbWidths = SFB_LONG[row];
		longBands = 22;
		shortBands = 0;
		mixedSubbands = 0;
		int tables;

		if (bits.bits(1) != 0) {
			blockType = bits.bits(2);
			if (blockType == 0) return false;

			boolean mixed = bits.bits(1) != 0;
			if (mixed) mixedSubbands = row == RATE_ROW_8K ? 4 : 2;

			regionCount[0] = 7;
			regionCount[1] = 255;

			if (blockType == SHORT_BLOCK_TYPE) {
				if (!mixed) {
					regionCount[0] = 8;
					sfbWidths = SFB_SHORT[row];
					longBands = 0;
					shortBands = 39;
				} else {
					longBands = mpeg1 ? 8 : 6;
					shortBands = 30;
					sfbWidths = mixedWidths(row, longBands);
					regionCount[0] = longBands - 1;
				}
			}

			tables = bits.bits(10) << 5;
			subblockGain[0] = bits.bits(3);
			subblockGain[1] = bits.bits(3);
			subblockGain[2] = bits.bits(3);
		} else {
			blockType = 0;
			tables = bits.bits(15);
			regionCount[0] = bits.bits(4);
			regionCount[1] = bits.bits(3);
			regionCount[2] = 255;
		}

		tableSelect[0] = tables >> 10;
		tableSelect[1] = (tables >> 5) & 31;
		tableSelect[2] = tables & 31;
		preflag = mpeg1 ? bits.bits(1) != 0 : scalefacCompress >= 500;
		scalefacScale = bits.bits(1);
		count1Table = bits.bits(1);
		return true;
	}

	/**
	 * Reads the scalefactors of the channel and converts them, with the global
	 * gain and any subblock gain or pre-emphasis, to a gain per band.
	 *
	 * @param first          the channel's side information in the frame's first
	 *                       granule, or this if it is the first
	 * @param intensityCoded whether this is the right channel of an intensity
	 *                       stereo frame, whose scalefactors are intensity positions
	 * @param midSide        whether mid/side coding is on, which lowers the gains
	 * @param bits           the main data, positioned at the channel's scalefactors
	 */
	void readScalefactors(Layer3GranuleInfo first, boolean intensityCoded, boolean midSide, MpegBitReader bits) {
		if (mpeg1) {
			int[] sizes = MPEG1_SCF_SIZES[scalefacCompress];
			readPartitions(first, new int[] { sizes[0], sizes[0], sizes[1], sizes[1] }, 0, bits);
		} else {
			readLowRatePartitions(first, intensityCoded, bits);
		}

		computeGains(midSide);
	}

	/**
	 * Works out the partitions and widths of an MPEG-2 or MPEG-2.5 channel's
	 * scalefactors from {@code scalefac_compress}, and reads them.
	 *
	 * @param first          the channel's side information in the frame's first granule
	 * @param intensityCoded whether the scalefactors are intensity positions
	 * @param bits           the main data
	 */
	private void readLowRatePartitions(Layer3GranuleInfo first, boolean intensityCoded, MpegBitReader bits) {
		int[] sizes = new int[4];
		int sfc = intensityCoded ? scalefacCompress >> 1 : scalefacCompress;
		int k = intensityCoded ? 3 * 4 : 0;
		while (sfc >= 0) {
			int modprod = 1;
			for (int i = 3; i >= 0; i--) {
				sizes[i] = sfc / modprod % SCF_MODULI[k + i];
				modprod *= SCF_MODULI[k + i];
			}

			sfc -= modprod;
			k += 4;
		}

		readPartitions(first, sizes, k, bits);
	}

	/**
	 * Converts the scalefactors to a gain per band.
	 *
	 * @param midSide whether mid/side coding is on
	 */
	private void computeGains(boolean midSide) {
		int shift = scalefacScale + 1;

		if (hasShortBands()) {
			for (int i = 0; i < shortBands; i++) {
				scalefactors[longBands + i] += subblockGain[i % 3] << (3 - shift);
			}
		} else if (preflag) {
			for (int i = 0; i < PREAMP.length; i++) scalefactors[11 + i] += PREAMP[i];
		}

		int gainExp = globalGain + BITS_DEQUANTIZER_OUT * 4 - 210 - (midSide ? 2 : 0);
		float gain = ldexpQ2(1 << (MAX_SCFI / 4), MAX_SCFI - gainExp);
		for (int i = 0; i < getBandCount(); i++) {
			gains[i] = ldexpQ2(gain, scalefactors[i] << shift);
		}
	}

	/**
	 * Reads the scalefactors of up to four partitions, taking those that are shared
	 * from the frame's first granule, which only granules of long blocks can. In
	 * MPEG-2 and MPEG-2.5 a scalefactor at the largest value of its width marks an
	 * illegal intensity position (255).
	 *
	 * @param first  the channel's side information in the frame's first granule
	 * @param sizes  the bit width of each partition
	 * @param offset the index in a row of {@link #SCF_PARTITIONS} of the first
	 *               partition's scalefactor count
	 * @param bits   the main data
	 */
	private void readPartitions(Layer3GranuleInfo first, int[] sizes, int offset, MpegBitReader bits) {
		int[] counts = SCF_PARTITIONS[(hasShortBands() ? 1 : 0) + (hasLongBands() ? 0 : 1)];
		int reused = hasShortBands() || first.hasShortBands() ? 0 : shared;
		int index = 0;
		Arrays.fill(coded, 0);

		for (int i = 0; i < 4 && counts[offset + i] != 0; i++) {
			int count = counts[offset + i];
			int width = sizes[i];

			if ((reused & (8 >> i)) != 0) {
				System.arraycopy(first.coded, index, coded, index, count);
				System.arraycopy(first.coded, index, scalefactors, index, count);
			} else {
				int illegal = mpeg1 || width == 0 ? -1 : (1 << width) - 1;
				for (int j = 0; j < count; j++) {
					int s = width == 0 ? 0 : bits.bits(width);
					coded[index + j] = s == illegal ? 255 : s;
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
	 * Returns the length of the channel's main data.
	 *
	 * @return the number of bits of scalefactors and Huffman data
	 */
	int getPart23Length() { return part23Length; }

	/**
	 * Returns the size of the big-values region.
	 *
	 * @return the number of pairs of spectral values
	 */
	int getBigValues() { return bigValues; }

	/**
	 * Returns the Huffman table of a big-values region.
	 *
	 * @param region the region, 0 to 2
	 * @return the table, 0 to 31
	 */
	int getTableSelect(int region) { return tableSelect[region]; }

	/**
	 * Returns the coded size of a big-values region.
	 *
	 * @param region the region, 0 to 2
	 * @return one less than the number of its scalefactor bands, or 255 for the rest
	 */
	int getRegionCount(int region) { return regionCount[region]; }

	/**
	 * Returns the Huffman table of the count1 region.
	 *
	 * @return 0 for table A, 1 for table B
	 */
	int getCount1Table() { return count1Table; }

	/**
	 * Returns the number of scalefactor bands, counting each short window.
	 *
	 * @return the number of long and short bands
	 */
	int getBandCount() { return longBands + shortBands; }

	/**
	 * Returns the number of spectral values in a scalefactor band.
	 *
	 * @param band the band
	 * @return the width, or 0 just past the last band
	 */
	int getBandWidth(int band) { return sfbWidths[band]; }

	/**
	 * Returns the factor a band's values are requantised by, set by
	 * {@link #readScalefactors(Layer3GranuleInfo, boolean, boolean, MpegBitReader)}.
	 *
	 * @param band the band
	 * @return the gain
	 */
	float getGain(int band) { return gains[band]; }

	/**
	 * Returns whether any scalefactor band is long.
	 *
	 * @return false for a granule of short blocks that is not mixed
	 */
	boolean hasLongBands() { return longBands != 0; }

	/**
	 * Returns whether any scalefactor band is short.
	 *
	 * @return true for a granule of short blocks, mixed or not
	 */
	boolean hasShortBands() { return shortBands != 0; }

	/**
	 * Returns the index of the first short scalefactor band.
	 *
	 * @return the number of long bands
	 */
	int getFirstShortBand() { return longBands; }

	/**
	 * Returns the number of lowest subbands coded as normal long blocks whatever
	 * the block type, because the mixed-block flag is set.
	 *
	 * @return the number of subbands, 0 if the flag is not set
	 */
	int getMixedSubbands() { return mixedSubbands; }

	/**
	 * Returns whether this is the long block that begins a run of short blocks.
	 *
	 * @return true for a start block
	 */
	boolean isStartBlock() { return blockType == START_BLOCK_TYPE; }

	/**
	 * Returns whether this is the long block that ends a run of short blocks.
	 *
	 * @return true for a stop block
	 */
	boolean isStopBlock() { return blockType == STOP_BLOCK_TYPE; }

	/**
	 * Completes the intensity positions of a right channel. The highest band of each
	 * window has none coded: it takes that of the band below, or the central position
	 * where the band below is not intensity coded because it holds values itself.
	 *
	 * @param highestCoded the highest band of each window in which the right channel
	 *                     has a value other than zero, or -1
	 */
	void completeIntensityPositions(int[] highestCoded) {
		int windows = hasShortBands() ? 3 : 1;

		for (int i = 0; i < windows; i++) {
			int top = getBandCount() - windows + i;
			int below = top - windows;
			coded[top] = highestCoded[i] < below ? coded[below] : mpeg1 ? 3 : 0;
		}
	}

	/**
	 * Returns whether a band has a legal intensity position.
	 *
	 * @param band the band
	 * @return false if intensity stereo does not apply to it
	 */
	boolean hasIntensityPosition(int band) { return coded[band] < (mpeg1 ? MPEG1_PAN.length : 64); }

	/**
	 * Returns the gain a band's intensity position gives a channel.
	 *
	 * @param band  the band, whose position is legal
	 * @param right true for the right channel, false for the left
	 * @return the gain
	 */
	float getIntensityGain(int band, boolean right) {
		int position = coded[band];
		if (mpeg1) return right ? 1 - MPEG1_PAN[position] : MPEG1_PAN[position];

		// An odd position lowers the left channel, an even one the right
		if (((position & 1) == 0) != right) return 1;
		return ldexpQ2(1, (position + 1) >> 1 << (scalefacCompress & 1));
	}

	/**
	 * Returns the widths of the bands of a mixed block: long bands, then short ones.
	 *
	 * @param row       the row of the scalefactor band tables
	 * @param longBands the number of long bands
	 * @return the widths, terminated by 0
	 */
	private static int[] mixedWidths(int row, int longBands) {
		int[] shortWidths = SFB_SHORT[row];
		int[] widths = Arrays.copyOf(SFB_LONG[row], longBands + shortWidths.length - MIXED_REPLACED_BANDS);
		System.arraycopy(shortWidths, MIXED_REPLACED_BANDS, widths, longBands,
				shortWidths.length - MIXED_REPLACED_BANDS);
		return widths;
	}

	/**
	 * Multiplies by a power of 2 given in quarter steps, {@code y * 2^(-exp/4)}
	 * up to the fixed scaling of {@link #EXPFRAC}.
	 *
	 * @param y   the value
	 * @param exp the exponent in quarter steps, at least 0
	 * @return the scaled value
	 */
	private static float ldexpQ2(float y, int exp) {
		int e;
		do {
			e = Math.min(30 * 4, exp);
			y *= EXPFRAC[e & 3] * (float) ((1 << 30) >>> (e >> 2));
		} while ((exp -= e) > 0);
		return y;
	}

	/**
	 * Returns the row of the scalefactor band tables for a header's sample rate:
	 * 0 for 11.025 and 12 kHz, 1 for 8 kHz, 2 to 4 for 22.05, 24 and 16 kHz, and 5
	 * to 7 for 44.1, 48 and 32 kHz.
	 *
	 * @param header a layer III header
	 * @return the table row
	 */
	private static int rateRow(MpegHeader header) {
		int rate = header.rateIndex();
		return rate - (rate != 0 ? 1 : 0);
	}
}
