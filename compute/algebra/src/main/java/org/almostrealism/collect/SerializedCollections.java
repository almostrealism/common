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

package org.almostrealism.collect;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.io.UncheckedIOException;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * The sequence of {@link PackedCollection}s serialized one after another, each by
 * {@link PackedCollection#save(java.io.OutputStream)}, in a file or a stream.
 *
 * <p>Collections are read lazily as an {@link Iterator} is traversed, each by
 * {@link PackedCollection#load(DataInputStream)}. The end of the sequence is found by
 * reading ahead one byte: {@link InputStream#available()} only estimates how much can
 * be read without blocking, and a stream that under-reports it (a
 * {@link java.io.SequenceInputStream} at the boundary between its parts, or any stream
 * that does not override it) would otherwise end the sequence early.</p>
 *
 * <p>Each iterator owns the stream it reads and closes it when the sequence ends, when
 * a read fails, or when {@link Records#close()} is called by a caller that stops early.
 * A file can be iterated any number of times, each iterator opening the file afresh;
 * a stream can be read only once, so a second call to {@link #iterator()} on a stream
 * source is refused instead of resuming from wherever the first iterator stopped.</p>
 *
 * @see PackedCollection#loadCollections(File)
 * @see PackedCollection#loadCollections(InputStream)
 */
public class SerializedCollections implements Iterable<PackedCollection> {
	/** The file to read, or {@code null} when the source is {@link #stream}. */
	private final File file;

	/** The stream to read; {@code null} when reading {@link #file} or once an iterator has taken it. */
	private InputStream stream;

	/**
	 * Creates the sequence of collections serialized in a file.
	 *
	 * @param file the file to read
	 */
	public SerializedCollections(File file) {
		this.file = file;
	}

	/**
	 * Creates the sequence of collections serialized in a stream. The stream can be
	 * iterated once.
	 *
	 * @param stream the stream to read
	 */
	public SerializedCollections(InputStream stream) {
		this.file = null;
		this.stream = stream;
	}

	/**
	 * Returns an iterator over the collections, reading from a newly opened file or,
	 * the first time only, from the stream this sequence was created with.
	 *
	 * @return an iterator that owns, and closes, the stream it reads
	 * @throws UncheckedIOException if the file cannot be opened
	 * @throws IllegalStateException if the stream has already been given to an iterator
	 */
	@Override
	public synchronized Records iterator() {
		if (file != null) {
			try {
				return new Records(new FileInputStream(file));
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		if (stream == null) {
			throw new IllegalStateException("A stream of collections can only be iterated once");
		}

		InputStream in = stream;
		stream = null;
		return new Records(in);
	}

	/**
	 * An iterator over the collections in one stream, which it closes when the
	 * sequence ends or a read fails.
	 */
	public static class Records implements Iterator<PackedCollection>, AutoCloseable {
		/** The look-ahead stream the end of the sequence is detected on. */
		private final PushbackInputStream pushback;

		/** The stream the collections are decoded from, reading through {@link #pushback}. */
		private final DataInputStream in;

		/** Whether the stream has been closed, after which there are no more collections. */
		private boolean closed;

		/**
		 * Creates an iterator over the collections in a stream.
		 *
		 * @param stream the stream to read, which this iterator takes ownership of
		 */
		protected Records(InputStream stream) {
			this.pushback = new PushbackInputStream(stream);
			this.in = new DataInputStream(pushback);
		}

		/**
		 * Reports whether another collection follows, by reading ahead one byte and
		 * pushing it back. Reaching the end of the stream closes it.
		 *
		 * @return true when another collection can be read
		 * @throws UncheckedIOException if the stream cannot be read; it is closed first
		 */
		@Override
		public boolean hasNext() {
			if (closed) return false;

			try {
				int next = pushback.read();

				if (next < 0) {
					close();
					return false;
				}

				pushback.unread(next);
				return true;
			} catch (IOException e) {
				throw failure(new UncheckedIOException(e));
			}
		}

		/**
		 * Reads the next collection.
		 *
		 * @return the next collection in the stream
		 * @throws NoSuchElementException if the sequence has ended
		 * @throws UncheckedIOException if the collection cannot be read, including a
		 *         stream that ends part of the way through it; the stream is closed first
		 * @throws RuntimeException if the serialized shape is malformed (for example a
		 *         dimension of zero); the stream is closed first and the failure rethrown
		 */
		@Override
		public PackedCollection next() {
			if (!hasNext()) throw new NoSuchElementException();

			try {
				return PackedCollection.load(in);
			} catch (IOException e) {
				throw failure(new UncheckedIOException(e));
			} catch (RuntimeException e) {
				throw failure(e);
			}
		}

		/**
		 * Closes the stream, ending the sequence. Calling this more than once has no
		 * further effect.
		 */
		@Override
		public void close() {
			if (closed) return;
			closed = true;

			try {
				in.close();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		/**
		 * Closes the stream after a read failed and returns the failure to throw.
		 *
		 * @param failure the read failure
		 * @param <E> the type of the failure
		 * @return {@code failure}, with any failure to close the stream attached as suppressed
		 */
		private <E extends RuntimeException> E failure(E failure) {
			try {
				close();
			} catch (UncheckedIOException closeFailure) {
				failure.addSuppressed(closeFailure.getCause());
			}

			return failure;
		}
	}
}
