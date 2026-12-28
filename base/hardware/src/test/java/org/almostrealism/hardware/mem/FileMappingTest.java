/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.hardware.mem;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Tests {@link FileMapping} for a file that fits one mapping and for one larger than a mapping
 * can address, which is mapped as overlapping windows. The large file is sparse, so it occupies
 * almost no disk.
 */
public class FileMappingTest {

	/** Size of the large file: half a window more than one mapping addresses. */
	private static final long LARGE = (1L << 31) + (1L << 30);

	/** Folder the test files are written to. */
	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	/** A small file reads the same through its whole buffer and through a range. */
	@Test(timeout = 30000)
	public void smallFileReadsWholeAndByRange() throws IOException {
		File file = folder.newFile("small.bin");
		try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
			out.setLength(64);
			writeInt(out, 40, 123456789);
		}

		FileMapping mapping = FileMapping.of(file, ByteOrder.LITTLE_ENDIAN);
		try {
			Assert.assertEquals(64, mapping.getSize());
			Assert.assertEquals(123456789, mapping.buffer().getInt(40));
			Assert.assertEquals(123456789, mapping.range(40, 4).getInt(0));
		} finally {
			mapping.release();
		}
	}

	/**
	 * A file larger than one mapping reads ranges anywhere in it, including one that crosses the
	 * 2 GB boundary of a single mapping and one at the end of the file.
	 */
	@Test(timeout = 60000)
	public void largeFileReadsRangesAnywhere() throws IOException {
		long crossing = (1L << 31) - 2;
		long last = LARGE - 4;
		File file = largeFile(crossing, last);

		FileMapping mapping = FileMapping.of(file, ByteOrder.LITTLE_ENDIAN);
		try {
			Assert.assertEquals(LARGE, mapping.getSize());
			Assert.assertEquals(1, mapping.range(0, 4).getInt(0));
			Assert.assertEquals(2, mapping.range(crossing, 4).getInt(0));
			Assert.assertEquals(3, mapping.range(last, 4).getInt(0));

			ByteBuffer around = mapping.range(crossing - 8, 16);
			Assert.assertEquals(0, around.position());
			Assert.assertEquals(16, around.limit());
			Assert.assertEquals(2, around.getInt(8));
		} finally {
			mapping.release();
		}
	}

	/**
	 * An empty range at the exact end of a file whose size is a multiple of the window stride is
	 * valid (its first byte is the one past the file, which the bounds check permits) and reads
	 * back as an empty buffer rather than indexing past the last window.
	 */
	@Test(timeout = 60000)
	public void largeFileReadsAnEmptyRangeAtTheEnd() throws IOException {
		File file = largeFile(8, 16);

		FileMapping mapping = FileMapping.of(file, ByteOrder.LITTLE_ENDIAN);
		try {
			Assert.assertEquals(0, LARGE % FileMapping.WINDOW_STRIDE);
			ByteBuffer empty = mapping.range(LARGE, 0);
			Assert.assertEquals(0, empty.position());
			Assert.assertEquals(0, empty.limit());
		} finally {
			mapping.release();
		}
	}

	/**
	 * A file larger than one mapping has no whole buffer, rejects a range outside it, and rejects
	 * a range longer than a window's stride that no single window holds.
	 */
	@Test(timeout = 60000)
	public void largeFileRejectsWhatNoWindowHolds() throws IOException {
		File file = largeFile(8, 16);

		FileMapping mapping = FileMapping.of(file, ByteOrder.LITTLE_ENDIAN);
		try {
			try {
				mapping.buffer();
				Assert.fail("a whole buffer was returned for a file of " + LARGE + " bytes");
			} catch (IllegalStateException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("by ranges"));
			}

			try {
				mapping.range(LARGE - 2, 4);
				Assert.fail("a range past the end of the file was returned");
			} catch (IndexOutOfBoundsException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("outside"));
			}

			try {
				mapping.range(FileMapping.WINDOW_STRIDE - 1, (1L << 31) - 1);
				Assert.fail("a range no window holds was returned");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("no single mapping"));
			}
		} finally {
			mapping.release();
		}
	}

	/** Once every reader has released the mapping, a range can no longer be read. */
	@Test(timeout = 30000)
	public void releasedMappingRejectsRanges() throws IOException {
		File file = folder.newFile("released.bin");
		try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
			out.setLength(16);
		}

		FileMapping mapping = FileMapping.of(file, ByteOrder.LITTLE_ENDIAN);
		Assert.assertTrue(mapping.release());
		try {
			mapping.range(0, 4);
			Assert.fail("a range of a released mapping was returned");
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("released"));
		}
	}

	/**
	 * Creates a sparse file of {@link #LARGE} bytes holding 1 at position 0, 2 at {@code second}
	 * and 3 at {@code third}, each a little-endian 32-bit integer.
	 *
	 * @param second position of the second value
	 * @param third  position of the third value
	 * @return the file
	 * @throws IOException if the file cannot be written
	 */
	private File largeFile(long second, long third) throws IOException {
		File file = folder.newFile("large.bin");
		try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
			out.setLength(LARGE);
			writeInt(out, 0, 1);
			writeInt(out, second, 2);
			writeInt(out, third, 3);
		}
		return file;
	}

	/**
	 * Writes a little-endian 32-bit integer at a position of a file.
	 *
	 * @param out      the file
	 * @param position where the value is written
	 * @param value    the value
	 * @throws IOException if the file cannot be written
	 */
	private void writeInt(RandomAccessFile out, long position, int value) throws IOException {
		out.seek(position);
		out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
	}
}
