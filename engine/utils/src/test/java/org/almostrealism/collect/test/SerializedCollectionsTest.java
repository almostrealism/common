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

package org.almostrealism.collect.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.SerializedCollections;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Round-trip tests for {@link PackedCollection#save(java.io.OutputStream)} and
 * {@link PackedCollection#loadCollections(InputStream)}.
 *
 * <p>The loader treated {@link InputStream#available()} {@code <= 0} as the end of the
 * stream. That method only estimates how much can be read without blocking, so a stream
 * that under-reports it lost collections without any error: a
 * {@link SequenceInputStream} reports 0 at the boundary between its parts, and a stream
 * that does not override it always reports 0.</p>
 */
public class SerializedCollectionsTest extends TestSuiteBase {

	/** A stream that implements only {@link InputStream#read()}, so {@code available()} is always 0. */
	private static final class ReadOnlyStream extends InputStream {
		/** The bytes being read. */
		private final ByteArrayInputStream source;

		/** Whether {@link #close()} has been called. */
		private boolean closed;

		/**
		 * Creates a stream over the given bytes.
		 *
		 * @param bytes  the bytes to read
		 * @param length how many of the bytes, from the start, the stream holds
		 */
		private ReadOnlyStream(byte[] bytes, int length) {
			this.source = new ByteArrayInputStream(bytes, 0, length);
		}

		@Override
		public int read() {
			return source.read();
		}

		@Override
		public void close() {
			closed = true;
		}
	}

	/**
	 * Serializes a collection to bytes.
	 *
	 * @param collection the collection to save
	 * @return the serialized bytes
	 * @throws IOException if the collection cannot be written
	 */
	private byte[] bytes(PackedCollection collection) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		collection.save(out);
		return out.toByteArray();
	}

	/**
	 * Collects every collection an iterable yields.
	 *
	 * @param collections the collections to read
	 * @return the collections in order
	 */
	private List<PackedCollection> all(Iterable<PackedCollection> collections) {
		List<PackedCollection> result = new ArrayList<>();
		collections.forEach(result::add);
		return result;
	}

	/**
	 * Asserts that a loaded collection has the shape and values of the original.
	 *
	 * @param expected the collection that was saved
	 * @param actual   the collection that was loaded
	 */
	private void assertSameContent(PackedCollection expected, PackedCollection actual) {
		Assert.assertEquals(expected.getShape(), actual.getShape());
		Assert.assertArrayEquals(expected.toArray(), actual.toArray(), 0.0);
	}

	/**
	 * Two collections read through a {@link SequenceInputStream} both come back. Before
	 * the fix only the first was loaded, because {@code available()} is 0 at the boundary.
	 */
	@Test(timeout = 60000)
	public void loadsAcrossSequenceBoundary() throws IOException {
		PackedCollection first = PackedCollection.of(1.0, 2.0, 3.0);
		PackedCollection second = PackedCollection.of(4.0, 5.0, 6.0, 7.0).reshape(2, 2);

		InputStream in = new SequenceInputStream(
				new ByteArrayInputStream(bytes(first)),
				new ByteArrayInputStream(bytes(second)));

		List<PackedCollection> loaded = all(PackedCollection.loadCollections(in));
		Assert.assertEquals(2, loaded.size());
		assertSameContent(first, loaded.get(0));
		assertSameContent(second, loaded.get(1));
	}

	/**
	 * A collection read through a stream that never reports anything available comes
	 * back, and the stream is closed once the sequence ends. Before the fix no
	 * collection was loaded.
	 */
	@Test(timeout = 60000)
	public void loadsFromStreamWithoutAvailable() throws IOException {
		PackedCollection original = PackedCollection.of(8.0, 9.0);
		byte[] bytes = bytes(original);
		ReadOnlyStream in = new ReadOnlyStream(bytes, bytes.length);

		List<PackedCollection> loaded = all(PackedCollection.loadCollections(in));
		Assert.assertEquals(1, loaded.size());
		assertSameContent(original, loaded.get(0));
		Assert.assertTrue(in.closed);
	}

	/**
	 * A stream that ends part of the way through a collection is reported as an error
	 * and closed, rather than silently dropping the partial collection.
	 */
	@Test(timeout = 60000)
	public void truncatedStreamFailsAndCloses() throws IOException {
		byte[] full = bytes(PackedCollection.of(1.0, 2.0, 3.0));
		ReadOnlyStream in = new ReadOnlyStream(full, full.length - 4);

		SerializedCollections.Records records = PackedCollection.loadCollections(in).iterator();
		Assert.assertTrue(records.hasNext());
		try {
			records.next();
			Assert.fail("A truncated collection must not be returned");
		} catch (UncheckedIOException e) {
			Assert.assertTrue(e.getCause() instanceof EOFException);
		}

		Assert.assertTrue(in.closed);
		Assert.assertFalse(records.hasNext());
	}

	/**
	 * A collection whose serialized shape is malformed (a dimension too large to
	 * represent) fails with the runtime error the shape decoder reports, and the stream
	 * is closed before that error reaches the caller.
	 */
	@Test(timeout = 60000)
	public void malformedHeaderFailsAndCloses() throws IOException {
		ByteArrayOutputStream header = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(header)) {
			out.writeInt(1);
			out.writeInt(0);
			out.writeLong(Long.MAX_VALUE);
		}

		byte[] bytes = header.toByteArray();
		ReadOnlyStream in = new ReadOnlyStream(bytes, bytes.length);

		SerializedCollections.Records records = PackedCollection.loadCollections(in).iterator();
		Assert.assertTrue(records.hasNext());
		try {
			records.next();
			Assert.fail("A collection with a malformed shape must not be returned");
		} catch (UnsupportedOperationException e) {
			Assert.assertTrue(in.closed);
		}

		Assert.assertTrue(in.closed);
		Assert.assertFalse(records.hasNext());
	}

	/**
	 * {@link PackedCollection#load(DataInputStream)} reports a stream that ends part of
	 * the way through the values with an {@link EOFException}, rather than returning a
	 * partly filled collection.
	 */
	@Test(timeout = 60000)
	public void loadFailsOnTruncatedValues() throws IOException {
		byte[] full = bytes(PackedCollection.of(1.0, 2.0, 3.0));

		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(full, 0, full.length - 1))) {
			PackedCollection.load(in);
			Assert.fail("A truncated collection must not be returned");
		} catch (EOFException e) {
			Assert.assertNotNull(e);
		}
	}

	/**
	 * A stream can be iterated once; a second iterator is refused instead of reading
	 * from the stream the first iterator already consumed and closed.
	 */
	@Test(timeout = 60000)
	public void streamIsIteratedOnce() throws IOException {
		SerializedCollections collections = PackedCollection.loadCollections(
				new ByteArrayInputStream(bytes(PackedCollection.of(1.0))));

		Assert.assertEquals(1, all(collections).size());

		try {
			collections.iterator();
			Assert.fail("A second iterator over one stream must be refused");
		} catch (IllegalStateException e) {
			Assert.assertNotNull(e.getMessage());
		}
	}

	/**
	 * A file can be iterated repeatedly, each iteration reading every collection.
	 * Before the fix every iteration shared one stream, so the second found it closed.
	 */
	@Test(timeout = 60000)
	public void fileIsIteratedRepeatedly() throws IOException {
		PackedCollection first = PackedCollection.of(1.0, 2.0);
		PackedCollection second = PackedCollection.of(3.0);

		File file = File.createTempFile("serialized-collections", ".bin");
		file.deleteOnExit();

		try (FileOutputStream out = new FileOutputStream(file)) {
			out.write(bytes(first));
			out.write(bytes(second));
		}

		SerializedCollections collections = PackedCollection.loadCollections(file);

		for (int i = 0; i < 2; i++) {
			List<PackedCollection> loaded = all(collections);
			Assert.assertEquals(2, loaded.size());
			assertSameContent(first, loaded.get(0));
			assertSameContent(second, loaded.get(1));
		}
	}
}
