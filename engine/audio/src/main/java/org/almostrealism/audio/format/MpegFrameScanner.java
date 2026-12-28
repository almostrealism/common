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
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Finds the MPEG-1 audio frames in an MP3 file by walking frame headers,
 * without decoding any audio.
 *
 * <p>A leading ID3v2 tag is skipped. A valid header right after it (or at
 * the start of the file), past any zero padding, is the first frame. Failing
 * that, the first frame is the first position whose header is valid and is
 * followed by another valid, consistent header, or by zero padding (possibly
 * none) running to the end of the file or to a recognised tag, which keeps a
 * stray sync pattern inside leading junk from being taken as audio while still
 * accepting a file of one frame. A consistent frame that ends no more than one
 * frame before that position is taken as the first frame instead, since only a
 * damaged header after it kept it from qualifying, and the walk then reports
 * that damage. From there frames are followed header to header. The stream
 * ends only at the end of the file, at zero padding running to the end of the
 * file, or at a recognised trailing tag (ID3v1, optionally preceded by an
 * extended {@code TAG+} or a Lyrics3 block, an APE tag that ends the file, or
 * a complete appended ID3v2 tag), and a final frame cut short by truncation is
 * dropped. An ID3v2 tag in the middle of the stream (as concatenated files
 * carry) is skipped by its declared size, along with any zero padding after
 * it, and the walk resumes at the next frame consistent with the first, so the
 * audio on both sides of it is read. Any other position that is not a
 * consistent frame header, such as a damaged sync word, is reported as an
 * {@link IOException} rather than taken as the end of the audio, which would
 * silently drop every frame after it.</p>
 *
 * <p>The file is read through a small sliding window, never held in memory as a
 * whole, and {@link Scan#openFrames()} reopens the file over just the runs of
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

	/** Length in bytes of the longest MPEG-1 frame (layer II at 384 kbit/s and 32 kHz, padded). */
	private static final int MAX_FRAME_LENGTH = 1729;

	/** Length in bytes of an ID3v1 tag, which always ends the file. */
	private static final int ID3V1_LENGTH = 128;

	/** Length in bytes of an extended ID3v1 ({@code TAG+}) block, which precedes an ID3v1 tag. */
	private static final int ID3V1_EXTENDED_LENGTH = 227;

	/** Length in bytes of an APE tag header or footer. */
	private static final int APE_HEADER_LENGTH = 32;

	/** Flag bit of an APE tag header or footer that marks it as the header. */
	private static final long APE_IS_HEADER = 1L << 29;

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
			long start = Math.max(0, Math.min(data.id3v2Extent(0), data.length()));
			long first = findFirstFrame(data, start);
			if (first < 0) throw new IOException("No MPEG-1 audio frames found in " + name);

			int firstHeader = data.header(first);
			boolean mono = ((firstHeader >>> 6) & 3) == 3;
			List<Segment> runs = new ArrayList<>();
			long count = 0;
			long position = first;

			while (position >= 0) {
				long runStart = position;

				while (position + 4 <= data.length()) {
					int h = data.header(position);
					if (!consistent(firstHeader, h)) break;

					int frame = frameLength(h);
					if (position + frame > data.length()) break;

					count++;
					position += frame;
				}

				if (position > runStart) runs.add(new Segment(runStart, position - runStart));
				position = nextRun(data, firstHeader, position, name);
			}

			int layer = layerIndex(firstHeader);
			int sampleRate = SAMPLE_RATES[(firstHeader >>> 10) & 3];
			int samplesPerFrame = layer == 0 ? 384 : 1152;

			if (count == 0) throw new IOException("No complete MPEG-1 audio frame in " + name);
			return new Scan(sampleRate, mono ? 1 : 2, count * samplesPerFrame, file, runs);
		}
	}

	/**
	 * Decides what follows a run of frames that ended at a position which does not
	 * start a complete, consistent frame. The stream ends there if the position is
	 * the end of the file or a final frame (or header) cut short by truncation.
	 * Otherwise the bytes from there must be, in any order, zero padding and
	 * tags: the stream ends at the end of the file or at a recognised trailing tag
	 * (see {@link Window#isTrailingTag(long)}), and an ID3v2 tag, as left between
	 * the halves of concatenated files, is skipped by its declared size. After
	 * such a tag the audio may resume, at a position that starts a run of frames
	 * consistent with the first. Anything else is damage, which is reported rather
	 * than read as the end of the audio (or skipped over), because that would
	 * silently drop the frames it holds and every frame after it.
	 *
	 * @param data        the file
	 * @param firstHeader the first frame's header
	 * @param position    the offset where the run of frames ended
	 * @param name        the file name, for messages
	 * @return the offset at which the next run of frames starts, or -1 if the
	 *         stream has ended
	 * @throws IOException if the file cannot be read, or the stream is damaged
	 */
	private static long nextRun(Window data, int firstHeader, long position, String name) throws IOException {
		if (position + 4 > data.length()) return -1;
		if (consistent(firstHeader, data.header(position))) return -1;

		boolean afterTag = false;

		while (true) {
			if (data.isTrailingTag(position)) return -1;

			long p = data.skipZeros(position);
			if (p == data.length() || data.isTrailingTag(p)) return -1;

			long tagEnd = data.id3v2End(p);
			if (tagEnd >= 0) {
				position = tagEnd;
				afterTag = true;
				continue;
			}

			if (afterTag && p + 4 <= data.length() && startsRun(data, firstHeader, p)) return p;
			throw new IOException("damaged MPEG stream at offset " + p + " in " + name);
		}
	}

	/**
	 * Finds the first frame. A valid header at {@code start}, after any zero
	 * padding, is the first frame whatever follows it, so damage to the frame after
	 * it is reported by the walk rather than taken as a sign that the first frame
	 * is leading junk. Only when no header starts the audio there is the data
	 * searched for the first valid header that starts a run of frames (see
	 * {@link #startsRun(Window, int, long)}), skipping leading junk.
	 *
	 * @param data  the file
	 * @param start the offset just past any leading ID3v2 tag
	 * @return the offset of the first frame, or -1 if there is none
	 * @throws IOException if the file cannot be read
	 */
	private static long findFirstFrame(Window data, long start) throws IOException {
		long audio = data.skipZeros(start);
		if (audio + 4 <= data.length() && valid(data.header(audio))) return audio;

		for (long i = start; i + 4 <= data.length(); i++) {
			if (data.byteAt(i) != 0xFF) continue;

			int h = data.header(i);
			if (valid(h) && startsRun(data, h, i)) return precedingFrame(data, start, i);
		}

		return -1;
	}

	/**
	 * Returns where the audio starts, given the first run of frames found after
	 * leading junk. When a header consistent with that run starts a frame that
	 * ends at most one frame before the run, the frame between them is damaged
	 * rather than the earlier frame being junk: that frame failed to start a run
	 * only because the header after it is damaged. Starting there lets the walk
	 * report the damage, where starting at the later run would silently drop the
	 * frames before it. A header whose frame ends further back is left as junk.
	 *
	 * @param data  the file
	 * @param start the offset just past any leading ID3v2 tag
	 * @param run   the offset of the first frame of the run that was found
	 * @return the offset of the earliest such frame, or {@code run} if there is none
	 * @throws IOException if the file cannot be read
	 */
	private static long precedingFrame(Window data, long start, long run) throws IOException {
		int reference = data.header(run);

		for (long j = Math.max(start, run - 2L * MAX_FRAME_LENGTH); j < run; j++) {
			if (data.byteAt(j) != 0xFF) continue;

			int h = data.header(j);
			if (!consistent(reference, h)) continue;

			long end = j + frameLength(h);
			if (end <= run && run - end < MAX_FRAME_LENGTH) return j;
		}

		return run;
	}

	/**
	 * Returns whether a position starts a run of frames: a header consistent with
	 * a reference header, followed by another consistent header, or by what may end
	 * a run in {@link #nextRun(Window, int, long, String)}: a recognised trailing
	 * tag, or zero padding (possibly none) running to the end of the file, to a
	 * recognised trailing tag or to an ID3v2 tag. Accepting the same endings keeps
	 * a run of one frame followed by padding readable wherever a longer run would
	 * be. Requiring what follows to be recognisable keeps a stray sync pattern
	 * inside tag data or junk from being taken as audio.
	 *
	 * @param data      the file
	 * @param reference the header the frame must be consistent with
	 * @param position  the candidate offset, at least 4 bytes before the end
	 * @return true if a run of frames starts there
	 * @throws IOException if the file cannot be read
	 */
	private static boolean startsRun(Window data, int reference, long position) throws IOException {
		int h = data.header(position);
		if (!consistent(reference, h)) return false;

		long next = position + frameLength(h);
		if (next + 4 <= data.length() && consistent(reference, data.header(next))) return true;
		if (data.isTrailingTag(next)) return true;

		long p = data.skipZeros(next);
		return p == data.length() || data.isTrailingTag(p) || data.id3v2End(p) >= 0;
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
	 * before the requested position, so looking back by up to two frames (as the
	 * first-frame search does after checking the following header, and when it
	 * looks for a frame just before the first run) usually stays inside the
	 * buffer; a position outside it is simply refilled. The window also
	 * recognises the tag layouts that can surround the audio in the file (ID3v2
	 * before or between runs of frames, ID3v1 and APE after them), since that is
	 * a question about the file's bytes alone.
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
		 * Reads four bytes as an unsigned little-endian value, the byte order of the
		 * fields of an APE tag header.
		 *
		 * @param position the offset of the first byte
		 * @return the value
		 * @throws IOException if they cannot be read
		 */
		long littleEndian(long position) throws IOException {
			return byteAt(position) | (byteAt(position + 1) << 8) | (byteAt(position + 2) << 16)
					| ((long) byteAt(position + 3) << 24);
		}

		/**
		 * Returns the offset just past a complete ID3v2 tag starting at a position,
		 * or -1 if there is none there (see {@link #id3v2Extent(long)}). A tag whose
		 * declared size runs past the end of the file is truncated, so after audio
		 * the bytes there are reported as damage rather than skipped.
		 *
		 * @param position the offset to check
		 * @return the offset of the first byte after the tag, or -1
		 * @throws IOException if the file cannot be read
		 */
		long id3v2End(long position) throws IOException {
			long end = id3v2Extent(position);
			return end > length ? -1 : end;
		}

		/**
		 * Returns the offset just past the extent an ID3v2 tag starting at a
		 * position declares, or -1 if there is no tag there: the {@code ID3}
		 * identifier, a major version of 2, 3 or 4 with a defined revision, and a
		 * synchsafe size (every size byte below {@code 0x80}). A footer, when the
		 * header flags one, is included. The result may exceed the file length when
		 * the tag is truncated.
		 *
		 * @param position the offset to check
		 * @return the offset of the first byte after the declared tag, or -1
		 * @throws IOException if the file cannot be read
		 */
		long id3v2Extent(long position) throws IOException {
			if (length - position < 10 || !matches(position, "ID3")) return -1;

			int major = byteAt(position + 3);
			if (major < 2 || major > 4 || byteAt(position + 4) == 0xFF) return -1;

			long size = 0;
			for (int i = 6; i < 10; i++) {
				int b = byteAt(position + i);
				if (b >= 0x80) return -1;
				size = (size << 7) | b;
			}

			size += 10;
			if ((byteAt(position + 5) & 0x10) != 0) size += 10;

			return position + size;
		}

		/**
		 * Returns whether an APE tag that ends the file starts at a position, the tag
		 * ending at the end of the file or where a final ID3v1 tag starts. Either an
		 * {@code APETAGEX} header starts there whose declared size (items and footer,
		 * so at least the 32 bytes of the footer) reaches that end, or, since APEv2
		 * makes the header optional (and APEv1 has none), the footer at that end
		 * declares a size that reaches back exactly to the position.
		 *
		 * @param position the offset just past a candidate frame
		 * @return true if a terminal APE tag starts there
		 * @throws IOException if the file cannot be read
		 */
		boolean isApeTag(long position) throws IOException {
			if (isApeHeader(position)) {
				long size = littleEndian(position + 12);
				if (size < APE_HEADER_LENGTH) return false;

				long end = position + APE_HEADER_LENGTH + size;
				return end == length || (end == length - ID3V1_LENGTH && matches(end, "TAG"));
			}

			if (apeFooterStart(length) == position) return true;
			return length >= ID3V1_LENGTH && matches(length - ID3V1_LENGTH, "TAG")
					&& apeFooterStart(length - ID3V1_LENGTH) == position;
		}

		/**
		 * Returns whether an APE tag header ({@code APETAGEX} with the header flag
		 * set) starts at a position.
		 *
		 * @param position the offset to check
		 * @return true if an APE tag header starts there
		 * @throws IOException if the file cannot be read
		 */
		boolean isApeHeader(long position) throws IOException {
			return length - position >= APE_HEADER_LENGTH && matches(position, "APETAGEX")
					&& (littleEndian(position + 20) & APE_IS_HEADER) != 0;
		}

		/**
		 * Returns where the item area of an APE tag starts, given where the tag
		 * ends, read from the footer that occupies its last 32 bytes. The footer's
		 * declared size covers the items and the footer, but not a header.
		 *
		 * @param end the offset just past the candidate footer
		 * @return the offset of the tag's first item (or of its footer, when it has
		 *         no items), or -1 if no APE footer ends there
		 * @throws IOException if the file cannot be read
		 */
		long apeFooterStart(long end) throws IOException {
			long footer = end - APE_HEADER_LENGTH;
			if (footer < 0 || !matches(footer, "APETAGEX")) return -1;
			if ((littleEndian(footer + 20) & APE_IS_HEADER) != 0) return -1;

			long size = littleEndian(footer + 12);
			return size < APE_HEADER_LENGTH || size > end ? -1 : end - size;
		}

		/**
		 * Returns whether a tag that can only follow the audio starts at a position:
		 * an ID3v1 tag ({@code TAG}) occupying exactly the last 128 bytes of the
		 * file, optionally preceded by an extended ID3v1 block ({@code TAG+}, 227
		 * bytes) or a Lyrics3 block ({@code LYRICSBEGIN} ... {@code LYRICS200} or
		 * {@code LYRICSEND}) that ends where the ID3v1 tag starts, or an APE tag
		 * that ends the file (see {@link #isApeTag(long)}). All are
		 * fixed, recognisable layouts, so a stray sync whose computed frame length
		 * happens to land on one is very unlikely.
		 *
		 * @param position the offset just past a candidate frame
		 * @return true if a recognised trailing tag starts there
		 * @throws IOException if the file cannot be read
		 */
		boolean isTrailingTag(long position) throws IOException {
			long remaining = length - position;
			if (isApeTag(position)) return true;
			if (remaining < ID3V1_LENGTH || !matches(length - ID3V1_LENGTH, "TAG")) return false;
			if (remaining == ID3V1_LENGTH) return true;
			if (remaining == ID3V1_LENGTH + ID3V1_EXTENDED_LENGTH && matches(position, "TAG+")) return true;

			long lyricsEnd = length - ID3V1_LENGTH - 9;
			return matches(position, "LYRICSBEGIN") && lyricsEnd >= position + 11
					&& (matches(lyricsEnd, "LYRICS200") || matches(lyricsEnd, "LYRICSEND"));
		}

		/**
		 * Returns the first position at or after a given one whose byte is not zero.
		 *
		 * @param position the offset to start from
		 * @return the offset of the first non-zero byte, or {@link #length()} if
		 *         every byte from {@code position} to the end is zero
		 * @throws IOException if the file cannot be read
		 */
		long skipZeros(long position) throws IOException {
			while (position < length && byteAt(position) == 0) position++;
			return position;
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

	/** A contiguous run of audio frames in the scanned file. */
	private record Segment(long offset, long length) { }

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

		/** The runs of audio frames in {@link #file}, in file order. */
		private final List<Segment> runs;

		/**
		 * Creates a scan result.
		 *
		 * @param sampleRate   sample rate in Hz
		 * @param channels     channel count
		 * @param sampleFrames number of frames the audio frames decode to
		 * @param file         the scanned file
		 * @param runs         the runs of audio frames, in file order
		 */
		private Scan(int sampleRate, int channels, long sampleFrames, Path file, List<Segment> runs) {
			this.sampleRate = sampleRate;
			this.channels = channels;
			this.sampleFrames = sampleFrames;
			this.file = file;
			this.runs = List.copyOf(runs);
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
		 * Opens a buffered stream over the audio frames only, every run of them back
		 * to back, without any tags or junk around or between them. The stream
		 * reads the file as it is consumed and must be closed by the caller.
		 *
		 * @return a stream of the frame bytes
		 * @throws IOException if the file cannot be reopened
		 */
		InputStream openFrames() throws IOException {
			return new BufferedInputStream(new Runs(FileChannel.open(file, StandardOpenOption.READ), runs), 1 << 16);
		}
	}

	/** A stream of the bytes of several runs of a file, one after another. */
	private static final class Runs extends InputStream {
		/** The open file. */
		private final FileChannel channel;

		/** The runs still to read, in order. */
		private final Iterator<Segment> remaining;

		/** File offset of the next byte of the current run. */
		private long position;

		/** File offset just past the current run. */
		private long end;

		/**
		 * Wraps an open file.
		 *
		 * @param channel the file, closed with this stream
		 * @param runs    the runs to expose, in order
		 */
		private Runs(FileChannel channel, List<Segment> runs) {
			this.channel = channel;
			this.remaining = runs.iterator();
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (len == 0) return 0;

			while (position >= end) {
				if (!remaining.hasNext()) return -1;
				Segment run = remaining.next();
				position = run.offset();
				end = run.offset() + run.length();
			}

			int read = channel.read(ByteBuffer.wrap(b, off, (int) Math.min(len, end - position)), position);
			if (read < 0) throw new EOFException("The file ended inside a run of MPEG frames");
			position += read;
			return read;
		}

		@Override
		public void close() throws IOException {
			channel.close();
		}
	}
}
