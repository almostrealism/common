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

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/**
 * A read-only mapping of one file, shared by every piece of memory reading
 * from it.
 *
 * <p>A file is mapped once however many ranges of it are being read: a store
 * that keeps many records in one file would otherwise map that file once per
 * record, spending address space and descriptors on ranges that already share
 * a mapping. The mapping is closed when the last reader releases it.</p>
 *
 * <p>The mapping counts its readers rather than tracking their identities, so
 * a reader must {@link #release()} exactly once for every {@link #of} that
 * handed it out. Whatever holds the mapping owns that pairing.</p>
 *
 * <p>One {@link MappedByteBuffer} addresses at most {@link Integer#MAX_VALUE}
 * bytes, and the shards of a large checkpoint are bigger than that. A larger
 * file is therefore mapped as overlapping windows: one starts every
 * {@link #WINDOW_STRIDE} bytes and runs for up to twice that, so any range no
 * longer than the stride lies wholly inside the window that starts at or
 * before it. {@link #range} reads through the window that holds a range, and
 * {@link #buffer()} serves a file small enough to be one window.</p>
 */
public class FileMapping {
	/**
	 * Distance between the starts of consecutive windows of a file too large
	 * for one mapping, and the longest range {@link #range} can read from such
	 * a file wherever the range starts.
	 */
	public static final long WINDOW_STRIDE = 1L << 30;

	/** Mappings currently held, keyed by file path and byte order. */
	private static final Map<String, FileMapping> mappings = new HashMap<>();

	/** The mapped file, retained for reporting. */
	private final File file;

	/** Size of the file in bytes. */
	private final long size;

	/** Byte order every view of the mapping reads values in. */
	private final ByteOrder order;

	/**
	 * The windows, the one at index {@code i} starting at byte
	 * {@code i * WINDOW_STRIDE}; a file that fits one mapping has a single
	 * window holding all of it. {@code null} once every reader has released
	 * the mapping.
	 */
	private MappedByteBuffer[] windows;

	/** Number of readers currently holding this mapping. */
	private int readers;

	/**
	 * Maps the given file in its entirety, read-only: as one window if it fits
	 * a single mapping, and otherwise as overlapping windows.
	 *
	 * @param file  the file to map
	 * @param order byte order the file's values are stored in
	 * @throws UncheckedIOException if the file cannot be mapped
	 */
	protected FileMapping(File file, ByteOrder order) {
		this.file = file;
		this.order = order;

		try (FileChannel channel = FileChannel.open(file.toPath(),
				StandardOpenOption.READ)) {
			this.size = channel.size();

			int count = size <= Integer.MAX_VALUE ? 1 :
					(int) ((size + WINDOW_STRIDE - 1) / WINDOW_STRIDE);
			this.windows = new MappedByteBuffer[count];

			for (int i = 0; i < count; i++) {
				long start = i * WINDOW_STRIDE;
				long length = Math.min(size - start, Integer.MAX_VALUE);
				windows[i] = channel.map(FileChannel.MapMode.READ_ONLY, start, length);
				windows[i].order(order);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to map " + file, e);
		}

		this.readers = 1;
	}

	/**
	 * Returns the mapping of the given file, creating it if this is the first
	 * reader and recording another reader if it is not.
	 *
	 * <p>Every caller reading one file shares one mapping, so a store holding
	 * many records in a file spends one mapping on it rather than one per
	 * record. The caller must {@link #release()} exactly once when finished.</p>
	 *
	 * @param file  the file to read
	 * @param order byte order the file's values are stored in
	 * @return the mapping to read through
	 */
	public static synchronized FileMapping of(File file, ByteOrder order) {
		String key = file.getAbsolutePath() + ":" + order;
		FileMapping existing = mappings.get(key);

		if (existing != null && existing.isMapped()) {
			existing.retain();
			return existing;
		}

		FileMapping created = new FileMapping(file, order);
		mappings.put(key, created);
		return created;
	}

	/**
	 * Returns how many files are currently mapped.
	 *
	 * <p>A mapping costs address space and a descriptor whatever is being read
	 * through it, so this is the figure to look at when either is under
	 * pressure. Many readers of one file count once.</p>
	 *
	 * @return the number of mappings held
	 */
	public static synchronized int getMappedFileCount() {
		mappings.values().removeIf(mapping -> !mapping.isMapped());
		return mappings.size();
	}

	/** Returns the mapped file. */
	public File getFile() { return file; }

	/** Returns the number of readers currently holding this mapping. */
	public synchronized int getReaders() { return readers; }

	/** Returns the size of the mapped file in bytes. */
	public long getSize() { return size; }

	/** Returns whether this mapping is still held by at least one reader. */
	public synchronized boolean isMapped() { return windows != null; }

	/**
	 * Returns the whole file as one buffer, which only a file that fits a
	 * single mapping has.
	 *
	 * @return the mapped bytes
	 * @throws IllegalStateException if every reader has released this mapping,
	 *                               or the file is larger than one mapping
	 *                               addresses, so it must be read by
	 *                               {@link #range}
	 */
	public ByteBuffer buffer() {
		MappedByteBuffer[] current = mapped();

		if (current.length > 1) {
			throw new IllegalStateException(file + " is " + size + " bytes; a single " +
					"mapping addresses at most " + Integer.MAX_VALUE + ", so it is read " +
					"by ranges");
		}

		return current[0];
	}

	/**
	 * Returns a view of a range of the file, in the mapping's byte order, whose
	 * position 0 is the range's first byte. The view reads the mapping, so it is
	 * valid only until the mapping is released.
	 *
	 * @param offset position of the range's first byte within the file
	 * @param length number of bytes in the range
	 * @return the range's bytes
	 * @throws IllegalStateException     if every reader has released this mapping
	 * @throws IndexOutOfBoundsException if the range is not within the file
	 * @throws IllegalArgumentException  if the file is larger than one mapping
	 *                                   addresses and the range, longer than
	 *                                   {@link #WINDOW_STRIDE}, lies in no
	 *                                   single window
	 */
	public ByteBuffer range(long offset, long length) {
		MappedByteBuffer[] current = mapped();

		if (offset < 0 || length < 0 || offset > size || length > size - offset) {
			throw new IndexOutOfBoundsException("Range of " + length + " bytes at " + offset +
					" is outside " + file + ", which is " + size + " bytes");
		}

		int window = current.length == 1 ? 0 :
				(int) Math.min(offset / WINDOW_STRIDE, current.length - 1);
		long within = offset - (long) window * WINDOW_STRIDE;

		if (within + length > current[window].capacity()) {
			throw new IllegalArgumentException("Range of " + length + " bytes at " + offset +
					" in " + file + " lies in no single mapping; a range of a file this large " +
					"can be at most " + WINDOW_STRIDE + " bytes");
		}

		return current[window].slice((int) within, (int) length).order(order);
	}

	/**
	 * Returns the windows, failing if the mapping has been released.
	 *
	 * @return the windows
	 * @throws IllegalStateException if every reader has released this mapping
	 */
	private MappedByteBuffer[] mapped() {
		MappedByteBuffer[] current = windows;

		if (current == null) {
			throw new IllegalStateException("Mapping of " + file + " has been released");
		}

		return current;
	}

	/** Records another reader of this mapping. */
	private synchronized void retain() {
		if (windows == null) {
			throw new IllegalStateException("Mapping of " + file + " has been released");
		}

		readers++;
	}

	/**
	 * Records that one reader is finished, releasing the mapping when it was
	 * the last.
	 *
	 * <p>Releasing drops the reference; the operating system reclaims the
	 * mapping itself once the buffer is collected. Nothing is written back, so
	 * a mapping that outlives its release costs address space and never
	 * correctness.</p>
	 *
	 * @return whether this release was the last
	 */
	public synchronized boolean release() {
		if (windows == null) return false;

		readers--;
		if (readers > 0) return false;

		windows = null;
		return true;
	}
}
