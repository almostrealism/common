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
 * A 32-bit MPEG audio frame header: the big-endian value of the four bytes that
 * start a frame, or of four bytes that may start one. The other properties mean
 * nothing unless the header {@link #isValid() is valid}.
 *
 * <p>The readable streams are MPEG-1 layers I to III (32, 44.1 and 48 kHz) and
 * layer III of the MPEG-2 (16, 22.05 and 24 kHz) and MPEG-2.5 (8, 11.025 and
 * 12 kHz) extensions, the "low sampling frequency" streams, whose frames hold
 * 576 samples per channel. Layers I and II of the extensions and free-format
 * bitrates are not readable, and a header declaring them is not valid.</p>
 */
final class MpegHeader {
	/** Value of the version field for MPEG-1. */
	private static final int MPEG1 = 3;

	/** Value of the version field for MPEG-2. */
	private static final int MPEG2 = 2;

	/** Value of the version field for MPEG-2.5. */
	private static final int MPEG25 = 0;

	/** Bits that must match between frames of one stream: sync, version, layer and rate. */
	private static final int CONSISTENT_BITS = 0xFFFE0C00;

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

	/** The 32 bits of the header. */
	private final int bits;

	/**
	 * Wraps the 32 bits of a header, or of a candidate for one.
	 *
	 * @param bits the four bytes, big-endian
	 */
	MpegHeader(int bits) {
		this.bits = bits;
	}

	/**
	 * Returns whether this is the header of a frame of a readable stream.
	 *
	 * @return true for a frame sync, MPEG-1 (any layer) or MPEG-2/2.5 layer III,
	 *         a bitrate other than free or bad, and a defined sample rate
	 */
	boolean isValid() {
		if ((bits >>> 21) != 0x7FF) return false;

		int version = version();
		if (version == 1) return false;
		if (((bits >>> 17) & 3) == 0) return false;
		if (version != MPEG1 && !isLayer3()) return false;

		int bitrate = (bits >>> 12) & 15;
		if (bitrate == 0 || bitrate == 15) return false;

		return ((bits >>> 10) & 3) != 3;
	}

	/**
	 * Returns whether another header belongs to the same stream as this one.
	 *
	 * @param other the candidate header
	 * @return true if it is valid and matches version, layer, rate and mono/stereo
	 */
	boolean isConsistentWith(MpegHeader other) {
		return other.isValid()
				&& (other.bits & CONSISTENT_BITS) == (bits & CONSISTENT_BITS)
				&& other.isMono() == isMono();
	}

	/**
	 * Returns whether the stream is MPEG-1.
	 *
	 * @return true for MPEG-1, false for MPEG-2 and MPEG-2.5
	 */
	boolean isMpeg1() {
		return version() == MPEG1;
	}

	/**
	 * Returns whether the stream is layer III.
	 *
	 * @return true for layer III, false for layers I and II
	 */
	boolean isLayer3() {
		return layerIndex() == 2;
	}

	/**
	 * Returns the length in bytes of the frame this header starts.
	 *
	 * @return the frame length, including the header
	 */
	int frameLength() {
		int layer = layerIndex();
		int index = (bits >>> 12) & 15;
		int bitrate = (isMpeg1() ? MPEG1_BITRATES[layer][index] : LSF_LAYER3_BITRATES[index]) * 1000;
		int sampleRate = sampleRate();
		int padding = (bits >>> 9) & 1;

		if (layer == 0) return (12 * bitrate / sampleRate + padding) * 4;
		return samplesPerFrame() / 8 * bitrate / sampleRate + padding;
	}

	/**
	 * Returns the sample rate of the stream.
	 *
	 * @return the sample rate in Hz
	 */
	int sampleRate() {
		int rate = SAMPLE_RATES[(bits >>> 10) & 3];
		int version = version();
		if (version == MPEG2) return rate >> 1;
		if (version == MPEG25) return rate >> 2;
		return rate;
	}

	/**
	 * Returns the number of samples per channel the frame decodes to.
	 *
	 * @return 384 for layer I, 576 for MPEG-2/2.5 layer III, otherwise 1152
	 */
	int samplesPerFrame() {
		if (layerIndex() == 0) return 384;
		return isMpeg1() ? 1152 : 576;
	}

	/**
	 * Returns the channel count.
	 *
	 * @return 1 for single-channel mode, otherwise 2
	 */
	int channels() {
		return isMono() ? 1 : 2;
	}

	/**
	 * Returns whether the frame is in single-channel mode.
	 *
	 * @return true for mono
	 */
	boolean isMono() {
		return ((bits >>> 6) & 3) == 3;
	}

	/**
	 * Returns whether a 16-bit CRC follows the header.
	 *
	 * @return true if the protection bit is clear
	 */
	boolean hasCrc() {
		return ((bits >>> 16) & 1) == 0;
	}

	/**
	 * Returns whether the frame is joint stereo with mid/side coding on.
	 *
	 * @return true for mid/side stereo
	 */
	boolean isMidSide() {
		return (bits & 0xE0) == 0x60;
	}

	/**
	 * Returns whether the frame is joint stereo with intensity coding on. The mode
	 * extension means nothing outside joint stereo, so it is ignored there, as it
	 * is by {@link #isMidSide()}.
	 *
	 * @return true for intensity stereo
	 */
	boolean isIntensity() {
		return (bits & 0xD0) == 0x50;
	}

	/**
	 * Returns an index of the sample rate across all versions: 0 to 2 for
	 * MPEG-2.5, 3 to 5 for MPEG-2 and 6 to 8 for MPEG-1, each in the order of
	 * the rate code (44.1, 48, 32 kHz before halving or quartering).
	 *
	 * @return the rate index
	 */
	int rateIndex() {
		return ((bits >>> 10) & 3) + (((bits >>> 19) & 1) + ((bits >>> 20) & 1)) * 3;
	}

	/**
	 * Returns the layer as 0 (layer I), 1 (layer II) or 2 (layer III).
	 *
	 * @return the layer index
	 */
	private int layerIndex() {
		return 3 - ((bits >>> 17) & 3);
	}

	/**
	 * Returns the version field.
	 *
	 * @return 3 for MPEG-1, 2 for MPEG-2, 0 for MPEG-2.5 (1 is reserved)
	 */
	private int version() {
		return (bits >>> 19) & 3;
	}
}
