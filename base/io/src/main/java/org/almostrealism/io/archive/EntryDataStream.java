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

package org.almostrealism.io.archive;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipException;

/**
 * The expanded content of one ZIP entry, read directly from the entry's data
 * region of an open archive file. Reading an entry by its own byte range, rather
 * than through a whole-archive reader such as {@link java.util.zip.ZipFile}, is what
 * lets an extraction refuse one unreadable record (an encrypted entry, an unknown
 * compression method) without being refused the whole archive.
 *
 * <p>The stream never reads outside the region it was given, so a record cannot
 * reach into another entry's data or the central directory. Every structural
 * problem — a truncated or malformed deflate stream, an expanded size or CRC-32
 * that disagrees with the central directory — is reported as a
 * {@link ZipException}, which an extraction treats as a corrupt entry. The
 * expanded-size and compression-ratio limits are enforced by the caller while it
 * consumes the stream.</p>
 */
final class EntryDataStream extends InputStream {
	/** The compression method of a stored (uncompressed) entry. */
	static final int STORED = 0;

	/** The compression method of a deflated entry. */
	static final int DEFLATED = 8;

	/** The size of the buffer compressed bytes are read into. */
	private static final int INPUT_BUFFER = 8 * 1024;

	/** The open archive file. */
	private final FileChannel channel;

	/** The position of the next compressed byte to read. */
	private long position;

	/** The position just past the entry's compressed data. */
	private final long end;

	/** The inflater of a deflated entry, or {@code null} for a stored entry. */
	private final Inflater inflater;

	/** The buffer compressed bytes are read into for the inflater. */
	private final byte[] input;

	/** The running CRC-32 of the expanded bytes. */
	private final CRC32 crc = new CRC32();

	/** The expanded size the central directory declares. */
	private final long expectedSize;

	/** The CRC-32 the central directory declares. */
	private final long expectedCrc;

	/** The number of expanded bytes returned so far. */
	private long produced;

	/** Whether the compressed data has been exhausted and the trailing dummy byte supplied. */
	private boolean inputExhausted;

	/** Whether the end of the entry has been reached and verified. */
	private boolean finished;

	/**
	 * Opens the content of an entry whose compressed data occupies the given region.
	 *
	 * @param channel        the open archive file
	 * @param dataStart      the position of the first compressed byte
	 * @param compressedSize the length of the compressed data
	 * @param method         the compression method
	 * @param size           the expanded size the central directory declares
	 * @param crc            the CRC-32 the central directory declares
	 * @throws ZipException if the method is not stored or deflated, or a stored
	 *                      entry's compressed and expanded sizes disagree
	 */
	EntryDataStream(FileChannel channel, long dataStart, long compressedSize,
					int method, long size, long crc) throws ZipException {
		if (method == STORED) {
			if (compressedSize != size) {
				throw new ZipException("Stored entry sizes disagree");
			}
			this.inflater = null;
			this.input = null;
		} else if (method == DEFLATED) {
			this.inflater = new Inflater(true);
			this.input = new byte[INPUT_BUFFER];
		} else {
			throw new ZipException("Unsupported compression method " + method);
		}

		this.channel = channel;
		this.position = dataStart;
		this.end = dataStart + compressedSize;
		this.expectedSize = size;
		this.expectedCrc = crc;
	}

	@Override
	public int read() throws IOException {
		byte[] one = new byte[1];
		int read;
		do {
			read = read(one, 0, 1);
		} while (read == 0);
		return read < 0 ? -1 : one[0] & 0xFF;
	}

	@Override
	public int read(byte[] b, int off, int len) throws IOException {
		if (len == 0) return 0;
		if (finished) return -1;

		int read = inflater == null ? readRegion(b, off, len) : inflate(b, off, len);
		if (read < 0) {
			verify();
			finished = true;
			return -1;
		}

		crc.update(b, off, read);
		produced += read;
		return read;
	}

	@Override
	public void close() {
		if (inflater != null) inflater.end();
	}

	/**
	 * Reads compressed bytes from the entry's region, never past its end.
	 *
	 * @param b   the destination buffer
	 * @param off the offset into the buffer
	 * @param len the most bytes to read
	 * @return the number of bytes read, or -1 at the end of the region
	 * @throws IOException if the archive cannot be read or ends inside the region
	 */
	private int readRegion(byte[] b, int off, int len) throws IOException {
		if (position >= end) return -1;

		int length = (int) Math.min(len, end - position);
		int read = channel.read(ByteBuffer.wrap(b, off, length), position);
		if (read <= 0) {
			throw new ZipException("Entry data truncated");
		}
		position += read;
		return read;
	}

	/**
	 * Inflates expanded bytes, feeding the inflater from the entry's region. A raw
	 * deflate stream may need one byte past its data to signal its end, so a single
	 * zero byte is supplied once the region is exhausted.
	 *
	 * @param b   the destination buffer
	 * @param off the offset into the buffer
	 * @param len the most bytes to produce
	 * @return the number of bytes produced, or -1 at the end of the deflate stream
	 * @throws IOException if the deflate stream is malformed or truncated
	 */
	private int inflate(byte[] b, int off, int len) throws IOException {
		try {
			while (true) {
				int count = inflater.inflate(b, off, len);
				if (count > 0) return count;
				if (inflater.finished()) return -1;
				if (inflater.needsDictionary()) {
					throw new ZipException("Deflate stream needs a preset dictionary");
				}
				if (!inflater.needsInput()) {
					throw new ZipException("Deflate stream stalled");
				}

				int read = readRegion(input, 0, input.length);
				if (read >= 0) {
					inflater.setInput(input, 0, read);
				} else if (inputExhausted) {
					throw new ZipException("Deflate stream truncated");
				} else {
					inputExhausted = true;
					input[0] = 0;
					inflater.setInput(input, 0, 1);
				}
			}
		} catch (DataFormatException e) {
			throw new ZipException("Malformed deflate stream: " + e.getMessage());
		}
	}

	/**
	 * Checks the expanded size and CRC-32 against the central directory.
	 *
	 * @throws ZipException if either disagrees
	 */
	private void verify() throws ZipException {
		if (produced != expectedSize) {
			throw new ZipException("Entry expanded to " + produced + " bytes, declared " + expectedSize);
		}
		if (crc.getValue() != expectedCrc) {
			throw new ZipException("Entry CRC-32 mismatch");
		}
	}
}
