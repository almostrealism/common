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
 * The side information of one channel of one layer III granule in an MPEG-2 or
 * MPEG-2.5 (low sampling frequency) frame, and the reading of it.
 *
 * <p>Ported from the public-domain (CC0) minimp3 decoder by Lieff, restricted to
 * the low-sampling-frequency case, in which a frame holds one granule of 576
 * samples per channel, {@code main_data_begin} has 8 bits, scalefactors are
 * coded with a 9-bit {@code scalefac_compress} and there is no scalefactor
 * reuse between granules.</p>
 */
final class Layer3GranuleInfo {
	/** Block type of a granule of three short blocks. */
	static final int SHORT_BLOCK_TYPE = 2;

	/** Block type of the long block that ends a run of short blocks. */
	static final int STOP_BLOCK_TYPE = 3;

	/**
	 * Widths of the long-block scalefactor bands, terminated by 0, indexed by
	 * the low-sampling-frequency rate row (see {@link #rateRow(int)}).
	 */
	private static final int[][] SFB_LONG = {
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 20, 24, 28, 32, 38, 46, 52, 60, 68, 58, 54, 0 },
			{ 12, 12, 12, 12, 12, 12, 16, 20, 24, 28, 32, 40, 48, 56, 64, 76, 90, 2, 2, 2, 2, 2, 0 },
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 20, 24, 28, 32, 38, 46, 52, 60, 68, 58, 54, 0 },
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 18, 22, 26, 32, 38, 46, 54, 62, 70, 76, 36, 0 },
			{ 6, 6, 6, 6, 6, 6, 8, 10, 12, 14, 16, 20, 24, 28, 32, 38, 46, 52, 60, 68, 58, 54, 0 } };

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
					18, 18, 18, 24, 24, 24, 30, 30, 30, 40, 40, 40, 18, 18, 18, 0 } };

	/** Widths of the bands of a mixed block (long bands, then short), by rate row. */
	private static final int[][] SFB_MIXED = {
			{ 6, 6, 6, 6, 6, 6, 6, 6, 6, 8, 8, 8, 10, 10, 10, 12, 12, 12, 14, 14, 14, 18, 18, 18,
					24, 24, 24, 30, 30, 30, 40, 40, 40, 18, 18, 18, 0 },
			{ 12, 12, 12, 4, 4, 4, 8, 8, 8, 12, 12, 12, 16, 16, 16, 20, 20, 20, 24, 24, 24, 28, 28, 28,
					36, 36, 36, 2, 2, 2, 2, 2, 2, 2, 2, 2, 26, 26, 26, 0 },
			{ 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 8, 8, 8, 10, 10, 10, 14, 14, 14, 18, 18, 18,
					26, 26, 26, 32, 32, 32, 42, 42, 42, 18, 18, 18, 0 },
			{ 6, 6, 6, 6, 6, 6, 6, 6, 6, 8, 8, 8, 10, 10, 10, 12, 12, 12, 14, 14, 14, 18, 18, 18,
					24, 24, 24, 32, 32, 32, 44, 44, 44, 12, 12, 12, 0 },
			{ 6, 6, 6, 6, 6, 6, 6, 6, 6, 8, 8, 8, 10, 10, 10, 12, 12, 12, 14, 14, 14, 18, 18, 18,
					24, 24, 24, 30, 30, 30, 40, 40, 40, 18, 18, 18, 0 } };

	/** The scalefactor band widths in effect, terminated by 0. */
	int[] sfbWidths;

	/** Number of bits of scalefactors and Huffman data in the granule. */
	int part23Length;

	/** Number of pairs of spectral values in the big-values region. */
	int bigValues;

	/** The 9-bit scalefactor length code. */
	int scalefacCompress;

	/** Quantiser step size. */
	int globalGain;

	/** Block type: 0 normal, 1 start, 2 short, 3 stop. */
	int blockType;

	/** Whether the lowest bands of a short-block granule are long blocks. */
	boolean mixedBlock;

	/** Number of long scalefactor bands. */
	int longBands;

	/** Number of short scalefactor bands (counting each window). */
	int shortBands;

	/** Huffman table of each big-values region. */
	final int[] tableSelect = new int[3];

	/** Number of scalefactor bands in each big-values region (255 for the rest). */
	final int[] regionCount = new int[3];

	/** Gain offset of each short window. */
	final int[] subblockGain = new int[3];

	/** Whether the pre-emphasis table is added to the scalefactors. */
	boolean preflag;

	/** Scalefactor step: 0 for a factor of sqrt(2), 1 for 2. */
	int scalefacScale;

	/** Which count1 Huffman table (A or B) is used. */
	int count1Table;

	/**
	 * Reads the side information of a frame: {@code main_data_begin}, then one
	 * granule per channel.
	 *
	 * @param header the frame header
	 * @param bits   the frame after its header (and CRC)
	 * @param info   one entry per channel to fill
	 * @return {@code main_data_begin}, the number of bytes of the frame's main
	 *         data held by earlier frames, or -1 if the side information is invalid
	 */
	static int read(int header, MpegBitReader bits, Layer3GranuleInfo[] info) {
		int channels = MpegHeader.channels(header);
		int row = rateRow(header);
		int mainDataBegin = bits.bits(8 + channels) >> channels;
		int part23Sum = 0;

		for (int ch = 0; ch < channels; ch++) {
			Layer3GranuleInfo gr = info[ch];
			gr.part23Length = bits.bits(12);
			part23Sum += gr.part23Length;
			gr.bigValues = bits.bits(9);
			if (gr.bigValues > 288) return -1;

			gr.globalGain = bits.bits(8);
			gr.scalefacCompress = bits.bits(9);
			gr.sfbWidths = SFB_LONG[row];
			gr.longBands = 22;
			gr.shortBands = 0;
			int tables;

			if (bits.bits(1) != 0) {
				gr.blockType = bits.bits(2);
				if (gr.blockType == 0) return -1;

				gr.mixedBlock = bits.bits(1) != 0;
				gr.regionCount[0] = 7;
				gr.regionCount[1] = 255;

				if (gr.blockType == SHORT_BLOCK_TYPE) {
					if (!gr.mixedBlock) {
						gr.regionCount[0] = 8;
						gr.sfbWidths = SFB_SHORT[row];
						gr.longBands = 0;
						gr.shortBands = 39;
					} else {
						gr.sfbWidths = SFB_MIXED[row];
						gr.longBands = 6;
						gr.shortBands = 30;
					}
				}

				tables = bits.bits(10) << 5;
				gr.subblockGain[0] = bits.bits(3);
				gr.subblockGain[1] = bits.bits(3);
				gr.subblockGain[2] = bits.bits(3);
			} else {
				gr.blockType = 0;
				gr.mixedBlock = false;
				tables = bits.bits(15);
				gr.regionCount[0] = bits.bits(4);
				gr.regionCount[1] = bits.bits(3);
				gr.regionCount[2] = 255;
			}

			gr.tableSelect[0] = tables >> 10;
			gr.tableSelect[1] = (tables >> 5) & 31;
			gr.tableSelect[2] = tables & 31;
			gr.preflag = gr.scalefacCompress >= 500;
			gr.scalefacScale = bits.bits(1);
			gr.count1Table = bits.bits(1);
		}

		if (part23Sum + bits.position() > bits.limit() + mainDataBegin * 8) return -1;
		return mainDataBegin;
	}

	/**
	 * Returns the row of the scalefactor band tables for a header's sample rate:
	 * 0 for 11.025 and 12 kHz, 1 for 8 kHz, 2 to 4 for 22.05, 24 and 16 kHz.
	 *
	 * @param header a low-sampling-frequency layer III header
	 * @return the table row
	 */
	private static int rateRow(int header) {
		int rate = MpegHeader.rateIndex(header);
		return rate - (rate != 0 ? 1 : 0);
	}
}
