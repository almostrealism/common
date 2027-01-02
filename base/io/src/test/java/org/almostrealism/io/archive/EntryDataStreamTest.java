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

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipException;

/**
 * Exercises {@link EntryDataStream} directly on a file laid out as a padding prefix,
 * one entry's data region and a trailing suffix, so each test controls the region
 * bounds, the compression method and the size and CRC-32 the stream is told to
 * expect. The prefix and suffix are filled with a marker byte, so any read outside
 * the region shows up in the expanded content.
 */
public class EntryDataStreamTest {
	/** The number of marker bytes written before the data region. */
	private static final int PREFIX = 37;

	/** The number of marker bytes written after the data region. */
	private static final int SUFFIX = 29;

	/** The byte filling the prefix and suffix. */
	private static final byte MARKER = (byte) 0x5A;

	/**
	 * Returns content long enough to need several reads of the stream's input
	 * buffer once deflated: seeded pseudo-random bytes, which deflate cannot shrink.
	 *
	 * @return the content
	 */
	private static byte[] content() {
		byte[] data = new byte[40000];
		new Random(42).nextBytes(data);
		return data;
	}

	/**
	 * Raw-deflates (no zlib header, as ZIP stores it) the given bytes.
	 *
	 * @param data the bytes to compress
	 * @return the raw deflate stream
	 */
	private static byte[] deflate(byte[] data) {
		Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
		try {
			deflater.setInput(data);
			deflater.finish();
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[4096];
			while (!deflater.finished()) {
				int count = deflater.deflate(buffer);
				out.write(buffer, 0, count);
			}
			return out.toByteArray();
		} finally {
			deflater.end();
		}
	}

	/**
	 * Returns the CRC-32 of the given bytes.
	 *
	 * @param data the bytes
	 * @return the CRC-32
	 */
	private static long crc(byte[] data) {
		CRC32 crc = new CRC32();
		crc.update(data);
		return crc.getValue();
	}

	/**
	 * Writes a file holding the marker prefix, the region bytes and the marker suffix.
	 *
	 * @param region the bytes of the entry's data region
	 * @return the file
	 * @throws IOException if the file cannot be written
	 */
	private static Path layout(byte[] region) throws IOException {
		byte[] file = new byte[PREFIX + region.length + SUFFIX];
		Arrays.fill(file, MARKER);
		System.arraycopy(region, 0, file, PREFIX, region.length);
		Path path = Files.createTempFile("entry-data", ".bin");
		path.toFile().deleteOnExit();
		Files.write(path, file);
		return path;
	}

	/**
	 * Reads an entry to its end through the bulk read method.
	 *
	 * @param file           the laid-out file
	 * @param compressedSize the region length to give the stream
	 * @param method         the compression method
	 * @param size           the expanded size to declare
	 * @param crc            the CRC-32 to declare
	 * @return the expanded bytes
	 * @throws IOException if the stream reports a problem
	 */
	private static byte[] readAll(Path file, long compressedSize, int method, long size, long crc)
			throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
			 EntryDataStream in = new EntryDataStream(channel, PREFIX, compressedSize, method, size, crc)) {
			return in.readAllBytes();
		}
	}

	/**
	 * A stored entry expands to exactly its region: neither the bytes before nor
	 * the bytes after the region are returned, and the end is reported repeatedly.
	 *
	 * @throws Exception if the fixture cannot be written or the read fails
	 */
	@Test(timeout = 60000)
	public void storedEntryReadsExactlyItsRegion() throws Exception {
		byte[] data = content();
		Path file = layout(data);

		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
			 EntryDataStream in = new EntryDataStream(channel, PREFIX, data.length,
					 EntryDataStream.STORED, data.length, crc(data))) {
			Assert.assertArrayEquals(data, in.readAllBytes());
			Assert.assertEquals(-1, in.read());
			Assert.assertEquals(-1, in.read(new byte[8], 0, 8));
			Assert.assertEquals(0, in.read(new byte[8], 0, 0));
		}
	}

	/**
	 * A deflated entry larger than the stream's input buffer inflates to its
	 * original content, and reading one byte at a time yields the same bytes as a
	 * bulk read.
	 *
	 * @throws Exception if the fixture cannot be written or the read fails
	 */
	@Test(timeout = 60000)
	public void deflatedEntryInflatesToOriginal() throws Exception {
		byte[] data = content();
		byte[] compressed = deflate(data);
		Assert.assertTrue("the fixture spans several input buffers", compressed.length > 2 * 8 * 1024);
		Path file = layout(compressed);

		Assert.assertArrayEquals(data,
				readAll(file, compressed.length, EntryDataStream.DEFLATED, data.length, crc(data)));

		ByteArrayOutputStream single = new ByteArrayOutputStream();
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
			 EntryDataStream in = new EntryDataStream(channel, PREFIX, compressed.length,
					 EntryDataStream.DEFLATED, data.length, crc(data))) {
			int b;
			while ((b = in.read()) >= 0) single.write(b);
		}
		Assert.assertArrayEquals(data, single.toByteArray());
	}

	/**
	 * An empty stored entry and an empty deflated entry both read as empty.
	 *
	 * @throws Exception if the fixture cannot be written or the read fails
	 */
	@Test(timeout = 60000)
	public void emptyEntriesReadAsEmpty() throws Exception {
		byte[] empty = new byte[0];
		Assert.assertEquals(0, readAll(layout(empty), 0, EntryDataStream.STORED, 0, 0).length);

		byte[] compressed = deflate(empty);
		Assert.assertEquals(0,
				readAll(layout(compressed), compressed.length, EntryDataStream.DEFLATED, 0, 0).length);
	}

	/**
	 * A compression method other than stored or deflated is refused when the
	 * stream is opened.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void unsupportedMethodRefused() throws Exception {
		byte[] data = content();
		Path file = layout(data);
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			new EntryDataStream(channel, PREFIX, data.length, 12, data.length, crc(data)).close();
			Assert.fail("a bzip2 method must be refused");
		} catch (ZipException expected) {
			Assert.assertTrue(expected.getMessage().contains("12"));
		}
	}

	/**
	 * A stored entry whose compressed and expanded sizes disagree is refused when
	 * the stream is opened, since a stored entry's data is its content.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void storedSizeDisagreementRefused() throws Exception {
		byte[] data = content();
		Path file = layout(data);
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			new EntryDataStream(channel, PREFIX, data.length, EntryDataStream.STORED,
					data.length + 1L, crc(data)).close();
			Assert.fail("a stored entry with disagreeing sizes must be refused");
		} catch (ZipException expected) {
			// the sizes disagree
		}
	}

	/**
	 * A CRC-32 that disagrees with the content is reported at the end of the entry,
	 * for both stored and deflated data.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void crcMismatchReported() throws Exception {
		byte[] data = content();
		long wrong = crc(data) ^ 0x1L;
		assertCorrupt(layout(data), data.length, EntryDataStream.STORED, data.length, wrong);

		byte[] compressed = deflate(data);
		assertCorrupt(layout(compressed), compressed.length, EntryDataStream.DEFLATED, data.length, wrong);
	}

	/**
	 * A deflated entry that expands to more or fewer bytes than declared is
	 * reported, even when its CRC-32 is right.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void expandedSizeMismatchReported() throws Exception {
		byte[] data = content();
		byte[] compressed = deflate(data);
		Path file = layout(compressed);
		assertCorrupt(file, compressed.length, EntryDataStream.DEFLATED, data.length + 1L, crc(data));
		assertCorrupt(file, compressed.length, EntryDataStream.DEFLATED, data.length - 1L, crc(data));
	}

	/**
	 * A deflate stream cut short by its region is reported as truncated rather than
	 * completed from the bytes that follow the region.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void truncatedDeflateReported() throws Exception {
		byte[] data = content();
		byte[] compressed = deflate(data);
		Path file = layout(compressed);
		assertCorrupt(file, compressed.length / 2, EntryDataStream.DEFLATED, data.length, crc(data));
	}

	/**
	 * Bytes that are not a deflate stream are reported as a corrupt entry.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void malformedDeflateReported() throws Exception {
		byte[] garbage = new byte[64];
		Arrays.fill(garbage, (byte) 0xFF);
		assertCorrupt(layout(garbage), garbage.length, EntryDataStream.DEFLATED, 100, 0);
	}

	/**
	 * A region that runs past the end of the file is reported as truncated data.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void regionBeyondFileReported() throws Exception {
		byte[] data = content();
		Path file = layout(data);
		long beyond = data.length + SUFFIX + 100L;
		assertCorrupt(file, beyond, EntryDataStream.STORED, beyond, crc(data));
	}

	/**
	 * Asserts that reading the described entry to its end fails with a
	 * {@link ZipException}, the type an extraction treats as a corrupt entry.
	 *
	 * @param file           the laid-out file
	 * @param compressedSize the region length to give the stream
	 * @param method         the compression method
	 * @param size           the expanded size to declare
	 * @param crc            the CRC-32 to declare
	 * @throws IOException if the stream fails with anything other than a {@link ZipException}
	 */
	private static void assertCorrupt(Path file, long compressedSize, int method, long size, long crc)
			throws IOException {
		try {
			readAll(file, compressedSize, method, size, crc);
			Assert.fail("the entry must be reported as corrupt");
		} catch (ZipException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}
}
