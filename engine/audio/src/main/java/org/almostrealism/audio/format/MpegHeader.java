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
 * The fields of a 32-bit MPEG audio frame header, read big-endian from the four
 * bytes that start a frame.
 *
 * <p>The readable streams are MPEG-1 layers I to III (32, 44.1 and 48 kHz) and
 * layer III of the MPEG-2 (16, 22.05 and 24 kHz) and MPEG-2.5 (8, 11.025 and
 * 12 kHz) extensions, the "low sampling frequency" streams, whose frames hold
 * 576 samples per channel. Layers I and II of the extensions and free-format
 * bitrates are not readable, and a header declaring them is not
 * {@link #valid(int) valid}.</p>
 */
final class MpegHeader {
	/** Value of the version field for MPEG-1. */
	private static final int MPEG1 = 3;

	/** Value of the version field for MPEG-2. */
	private static final int MPEG2 = 2;

	/** Value of the version field for MPEG-2.5. */
	private static final int MPEG25 = 0;

	/** Bitrates in kbit/s for MPEG-1, indexed by layer index (0 = layer I) then bitrate index. */
	private static final int[][] MPEG1_BITRATES = {
			{ 0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448 },
			{ 0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384 },
			{ 0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320 } };

	/** Bitrates in kbit/s for layer III of MPEG-2 and MPEG-2.5, indexed by bitrate index. */
	private static final int[] LSF_LAYER3_BITRATES =
			{ 0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160 };

	/** MPEG-1 sample rates, indexed by the 2-bit rate code; MPEG-2 halves them and MPEG-2.5 quarters them. */
	private static final int[] SAMPLE_RATES = { 44100, 48000, 32000 };

	/** Not instantiable. */
	private MpegHeader() { }

	/**
	 * Returns whether 32 bits form a valid header of a readable stream.
	 *
	 * @param h the candidate header
	 * @return true for a frame sync, MPEG-1 (any layer) or MPEG-2/2.5 layer III,
	 *         a bitrate other than free or bad, and a defined sample rate
	 */
	static boolean valid(int h) {
		if ((h >>> 21) != 0x7FF) return false;

		int version = version(h);
		if (version == 1) return false;
		if (((h >>> 17) & 3) == 0) return false;
		if (version != MPEG1 && layerIndex(h) != 2) return false;

		int bitrate = (h >>> 12) & 15;
		if (bitrate == 0 || bitrate == 15) return false;

		return ((h >>> 10) & 3) != 3;
	}

	/**
	 * Returns whether a header is of an MPEG-1 stream.
	 *
	 * @param h a valid header
	 * @return true for MPEG-1, false for MPEG-2 and MPEG-2.5
	 */
	static boolean isMpeg1(int h) {
		return version(h) == MPEG1;
	}

	/**
	 * Returns the length in bytes of the frame a valid header starts.
	 *
	 * @param h a valid header
	 * @return the frame length, including the header
	 */
	static int frameLength(int h) {
		int layer = layerIndex(h);
		int index = (h >>> 12) & 15;
		int bitrate = (isMpeg1(h) ? MPEG1_BITRATES[layer][index] : LSF_LAYER3_BITRATES[index]) * 1000;
		int sampleRate = sampleRate(h);
		int padding = (h >>> 9) & 1;

		if (layer == 0) return (12 * bitrate / sampleRate + padding) * 4;
		return samplesPerFrame(h) / 8 * bitrate / sampleRate + padding;
	}

	/**
	 * Returns the sample rate of a valid header.
	 *
	 * @param h a valid header
	 * @return the sample rate in Hz
	 */
	static int sampleRate(int h) {
		int rate = SAMPLE_RATES[(h >>> 10) & 3];
		int version = version(h);
		if (version == MPEG2) return rate >> 1;
		if (version == MPEG25) return rate >> 2;
		return rate;
	}

	/**
	 * Returns the number of samples per channel a frame decodes to.
	 *
	 * @param h a valid header
	 * @return 384 for layer I, 576 for MPEG-2/2.5 layer III, otherwise 1152
	 */
	static int samplesPerFrame(int h) {
		if (layerIndex(h) == 0) return 384;
		return isMpeg1(h) ? 1152 : 576;
	}

	/**
	 * Returns the channel count of a valid header.
	 *
	 * @param h a valid header
	 * @return 1 for single-channel mode, otherwise 2
	 */
	static int channels(int h) {
		return isMono(h) ? 1 : 2;
	}

	/**
	 * Returns whether a header is in single-channel mode.
	 *
	 * @param h a valid header
	 * @return true for mono
	 */
	static boolean isMono(int h) {
		return ((h >>> 6) & 3) == 3;
	}

	/**
	 * Returns whether a header carries a 16-bit CRC after it.
	 *
	 * @param h a valid header
	 * @return true if the protection bit is clear
	 */
	static boolean hasCrc(int h) {
		return ((h >>> 16) & 1) == 0;
	}

	/**
	 * Returns whether a header is joint stereo with mid/side coding on.
	 *
	 * @param h a valid header
	 * @return true for mid/side stereo
	 */
	static boolean isMidSide(int h) {
		return (h & 0xE0) == 0x60;
	}

	/**
	 * Returns whether a header is joint stereo with intensity coding on. The mode
	 * extension means nothing outside joint stereo, so it is ignored there, as it
	 * is by {@link #isMidSide(int)}.
	 *
	 * @param h a valid header
	 * @return true for intensity stereo
	 */
	static boolean isIntensity(int h) {
		return (h & 0xD0) == 0x50;
	}

	/**
	 * Returns an index of the sample rate across all versions: 0 to 2 for
	 * MPEG-2.5, 3 to 5 for MPEG-2 and 6 to 8 for MPEG-1, each in the order of
	 * the rate code (44.1, 48, 32 kHz before halving or quartering).
	 *
	 * @param h a valid header
	 * @return the rate index
	 */
	static int rateIndex(int h) {
		return ((h >>> 10) & 3) + (((h >>> 19) & 1) + ((h >>> 20) & 1)) * 3;
	}

	/**
	 * Returns the layer of a header as 0 (layer I), 1 (layer II) or 2 (layer III).
	 *
	 * @param h a valid header
	 * @return the layer index
	 */
	static int layerIndex(int h) {
		return 3 - ((h >>> 17) & 3);
	}

	/**
	 * Returns the version field of a header.
	 *
	 * @param h the header
	 * @return 3 for MPEG-1, 2 for MPEG-2, 0 for MPEG-2.5 (1 is reserved)
	 */
	private static int version(int h) {
		return (h >>> 19) & 3;
	}
}
