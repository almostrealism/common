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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Finds the MPEG-1 audio frames in the bytes of an MP3 file by walking frame
 * headers, without decoding any audio.
 *
 * <p>A leading ID3v2 tag is skipped. The first frame is the first position
 * whose header is valid and is followed either by another valid, consistent
 * header or by the end of the data, which keeps a stray sync pattern inside
 * leftover tag data from being taken as audio. From there frames are followed
 * header to header; the walk stops at the first position that is not a
 * consistent frame header (a trailing ID3v1/APE tag, padding or junk) and a
 * final frame cut short by truncation is dropped.</p>
 *
 * <p>The scan is exact: the frame count it reports, times the samples per frame
 * of the layer, is the number of frames the decoder produces for the frames it
 * returns. Every frame is counted, including an encoder's informational
 * (Xing/Info) frame, which decodes as one frame of silence. Every frame header
 * in the file is read, which costs one pass over the file with no decoding — the
 * same order of work as hashing the file for its content identity.</p>
 *
 * <p>Only MPEG-1 streams (32, 44.1 and 48 kHz) are accepted, because that is
 * what the decoder reads; MPEG-2 and MPEG-2.5 streams and free-format bitrates
 * are reported as unreadable.</p>
 */
final class MpegFrameScanner {
	/** Bitrates in kbit/s for MPEG-1, indexed by layer index (0 = layer I) then bitrate index. */
	private static final int[][] BITRATES = {
			{ 0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448 },
			{ 0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384 },
			{ 0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320 } };

	/** MPEG-1 sample rates, indexed by the 2-bit rate code. */
	private static final int[] SAMPLE_RATES = { 44100, 48000, 32000 };

	/** Bits of a header that must match between frames of one stream: sync, version, layer and rate. */
	private static final int CONSISTENT_BITS = 0xFFFE0C00;

	/** Not instantiable. */
	private MpegFrameScanner() { }

	/**
	 * Scans the bytes of an MP3 file.
	 *
	 * @param data the file's bytes
	 * @param name the file name, for messages
	 * @return the frames found
	 * @throws IOException if no MPEG-1 audio frame is found
	 */
	static Scan scan(byte[] data, String name) throws IOException {
		int start = skipId3v2(data);
		int first = findFirstFrame(data, start);
		if (first < 0) throw new IOException("No MPEG-1 audio frames found in " + name);

		int firstHeader = header(data, first);
		boolean mono = ((firstHeader >>> 6) & 3) == 3;
		int count = 0;
		int position = first;

		while (position + 4 <= data.length) {
			int h = header(data, position);
			if (!consistent(firstHeader, h)) break;

			int length = frameLength(h);
			if (position + length > data.length) break;

			count++;
			position += length;
		}

		int layer = layerIndex(firstHeader);
		int sampleRate = SAMPLE_RATES[(firstHeader >>> 10) & 3];
		int samplesPerFrame = layer == 0 ? 384 : 1152;

		if (count == 0) throw new IOException("No complete MPEG-1 audio frame in " + name);
		return new Scan(sampleRate, mono ? 1 : 2, (long) count * samplesPerFrame,
				data, first, position - first);
	}

	/**
	 * Returns the offset just past a leading ID3v2 tag, or 0 if there is none.
	 *
	 * @param data the file's bytes
	 * @return the offset of the first byte after the tag
	 */
	private static int skipId3v2(byte[] data) {
		if (data.length < 10 || data[0] != 'I' || data[1] != 'D' || data[2] != '3') return 0;

		int size = 0;
		for (int i = 6; i < 10; i++) size = (size << 7) | (data[i] & 0x7F);
		size += 10;
		if ((data[5] & 0x10) != 0) size += 10;

		return Math.min(size, data.length);
	}

	/**
	 * Finds the first frame: a valid header followed by a consistent header or
	 * by the end of the data.
	 *
	 * @param data  the file's bytes
	 * @param start the offset to search from
	 * @return the offset of the first frame, or -1 if there is none
	 */
	private static int findFirstFrame(byte[] data, int start) {
		for (int i = start; i + 4 <= data.length; i++) {
			if ((data[i] & 0xFF) != 0xFF) continue;

			int h = header(data, i);
			if (!valid(h)) continue;

			int next = i + frameLength(h);
			if (next == data.length) return i;
			if (next + 4 <= data.length && consistent(h, header(data, next))) return i;
		}

		return -1;
	}

	/**
	 * Returns whether a header belongs to the same stream as the first one.
	 *
	 * @param first the first frame's header
	 * @param h     the candidate header
	 * @return true if it is valid and matches version, layer, rate and mono/stereo
	 */
	private static boolean consistent(int first, int h) {
		return valid(h)
				&& (h & CONSISTENT_BITS) == (first & CONSISTENT_BITS)
				&& ((((h >>> 6) & 3) == 3) == (((first >>> 6) & 3) == 3));
	}

	/**
	 * Returns whether 32 bits form a valid MPEG-1 audio frame header.
	 *
	 * @param h the candidate header
	 * @return true for a frame sync, MPEG-1, a defined layer, a bitrate other
	 *         than free or bad, and a defined sample rate
	 */
	private static boolean valid(int h) {
		if ((h >>> 21) != 0x7FF) return false;
		if (((h >>> 19) & 3) != 3) return false;
		if (((h >>> 17) & 3) == 0) return false;

		int bitrate = (h >>> 12) & 15;
		if (bitrate == 0 || bitrate == 15) return false;

		return ((h >>> 10) & 3) != 3;
	}

	/**
	 * Returns the length in bytes of the frame a valid header starts.
	 *
	 * @param h a valid header
	 * @return the frame length, including the header
	 */
	private static int frameLength(int h) {
		int layer = layerIndex(h);
		int bitrate = BITRATES[layer][(h >>> 12) & 15] * 1000;
		int sampleRate = SAMPLE_RATES[(h >>> 10) & 3];
		int padding = (h >>> 9) & 1;

		if (layer == 0) return (12 * bitrate / sampleRate + padding) * 4;
		return 144 * bitrate / sampleRate + padding;
	}

	/**
	 * Returns the layer of a header as 0 (layer I), 1 (layer II) or 2 (layer III).
	 *
	 * @param h a valid header
	 * @return the layer index
	 */
	private static int layerIndex(int h) {
		return 3 - ((h >>> 17) & 3);
	}

	/**
	 * Reads four bytes as a big-endian header.
	 *
	 * @param data     the bytes
	 * @param position the offset of the first byte
	 * @return the header
	 */
	private static int header(byte[] data, int position) {
		return ((data[position] & 0xFF) << 24) | ((data[position + 1] & 0xFF) << 16)
				| ((data[position + 2] & 0xFF) << 8) | (data[position + 3] & 0xFF);
	}

	/** The result of a scan. */
	static final class Scan {
		/** The stream's sample rate in Hz. */
		private final int sampleRate;

		/** The stream's channel count. */
		private final int channels;

		/** The number of frames (samples per channel) the frames decode to. */
		private final long sampleFrames;

		/** The file's bytes. */
		private final byte[] data;

		/** Offset of the first audio frame in {@link #data}. */
		private final int offset;

		/** Length of the contiguous run of audio frames in {@link #data}. */
		private final int length;

		/**
		 * Creates a scan result.
		 *
		 * @param sampleRate   sample rate in Hz
		 * @param channels     channel count
		 * @param sampleFrames number of frames the audio frames decode to
		 * @param data         the file's bytes
		 * @param offset       offset of the first audio frame
		 * @param length       length of the run of audio frames
		 */
		private Scan(int sampleRate, int channels, long sampleFrames, byte[] data, int offset, int length) {
			this.sampleRate = sampleRate;
			this.channels = channels;
			this.sampleFrames = sampleFrames;
			this.data = data;
			this.offset = offset;
			this.length = length;
		}

		/**
		 * Returns the sample rate.
		 *
		 * @return the sample rate in Hz
		 */
		int getSampleRate() { return sampleRate; }

		/**
		 * Returns the channel count.
		 *
		 * @return 1 for mono, 2 otherwise
		 */
		int getChannels() { return channels; }

		/**
		 * Returns the number of frames the audio decodes to.
		 *
		 * @return the frame count
		 */
		long getSampleFrames() { return sampleFrames; }

		/**
		 * Opens a stream over the audio frames only, without any tags or junk
		 * around them.
		 *
		 * @return a stream of the frame bytes
		 */
		InputStream openFrames() { return new ByteArrayInputStream(data, offset, length); }
	}
}
