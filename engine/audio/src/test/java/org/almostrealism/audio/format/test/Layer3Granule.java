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

/**
 * One channel of one layer III granule: its quantised spectrum, the parameters
 * that scale it, and its coding.
 *
 * <p>The spectrum it represents, {@link #spectrum()}, is computed directly from
 * the requantisation formula of the standard, so a test knows what a stream
 * holds without decoding it. Spectra are arrays of 576 lines, in order of
 * frequency for a long block; for three short blocks, the 192 lines of each
 * window follow those of the window before. A mixed block has the lines of its
 * long part first, then those of its three windows.</p>
 */
final class Layer3Granule {
	/** Largest value of the {@code part2_3_length} field. */
	static final int MAX_BITS = 4095;

	/** Scalefactor increments the pre-emphasis flag selects, by long band. */
	private static final int[] PRETAB = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 3, 2, 0 };

	/** The stream's format. */
	private final Layer3Format format;

	/**
	 * 0 for a long block, 1 for one before a short block, 2 for three short blocks, 3
	 * for one after them, or {@link Layer3Format#MIXED}.
	 */
	private final int blockType;

	/** The index just past the last value of each band. */
	private final int[] bandEnds;

	/** The number of values in a long block. */
	private final int longLines;

	/** Whether the scalefactors are the intensity positions of a right channel. */
	private final boolean intensity;

	/** The code of the scalefactor widths. */
	private final int compress;

	/** The scalefactors, one per band, the windows of a short block interleaved. */
	private final int[] scalefactors;

	/** Whether scalefactor steps are factors of 2 rather than its square root. */
	private final boolean coarse;

	/** Whether {@link #PRETAB} is added to the scalefactors. */
	private final boolean preflag;

	/** The gain of each short window, in factors of 1/4. */
	private final int[] subblockGain;

	/** The quantised values in the order they are coded. */
	private int[] values = new int[Layer3Format.GRANULE];

	/** The global gain. */
	private int globalGain = 210;

	/** The table every pair must be coded with, or -1 to use the shortest. */
	private int requiredTable = -1;

	/** Whether quadruples are always coded with table A. */
	private boolean tableAOnly;

	/** The groups of scalefactors left out because the frame's first granule has them, the first in bit 3. */
	private int sharedGroups;

	/**
	 * Creates a granule with an all-zero spectrum.
	 *
	 * @param format       the stream's format
	 * @param blockType    the block type
	 * @param compress     the {@code scalefac_compress} field
	 * @param scalefactors the scalefactors, each within the width {@code compress} gives it
	 * @param coarse       whether scalefactor steps are factors of 2
	 * @param preflag      whether pre-emphasis is on; in MPEG-2, exactly when {@code compress >= 500}
	 * @param subblockGain the gain of each window of a short block
	 */
	Layer3Granule(Layer3Format format, int blockType, int compress, int[] scalefactors,
				  boolean coarse, boolean preflag, int... subblockGain) {
		this(format, blockType, compress, scalefactors, false, coarse, preflag, subblockGain);
	}

	/**
	 * Creates a granule with an all-zero spectrum, which may be the right channel of
	 * intensity stereo.
	 *
	 * @param format       the stream's format
	 * @param blockType    the block type
	 * @param compress     the {@code scalefac_compress} field
	 * @param scalefactors the scalefactors, or intensity positions
	 * @param intensity    whether they are intensity positions
	 * @param coarse       whether scalefactor steps are factors of 2
	 * @param preflag      whether pre-emphasis is on
	 * @param subblockGain the gain of each window of a short block
	 */
	Layer3Granule(Layer3Format format, int blockType, int compress, int[] scalefactors, boolean intensity,
				  boolean coarse, boolean preflag, int... subblockGain) {
		this.format = format;
		this.bandEnds = format.bandEnds(blockType);
		this.longLines = format.longLines(blockType);
		this.intensity = intensity;
		this.blockType = blockType;
		this.compress = compress;
		this.scalefactors = scalefactors;
		this.coarse = coarse;
		this.preflag = preflag;
		this.subblockGain = subblockGain;
	}

	/**
	 * Creates a silent long block, whose side information is all zero but for the gain.
	 *
	 * @param format the stream's format
	 */
	Layer3Granule(Layer3Format format) {
		this(format, 0, 0, new int[21], false, false, 0, 0, 0);
	}

	/**
	 * Returns the block type.
	 *
	 * @return 0 to 3, or {@link Layer3Format#MIXED}
	 */
	int blockType() { return blockType; }

	/** Codes quadruples with table A even where table B is shorter. */
	void useTableAOnly() { this.tableAOnly = true; }

	/**
	 * Leaves groups of scalefactors out of the coding, because the first granule of
	 * the frame has the same ones. Both must be long blocks of an MPEG-1 stream.
	 *
	 * @param groups the groups, the first in bit 3
	 */
	void shareGroups(int groups) { this.sharedGroups = groups; }

	/**
	 * Returns which groups of scalefactors are left out.
	 *
	 * @return the groups, the first in bit 3
	 */
	int sharedGroups() { return sharedGroups; }

	/**
	 * Applies intensity stereo with this as the right channel: every band above the
	 * last in which this has a value, and whose position is legal, is split between
	 * the two channels.
	 *
	 * @param left  the left channel's spectrum, which receives its share
	 * @param right this channel's spectrum, which receives its share
	 * @return for each line, whether it was split
	 */
	boolean[] splitByIntensity(double[] left, double[] right) {
		int[] last = { -1, -1, -1 };
		for (int i = 0; i < values.length; i++) {
			if (values[i] == 0) continue;
			if (window(i) < 0) {
				Arrays.fill(last, band(i));
			} else {
				last[window(i)] = band(i);
			}
		}

		int highest = Arrays.stream(last).max().getAsInt();
		int[] widths = format.scalefactorWidths(blockType, compress, true);
		boolean[] split = new boolean[values.length];

		for (int i = 0; i < values.length; i++) {
			int band = band(i);
			int window = window(i);
			if (band <= (window < 0 ? highest : last[window])) continue;

			// The last band of each window has no position of its own
			int coded = band < widths.length ? band : band - (window < 0 ? 1 : 3);
			int position = scalefactors[coded];
			int illegal = widths[coded] == 0 ? -1 : (1 << widths[coded]) - 1;
			if (format.mpeg1() ? position >= 7 : position == illegal) continue;

			int line = line(i);
			double ratio = Math.tan(position * Math.PI / 12);
			double share = position == 6 ? 1 : ratio / (1 + ratio);
			double lower = Math.pow(2, -((position + 1) / 2) / (compress % 2 == 0 ? 4.0 : 2.0));
			right[line] = left[line] * (format.mpeg1() ? 1 - share : position % 2 == 0 ? lower : 1);
			left[line] *= format.mpeg1() ? share : position % 2 == 1 ? lower : 1;
			split[line] = true;
		}

		return split;
	}

	/**
	 * Sets the quantised spectrum.
	 *
	 * @param values     576 values in the order they are coded
	 * @param globalGain the global gain
	 * @param table      the table to code every pair with, or -1 for the shortest
	 */
	void set(int[] values, int globalGain, int table) {
		this.values = values;
		this.globalGain = globalGain;
		this.requiredTable = table;
	}

	/**
	 * Quantises a spectrum with the smallest global gain, and so the smallest
	 * error, whose coding fits.
	 *
	 * @param spectrum the spectrum, laid out as {@link #spectrum()}
	 * @param bits     the number of bits the coding may take
	 */
	void quantize(double[] spectrum, int bits) {
		int maximum = Layer3HuffmanCode.table(31).maximum();
		double[] scaled = new double[values.length];
		globalGain = 210;
		for (int i = 0; i < scaled.length; i++) scaled[i] = spectrum[line(i)] / step(i);

		for (int gain = 100; gain < 256; gain++) {
			globalGain = gain;
			double scale = Math.pow(2, (210 - gain) / 4.0);
			boolean codable = true;
			for (int i = 0; i < values.length && codable; i++) {
				double magnitude = Math.floor(Math.pow(Math.abs(scaled[i]) * scale, 0.75) + 0.4054);
				codable = magnitude <= maximum;
				values[i] = (int) (scaled[i] < 0 ? -magnitude : magnitude);
			}

			if (codable && mainData().length() <= bits) return;
		}

		throw new IllegalArgumentException("No quantisation fits in " + bits + " bits");
	}

	/**
	 * Returns the spectrum the granule holds, by the requantisation formula.
	 *
	 * @return the 576 lines
	 */
	double[] spectrum() {
		double[] out = new double[values.length];
		for (int i = 0; i < out.length; i++) {
			out[line(i)] = Math.signum(values[i]) * Math.pow(Math.abs(values[i]), 4.0 / 3) * step(i);
		}
		return out;
	}

	/**
	 * Returns the band of a coded value, each window of a short band counting as one.
	 *
	 * @param index the value's index
	 * @return the band
	 */
	private int band(int index) {
		int band = 0;
		while (bandEnds[band] <= index) band++;
		return band;
	}

	/**
	 * Returns the window of a coded value.
	 *
	 * @param index the value's index
	 * @return 0 to 2 for a value of a short block, or -1 for one of a long block
	 */
	private int window(int index) {
		return index < longLines ? -1 : Math.floorMod(band(index) - bandEnds.length, 3);
	}

	/**
	 * Returns the spectral line of a coded value.
	 *
	 * @param index the value's index
	 * @return its index in {@link #spectrum()}
	 */
	private int line(int index) {
		int window = window(index);
		if (window < 0) return index;

		int band = band(index);
		int width = bandEnds[band] - (band == 0 ? 0 : bandEnds[band - 1]);
		int start = bandEnds[band] - (window + 1) * width;
		int windowLines = (values.length - longLines) / 3;
		return longLines + windowLines * window + (start - longLines) / 3 + index - start - window * width;
	}

	/**
	 * Returns the size of a coded value's quantiser step.
	 *
	 * @param index the value's index
	 * @return the factor that scales it
	 */
	private double step(int index) {
		int band = band(index);
		int scalefactor = band < scalefactors.length ? scalefactors[band] : 0;
		double exponent = (globalGain - 210) / 4.0;

		if (window(index) >= 0) {
			exponent -= 2 * subblockGain[window(index)];
		} else if (preflag) {
			scalefactor += PRETAB[band];
		}

		return Math.pow(2, exponent - (coarse ? 1 : 0.5) * scalefactor);
	}

	/**
	 * Returns the number of leading values coded in pairs; the four-value groups
	 * after them all have magnitudes of at most 1, and the rest are zero.
	 *
	 * @return the number of values, even
	 */
	private int bigValues() {
		int end = codedValues();
		if (requiredTable >= 0) return end;

		while (end >= 4 && maximum(end - 4, end) <= 1) end -= 4;
		return end;
	}

	/**
	 * Returns the number of values up to the last pair that is not zero.
	 *
	 * @return the number of values, even
	 */
	private int codedValues() {
		int end = values.length;
		while (end > 0 && maximum(end - 2, end) == 0) end -= 2;
		return end;
	}

	/**
	 * Returns the largest magnitude in a range of values.
	 *
	 * @param start the first index
	 * @param end   the index just past the last
	 * @return the largest magnitude, or 0 for an empty range
	 */
	private int maximum(int start, int end) {
		int maximum = 0;
		for (int i = start; i < end; i++) maximum = Math.max(maximum, Math.abs(values[i]));
		return maximum;
	}

	/**
	 * Returns how many bands the first two regions of the pairs hold in a block
	 * that signals them: about a third and a quarter of the bands in use.
	 *
	 * @return the two counts, each at least 1
	 */
	private int[] regionBands() {
		int used = bigValues() == 0 ? 1 : band(bigValues() - 1) + 1;
		return new int[] { Math.max(1, used / 3), Math.max(1, used / 4) };
	}

	/**
	 * Returns where each of the three regions of the pairs ends.
	 *
	 * @return the index just past the last value of each region
	 */
	private int[] regionEnds() {
		int big = bigValues();
		if (blockType == Layer3Format.MIXED) return new int[] { Math.min(big, longLines), big, big };
		if (blockType == Layer3Format.SHORT) return new int[] { Math.min(big, bandEnds[8]), big, big };
		if (blockType != 0) return new int[] { Math.min(big, bandEnds[7]), big, big };

		int[] bands = regionBands();
		return new int[] { Math.min(big, bandEnds[bands[0] - 1]),
				Math.min(big, bandEnds[bands[0] + bands[1] - 1]), big };
	}

	/**
	 * Returns the table that codes a region.
	 *
	 * @param start the region's first value
	 * @param end   the index just past its last value
	 * @return the number of the required table, or else of the one that takes the
	 *         fewest bits, 0 for a region of zeros
	 */
	private int table(int start, int end) {
		if (requiredTable >= 0) return requiredTable;

		int maximum = maximum(start, end);
		int best = 0;
		int shortest = Integer.MAX_VALUE;

		for (int t = 1; t < Layer3HuffmanCode.TABLES && maximum > 0; t++) {
			Layer3HuffmanCode code = Layer3HuffmanCode.table(t);
			if (code == null || code.maximum() < maximum) continue;

			int length = 0;
			for (int i = start; i < end; i += 2) length += code.length(values[i], values[i + 1]);
			if (length < shortest) {
				shortest = length;
				best = t;
			}
		}

		return best;
	}

	/**
	 * Returns the values of magnitude at most 1 after the pairs, coded in fours.
	 *
	 * @param tableB whether to use table B rather than table A
	 * @return the coded values
	 */
	private BitWriter quads(boolean tableB) {
		BitWriter out = new BitWriter();
		int end = codedValues();
		for (int i = bigValues(); i < end; i += 4) Layer3HuffmanCode.writeQuad(out, tableB, values, i);
		return out;
	}

	/**
	 * Returns whether to code the quadruples with table B: where it takes fewer
	 * bits than table A, unless only table A is to be used.
	 *
	 * @return true for table B
	 */
	private boolean quadTableB() {
		return !tableAOnly && quads(true).length() < quads(false).length();
	}

	/**
	 * Returns the granule's main data: scalefactors, then the coded spectrum.
	 *
	 * @return the bits
	 */
	BitWriter mainData() {
		BitWriter out = new BitWriter();
		int[] widths = format.scalefactorWidths(blockType, compress, intensity);
		for (int i = 0; i < widths.length; i++) {
			// The groups are bands 0 to 5, 6 to 10, 11 to 15 and 16 to 20
			int group = i < 6 ? 0 : (i - 1) / 5;
			if ((sharedGroups & (8 >> group)) == 0) out.write(scalefactors[i], widths[i]);
		}

		int start = 0;
		for (int end : regionEnds()) {
			int table = table(start, end);
			for (int i = start; i < end && table != 0; i += 2) {
				Layer3HuffmanCode.table(table).write(out, values[i], values[i + 1]);
			}
			start = end;
		}

		out.append(quads(quadTableB()));
		return out;
	}

	/**
	 * Writes the granule's side information.
	 *
	 * @param out the side information of the frame
	 */
	void writeSideInfo(BitWriter out) {
		int[] ends = regionEnds();
		int[] tables = { table(0, ends[0]), table(ends[0], ends[1]), table(ends[1], ends[2]) };
		int length = mainData().length();
		if (length > MAX_BITS) throw new IllegalStateException("Granule of " + length + " bits");

		out.write(length, 12);
		out.write(bigValues() / 2, 9);
		out.write(globalGain, 8);
		out.write(compress, format.mpeg1() ? 4 : 9);
		out.write(blockType == 0 ? 0 : 1, 1);

		if (blockType == 0) {
			int[] bands = regionBands();
			for (int table : tables) out.write(table, 5);
			out.write(bands[0] - 1, 4);
			out.write(bands[1] - 1, 3);
		} else {
			boolean mixed = blockType == Layer3Format.MIXED;
			out.write(mixed ? Layer3Format.SHORT : blockType, 2);
			out.write(mixed ? 1 : 0, 1);
			out.write(tables[0], 5);
			out.write(tables[1], 5);
			for (int gain : subblockGain) out.write(gain, 3);
		}

		if (format.mpeg1()) out.write(preflag ? 1 : 0, 1);
		out.write(coarse ? 1 : 0, 1);
		out.write(quadTableB() ? 1 : 0, 1);
	}
}
