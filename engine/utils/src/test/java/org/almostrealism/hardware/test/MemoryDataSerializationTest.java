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

package org.almostrealism.hardware.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Tests for the serialization surface of
 * {@link org.almostrealism.hardware.MemoryData}: {@code persist()} round trips
 * through {@code read(ByteBuffer)} — the primary ingest form for serialized
 * values — and through the byte array and stream adapters that delegate to it.
 */
public class MemoryDataSerializationTest extends TestSuiteBase {

	/** Number of elements in the test collections. */
	private static final int SIZE = 64;

	/** Produces a collection whose values are a fixed function of the index. */
	private PackedCollection testValues() {
		PackedCollection c = new PackedCollection(shape(SIZE));
		integers(0, SIZE).multiply(0.75).add(-4.0)
				.into(c.traverseEach()).evaluate();
		return c;
	}

	/**
	 * persist() output read back through the {@link ByteBuffer} form must
	 * reproduce the original values.
	 */
	@Test(timeout = 60000)
	public void persistRoundTripThroughByteBuffer() {
		PackedCollection source = testValues();

		PackedCollection restored = new PackedCollection(shape(SIZE));
		restored.read(ByteBuffer.wrap(source.persist()));

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals("element " + i,
					source.toDouble(i), restored.toDouble(i), 0.0);
		}
	}

	/**
	 * The byte array and stream adapters delegate to the buffer form and
	 * reproduce the same values.
	 */
	@Test(timeout = 60000)
	public void persistRoundTripThroughAdapters() throws IOException {
		PackedCollection source = testValues();
		byte[] bytes = source.persist();

		PackedCollection fromArray = new PackedCollection(shape(SIZE));
		fromArray.read(bytes);

		PackedCollection fromStream = new PackedCollection(shape(SIZE));
		fromStream.read(new ByteArrayInputStream(bytes));

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals("array element " + i,
					source.toDouble(i), fromArray.toDouble(i), 0.0);
			Assert.assertEquals("stream element " + i,
					source.toDouble(i), fromStream.toDouble(i), 0.0);
		}
	}

	/**
	 * A direct buffer works as a read source — the flexibility the
	 * {@link ByteBuffer} form exists to provide. The buffer is a memory
	 * mapping of a file the values were persisted to, the form in which
	 * serialized data most often arrives directly.
	 *
	 * @throws IOException if the temporary file cannot be written or mapped
	 */
	@Test(timeout = 60000)
	public void readFromDirectBuffer() throws IOException {
		PackedCollection source = testValues();

		Path file = Files.createTempFile("memory-data", ".bin");
		PackedCollection restored = new PackedCollection(shape(SIZE));

		try {
			try (OutputStream out = Files.newOutputStream(file)) {
				source.persist(out);
			}

			try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
				MappedByteBuffer direct = channel.map(FileChannel.MapMode.READ_ONLY, 0, 8L * SIZE);
				Assert.assertTrue(direct.isDirect());
				restored.read(direct);
			}
		} finally {
			Files.deleteIfExists(file);
		}

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals("element " + i,
					source.toDouble(i), restored.toDouble(i), 0.0);
		}
	}

	/**
	 * A stream that ends before every value was read is reported with an
	 * {@link EOFException}, and the memory keeps the values it held before.
	 */
	@Test(timeout = 60000)
	public void shortStreamReadFails() throws IOException {
		PackedCollection source = testValues();
		byte[] bytes = source.persist();

		PackedCollection target = new PackedCollection(shape(SIZE));
		target.fill(7.0);

		try {
			target.read(new ByteArrayInputStream(bytes, 0, bytes.length - 1));
			Assert.fail("A short stream must not be accepted");
		} catch (EOFException e) {
			Assert.assertTrue(e.getMessage().contains(String.valueOf(bytes.length - 1)));
		}

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals("element " + i, 7.0, target.toDouble(i), 0.0);
		}
	}
}
