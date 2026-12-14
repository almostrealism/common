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

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Finds the MPEG-1 audio frames in an MP3 file by walking frame headers,
 * without decoding any audio.
 *
 * <p>A leading ID3v2 tag is skipped. The first frame is the first position
 * whose header is valid and is followed by another valid, consistent header,
 * by the end of the file, or by a recognised trailing tag (an ID3v1 tag that
 * ends the file, or an APE tag), which keeps a stray sync pattern inside
 * leftover tag data from being taken as audio while still accepting a file of
 * one frame. From there frames are followed header to header; the walk stops at
 * the first position that is not a consistent frame header (a trailing
 * ID3v1/APE tag, padding or junk) and a final frame cut short by truncation is
 * dropped.</p>
 *
 * <p>The file is read through a small sliding window, never held in memory as a
 * whole, and {@link Scan#openFrames()} reopens the file over just the run of
 * frames, so decoding an MP3 never retains its compressed bytes beside the
 * decoded samples.</p>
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

	/** Length in bytes of an ID3v1 tag, which always ends the file. */
	private static final int ID3V1_LENGTH = 128;

	/** Length in bytes of an APE tag header or footer. */
	private static final int APE_HEADER_LENGTH = 32;

	/** Not instantiable. */
	private MpegFrameScanner() { }

	/**
	 * Scans an MP3 file.
	 *
	 * @param file the file
	 * @param name the file name, for messages
	 * @return the frames found
	 * @throws IOException if the file cannot be read or no MPEG-1 audio frame is found
	 */
	static Scan scan(Path file, String name) throws IOException {
		try (Window data = new Window(file)) {
			long length = data.length();
			long start = skipId3v2(data);
			long first = findFirstFrame(data, start);
			if (first < 0) throw new IOException("No MPEG-1 audio frames found in " + name);

			int firstHeader = data.header(first);
			boolean mono = ((firstHeader >>> 6) & 3) == 3;
			long count = 0;
			long position = first;

			while (position + 4 <= length) {
				int h = data.header(position);
				if (!consistent(firstHeader, h)) break;

				int frame = frameLength(h);
				if (position + frame > length) break;

				count++;
				position += frame;
			}

			int layer = layerIndex(firstHeader);
			int sampleRate = SAMPLE_RATES[(firstHeader >>> 10) & 3];
			int samplesPerFrame = layer == 0 ? 384 : 1152;

			if (count == 0) throw new IOException("No complete MPEG-1 audio frame in " + name);
			return new Scan(sampleRate, mono ? 1 : 2, count * samplesPerFrame,
					file, first, position - first);
		}
	}

	/**
	 * Returns the offset just past a leading ID3v2 tag, or 0 if there is none.
	 *
	 * @param data the file
	 * @return the offset of the first byte after the tag
	 * @throws IOException if the file cannot be read
	 */
	private static long skipId3v2(Window data) throws IOException {
		if (data.length() < 10 || !data.matches(0, "ID3")) return 0;

		long size = 0;
		for (int i = 6; i < 10; i++) size = (size << 7) | (data.byteAt(i) & 0x7F);
		size += 10;
		if ((data.byteAt(5) & 0x10) != 0) size += 10;

		return Math.min(size, data.length());
	}

	/**
	 * Finds the first frame: a valid header followed by a consistent header, by
	 * the end of the data or by a recognised trailing tag.
	 *
	 * @param data  the file
	 * @param start the offset to search from
	 * @return the offset of the first frame, or -1 if there is none
	 * @throws IOException if the file cannot be read
	 */
	private static long findFirstFrame(Window data, long start) throws IOException {
		long length = data.length();

		for (long i = start; i + 4 <= length; i++) {
			if (data.byteAt(i) != 0xFF) continue;

			int h = data.header(i);
			if (!valid(h)) continue;

			long next = i + frameLength(h);
			if (next == length) return i;
			if (next + 4 <= length && consistent(h, data.header(next))) return i;
			if (isTrailingTag(data, next)) return i;
		}

		return -1;
	}

	/**
	 * Returns whether a tag that can only follow the audio starts at a position:
	 * an ID3v1 tag ({@code TAG}) occupying exactly the last 128 bytes of the
	 * file, or an APE tag ({@code APETAGEX}) with room for its 32-byte header or
	 * footer. Both are fixed, recognisable layouts, so a stray sync whose computed
	 * frame length happens to land on one is very unlikely.
	 *
	 * @param data     the file
	 * @param position the offset just past a candidate frame
	 * @return true if a recognised trailing tag starts there
	 * @throws IOException if the file cannot be read
	 */
	private static boolean isTrailingTag(Window data, long position) throws IOException {
		long remaining = data.length() - position;
		if (remaining == ID3V1_LENGTH && data.matches(position, "TAG")) return true;
		return remaining >= APE_HEADER_LENGTH && data.matches(position, "APETAGEX");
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
	 * Random access to the bytes of a file through a fixed-size buffer. Reads
	 * move forward through the file; the buffer is refilled starting a little
	 * before the requested position, so looking back by up to one frame (as the
	 * first-frame search does after checking the following header) stays inside
	 * the buffer.
	 */
	private static final class Window implements Closeable {
		/** Size of the buffer in bytes. */
		private static final int SIZE = 1 << 16;

		/**
		 * Bytes kept before a requested position when refilling; larger than the
		 * longest MPEG-1 frame.
		 */
		private static final int LOOK_BACK = 1 << 12;

		/** The open file. */
		private final FileChannel channel;

		/** The file's length in bytes. */
		private final long length;

		/** The buffered bytes. */
		private final ByteBuffer buffer = ByteBuffer.allocate(SIZE);

		/** File offset of the first buffered byte. */
		private long start;

		/** Number of valid bytes in the buffer. */
		private int limit;

		/**
		 * Opens a file.
		 *
		 * @param file the file
		 * @throws IOException if it cannot be opened
		 */
		private Window(Path file) throws IOException {
			this.channel = FileChannel.open(file, StandardOpenOption.READ);
			this.length = channel.size();
		}

		/**
		 * Returns the file's length.
		 *
		 * @return the length in bytes
		 */
		long length() { return length; }

		/**
		 * Returns one byte of the file.
		 *
		 * @param position the offset, less than {@link #length()}
		 * @return the byte as an unsigned value
		 * @throws IOException if it cannot be read
		 */
		int byteAt(long position) throws IOException {
			if (position < start || position >= start + limit) fill(position);
			return buffer.get((int) (position - start)) & 0xFF;
		}

		/**
		 * Reads four bytes as a big-endian header.
		 *
		 * @param position the offset of the first byte
		 * @return the header
		 * @throws IOException if they cannot be read
		 */
		int header(long position) throws IOException {
			return (byteAt(position) << 24) | (byteAt(position + 1) << 16)
					| (byteAt(position + 2) << 8) | byteAt(position + 3);
		}

		/**
		 * Returns whether ASCII text appears at a position.
		 *
		 * @param position the offset
		 * @param text     the expected text
		 * @return true if the bytes there spell {@code text}
		 * @throws IOException if they cannot be read
		 */
		boolean matches(long position, String text) throws IOException {
			byte[] expected = text.getBytes(StandardCharsets.US_ASCII);
			if (position + expected.length > length) return false;

			for (int i = 0; i < expected.length; i++) {
				if (byteAt(position + i) != (expected[i] & 0xFF)) return false;
			}

			return true;
		}

		/**
		 * Refills the buffer around a position.
		 *
		 * @param position the offset that must be buffered
		 * @throws IOException if it cannot be read
		 */
		private void fill(long position) throws IOException {
			start = Math.max(0, position - LOOK_BACK);
			buffer.clear();

			while (buffer.hasRemaining()) {
				if (channel.read(buffer, start + buffer.position()) < 0) break;
			}

			limit = buffer.position();
			if (position >= start + limit) throw new EOFException("Read past the end of the file");
		}

		@Override
		public void close() throws IOException {
			channel.close();
		}
	}

	/** The result of a scan. */
	static final class Scan {
		/** The stream's sample rate in Hz. */
		private final int sampleRate;

		/** The stream's channel count. */
		private final int channels;

		/** The number of frames (samples per channel) the frames decode to. */
		private final long sampleFrames;

		/** The scanned file. */
		private final Path file;

		/** Offset of the first audio frame in {@link #file}. */
		private final long offset;

		/** Length of the contiguous run of audio frames in {@link #file}. */
		private final long length;

		/**
		 * Creates a scan result.
		 *
		 * @param sampleRate   sample rate in Hz
		 * @param channels     channel count
		 * @param sampleFrames number of frames the audio frames decode to
		 * @param file         the scanned file
		 * @param offset       offset of the first audio frame
		 * @param length       length of the run of audio frames
		 */
		private Scan(int sampleRate, int channels, long sampleFrames, Path file, long offset, long length) {
			this.sampleRate = sampleRate;
			this.channels = channels;
			this.sampleFrames = sampleFrames;
			this.file = file;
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
		 * Opens a buffered stream over the audio frames only, without any tags or
		 * junk around them. The stream reads the file as it is consumed and must
		 * be closed by the caller.
		 *
		 * @return a stream of the frame bytes
		 * @throws IOException if the file cannot be reopened
		 */
		InputStream openFrames() throws IOException {
			FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
			try {
				channel.position(offset);
			} catch (IOException e) {
				channel.close();
				throw e;
			}

			return new BufferedInputStream(new Bounded(Channels.newInputStream(channel), length), 1 << 16);
		}
	}

	/** A stream that ends after a fixed number of bytes of another stream. */
	private static final class Bounded extends FilterInputStream {
		/** Bytes still allowed to be read. */
		private long remaining;

		/**
		 * Wraps a stream.
		 *
		 * @param in     the stream
		 * @param length the number of bytes to expose
		 */
		private Bounded(InputStream in, long length) {
			super(in);
			this.remaining = length;
		}

		@Override
		public int read() throws IOException {
			if (remaining <= 0) return -1;
			int b = super.read();
			if (b >= 0) remaining--;
			return b;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (len == 0) return 0;
			if (remaining <= 0) return -1;
			int read = super.read(b, off, (int) Math.min(len, remaining));
			if (read > 0) remaining -= read;
			return read;
		}

		@Override
		public long skip(long n) throws IOException {
			long skipped = super.skip(Math.min(n, remaining));
			remaining -= skipped;
			return skipped;
		}

		@Override
		public int available() throws IOException {
			return (int) Math.min(super.available(), remaining);
		}

		@Override
		public boolean markSupported() {
			return false;
		}
	}
}
