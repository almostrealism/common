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
import java.util.Map;

/**
 * The properties of a layer III stream that follow from its sample rate and
 * channel count, as they are tabulated for MPEG-1 (32, 44.1 and 48 kHz), MPEG-2
 * (16, 22.05 and 24 kHz) and MPEG-2.5 (8, 11.025 and 12 kHz).
 *
 * @param rate     the sample rate in Hz
 * @param channels the channel count, 1 or 2
 */
record Layer3Format(int rate, int channels) {
	/** Number of spectral lines per channel in a granule. */
	static final int GRANULE = 576;

	/** Block type of a granule of three short blocks. */
	static final int SHORT = 2;

	/**
	 * Stands for block type 2 with the mixed-block flag: a long block in the lowest
	 * subbands and three short blocks above them.
	 */
	static final int MIXED = 4;

	/** The short band where the short blocks of a mixed block start. */
	private static final int MIXED_START = 3;

	/** Bitrates in kbit/s of MPEG-1 layer III, by header code. */
	private static final int[] MPEG1_BITRATES =
			{ 0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320 };

	/** Bitrates in kbit/s of MPEG-2 and MPEG-2.5 layer III, by header code. */
	private static final int[] MPEG2_BITRATES =
			{ 0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160 };

	/** First line of each scalefactor band of a long block, and the end of the last, by sample rate. */
	private static final Map<Integer, int[]> LONG_BANDS = Map.of(
			12000, new int[] { 0, 6, 12, 18, 24, 30, 36, 44, 54, 66, 80, 96, 116, 140, 168, 200, 238, 284, 336, 396,
					464, 522, 576 },
			16000, new int[] { 0, 6, 12, 18, 24, 30, 36, 44, 54, 66, 80, 96, 116, 140, 168, 200, 238, 284, 336, 396,
					464, 522, 576 },
			44100, new int[] { 0, 4, 8, 12, 16, 20, 24, 30, 36, 44, 52, 62, 74, 90, 110, 134, 162, 196, 238, 288,
					342, 418, 576 },
			48000, new int[] { 0, 4, 8, 12, 16, 20, 24, 30, 36, 42, 50, 60, 72, 88, 106, 128, 156, 190, 230, 276,
					330, 384, 576 },
			32000, new int[] { 0, 4, 8, 12, 16, 20, 24, 30, 36, 44, 54, 66, 82, 102, 126, 156, 194, 240, 296, 364,
					448, 550, 576 },
			22050, new int[] { 0, 6, 12, 18, 24, 30, 36, 44, 54, 66, 80, 96, 116, 140, 168, 200, 238, 284, 336, 396,
					464, 522, 576 },
			24000, new int[] { 0, 6, 12, 18, 24, 30, 36, 44, 54, 66, 80, 96, 114, 136, 162, 194, 232, 278, 332, 394,
					464, 540, 576 },
			11025, new int[] { 0, 6, 12, 18, 24, 30, 36, 44, 54, 66, 80, 96, 116, 140, 168, 200, 238, 284, 336, 396,
					464, 522, 576 },
			8000, new int[] { 0, 12, 24, 36, 48, 60, 72, 88, 108, 132, 160, 192, 232, 280, 336, 400, 476, 566, 568,
					570, 572, 574, 576 });

	/** First line of each scalefactor band of a short block, and the end of the last, by sample rate. */
	private static final Map<Integer, int[]> SHORT_BANDS = Map.of(
			12000, new int[] { 0, 4, 8, 12, 18, 26, 36, 48, 62, 80, 104, 134, 174, 192 },
			16000, new int[] { 0, 4, 8, 12, 18, 26, 36, 48, 62, 80, 104, 134, 174, 192 },
			44100, new int[] { 0, 4, 8, 12, 16, 22, 30, 40, 52, 66, 84, 106, 136, 192 },
			48000, new int[] { 0, 4, 8, 12, 16, 22, 28, 38, 50, 64, 80, 100, 126, 192 },
			32000, new int[] { 0, 4, 8, 12, 16, 22, 30, 42, 58, 78, 104, 138, 180, 192 },
			22050, new int[] { 0, 4, 8, 12, 18, 24, 32, 42, 56, 74, 100, 132, 174, 192 },
			24000, new int[] { 0, 4, 8, 12, 18, 26, 36, 48, 62, 80, 104, 136, 180, 192 },
			11025, new int[] { 0, 4, 8, 12, 18, 26, 36, 48, 62, 80, 104, 134, 174, 192 },
			8000, new int[] { 0, 8, 16, 24, 36, 52, 72, 96, 124, 160, 162, 164, 166, 192 });

	/** Scalefactor widths of MPEG-1 for the lower and the upper bands, by {@code scalefac_compress}. */
	private static final int[][] MPEG1_WIDTHS = {
			{ 0, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 3, 0 }, { 1, 1 }, { 1, 2 }, { 1, 3 },
			{ 2, 1 }, { 2, 2 }, { 2, 3 }, { 3, 1 }, { 3, 2 }, { 3, 3 }, { 4, 2 }, { 4, 3 } };

	/**
	 * Returns whether the stream is MPEG-1.
	 *
	 * @return true for MPEG-1, false for MPEG-2 and MPEG-2.5
	 */
	boolean mpeg1() { return rate >= 32000; }

	/**
	 * Returns how many granules a frame holds.
	 *
	 * @return 2 for MPEG-1, otherwise 1
	 */
	int granules() { return mpeg1() ? 2 : 1; }

	/**
	 * Returns how many samples per channel a frame decodes to.
	 *
	 * @return the frame's length in samples
	 */
	int samplesPerFrame() { return granules() * GRANULE; }

	/**
	 * Returns the length of the side information.
	 *
	 * @return its length in bytes
	 */
	int sideInfoBytes() {
		if (mpeg1()) return channels == 1 ? 17 : 32;
		return channels == 1 ? 9 : 17;
	}

	/**
	 * Returns the width of the {@code main_data_begin} field, which bounds how far
	 * back in earlier frames a frame's data may start.
	 *
	 * @return the width in bits
	 */
	int mainDataBeginBits() { return mpeg1() ? 9 : 8; }

	/**
	 * Returns the exact length of a frame, which is not always whole.
	 *
	 * @param bitrate the bitrate in kbit/s
	 * @return the length in bytes, times the sample rate
	 */
	int scaledFrameLength(int bitrate) { return samplesPerFrame() / 8 * bitrate * 1000; }

	/**
	 * Returns a frame header: single channel or joint stereo.
	 *
	 * @param bitrate   the bitrate in kbit/s
	 * @param padded    whether the frame has a padding byte
	 * @param midSide   whether mid/side stereo is on
	 * @param intensity whether intensity stereo is on
	 * @param crc       whether a CRC follows the header
	 * @return the 32 bits
	 */
	int header(int bitrate, boolean padded, boolean midSide, boolean intensity, boolean crc) {
		int[] bitrates = mpeg1() ? MPEG1_BITRATES : MPEG2_BITRATES;
		int code = 1;
		while (bitrates[code] != bitrate) code++;

		int version = mpeg1() ? 3 : rate >= 16000 ? 2 : 0;
		int base = mpeg1() ? rate : version == 2 ? 2 * rate : 4 * rate;
		int rateCode = base == 44100 ? 0 : base == 48000 ? 1 : 2;
		int mode = channels == 1 ? 3 : 1;

		return 0x7FF << 21 | version << 19 | 1 << 17 | (crc ? 0 : 1) << 16 | code << 12 | rateCode << 10
				| (padded ? 1 : 0) << 9 | mode << 6 | (midSide ? 2 : 0) << 4 | (intensity ? 1 : 0) << 4 | 1 << 2;
	}

	/**
	 * Returns the number of lines coded in a long block.
	 *
	 * @param blockType the block type
	 * @return 576, 0 for short blocks, or the lines below the short ones of a mixed block
	 */
	int longLines(int blockType) {
		if (blockType == MIXED) return 3 * SHORT_BANDS.get(rate)[MIXED_START];
		return blockType == SHORT ? 0 : GRANULE;
	}

	/**
	 * Returns where the bands of a block end, in the order its values are coded: long
	 * bands, then the three windows of each short band.
	 *
	 * @param blockType the block type
	 * @return the index just past the last value of each band
	 */
	int[] bandEnds(int blockType) {
		int lines = longLines(blockType);
		int[] ends = Arrays.stream(LONG_BANDS.get(rate)).filter(end -> end > 0 && end <= lines).toArray();
		if (lines == GRANULE) return ends;

		int[] edges = SHORT_BANDS.get(rate);
		int first = blockType == MIXED ? MIXED_START : 0;
		int count = ends.length;
		ends = Arrays.copyOf(ends, count + 3 * (edges.length - 1 - first));

		for (int band = first; band < edges.length - 1; band++) {
			int width = edges[band + 1] - edges[band];
			for (int w = 1; w <= 3; w++) ends[count++] = 3 * edges[band] + w * width;
		}

		return ends;
	}

	/**
	 * Returns the width of every coded scalefactor: 21 for a long block, 12 for each
	 * of the three windows of a short one, the windows interleaved, and for a mixed
	 * block those of its long bands and then those of its short ones.
	 *
	 * @param blockType the block type
	 * @param compress  the {@code scalefac_compress} field
	 * @param intensity whether they are the intensity positions of a right channel,
	 *                  for which MPEG-2 has other widths
	 * @return the widths in bits
	 */
	int[] scalefactorWidths(int blockType, int compress, boolean intensity) {
		// Counts for long, short and mixed blocks
		int[][] counts;
		int[] sizes;

		if (mpeg1()) {
			counts = new int[][] { { 11, 10 }, { 18, 18 }, { 17, 18 } };
			sizes = MPEG1_WIDTHS[compress];
		} else if (intensity && compress < 2 * 180) {
			int c = compress / 2;
			counts = new int[][] { { 7, 7, 7 }, { 12, 12, 12 }, { 6, 15, 12 } };
			sizes = new int[] { c / 36, c % 36 / 6, c % 6 };
		} else if (intensity && compress < 2 * 244) {
			int c = compress / 2 - 180;
			counts = new int[][] { { 6, 6, 6, 3 }, { 12, 9, 9, 6 }, { 6, 12, 9, 6 } };
			sizes = new int[] { c >> 4, (c >> 2) & 3, c & 3, 0 };
		} else if (intensity) {
			int c = compress / 2 - 244;
			counts = new int[][] { { 8, 8, 5 }, { 15, 12, 9 }, { 6, 18, 9 } };
			sizes = new int[] { c / 3, c % 3, 0 };
		} else if (compress < 400) {
			counts = new int[][] { { 6, 5, 5, 5 }, { 9, 9, 9, 9 }, { 6, 9, 9, 9 } };
			sizes = new int[] { (compress >> 4) / 5, (compress >> 4) % 5, (compress & 15) >> 2, compress & 3 };
		} else if (compress < 500) {
			int c = compress - 400;
			counts = new int[][] { { 6, 5, 7, 3 }, { 9, 9, 12, 6 }, { 6, 9, 12, 6 } };
			sizes = new int[] { (c >> 2) / 5, (c >> 2) % 5, c & 3, 0 };
		} else {
			int c = compress - 500;
			counts = new int[][] { { 11, 10 }, { 18, 18 }, { 15, 18 } };
			sizes = new int[] { c / 3, c % 3 };
		}

		int[] partitions = counts[blockType == MIXED ? 2 : blockType == SHORT ? 1 : 0];
		int[] widths = new int[Arrays.stream(partitions).sum()];
		int band = 0;
		for (int i = 0; i < partitions.length; i++) {
			for (int j = 0; j < partitions[i]; j++) widths[band++] = sizes[i];
		}
		return widths;
	}
}
