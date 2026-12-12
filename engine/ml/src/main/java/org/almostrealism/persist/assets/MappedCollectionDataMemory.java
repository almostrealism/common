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

package org.almostrealism.persist.assets;

import org.almostrealism.hardware.mem.FileMapping;

import java.nio.ByteBuffer;

/**
 * Read-only memory backed by collection data still in the file it was written
 * to.
 *
 * <p>Nothing is parsed and nothing is held: the values are read from a mapping
 * of the file, which is to say from the operating system's page cache, which
 * reclaims them under pressure without asking. Data no kernel wants never
 * reaches a device, and data nothing reads never reaches the Java heap at
 * all.</p>
 *
 * <p>The file remains an ordinary protobuf asset. Reading it this way is an
 * additional way to read it, not a different format — anything able to read
 * protobuf still reads the same file.</p>
 *
 * @see CollectionDataReference
 * @see CollectionDataMemoryProvider
 */
public class MappedCollectionDataMemory extends CollectionDataMemory {
	/** Where the values are, and what they are. */
	private final CollectionDataReference reference;

	/** The mapping the values are read through; {@code null} once destroyed. */
	private FileMapping mapping;

	/**
	 * The values' bytes within the mapping, position 0 being the first value's;
	 * {@code null} once destroyed.
	 */
	private ByteBuffer values;

	/**
	 * Creates memory over the values the given reference locates.
	 *
	 * <p>The memory takes ownership of the reader of {@code mapping} the caller
	 * obtained, and releases it when destroyed. If the reference locates values
	 * the mapping cannot provide (a malformed checkpoint whose range lies outside
	 * the file, or one too long for a window of a large file), no memory is
	 * created, so the reader is released here before the failure propagates.</p>
	 *
	 * @param provider  the managing provider
	 * @param reference where the values are
	 * @param mapping   the mapping to read them through, whose reader this memory owns
	 * @throws IndexOutOfBoundsException if the values are not within the mapped file
	 * @throws IllegalArgumentException  if the values lie in no single window of the mapping
	 */
	protected MappedCollectionDataMemory(CollectionDataMemoryProvider provider,
										 CollectionDataReference reference,
										 FileMapping mapping) {
		super(provider);
		this.reference = reference;

		try {
			this.values = mapping.range(reference.getValueOffset(), reference.getValueLength());
		} catch (RuntimeException e) {
			mapping.release();
			throw e;
		}

		this.mapping = mapping;
	}

	/** Returns where the values are, and what they are. */
	public CollectionDataReference getReference() { return reference; }

	@Override
	public int getLength() { return reference.getCount(); }

	@Override
	protected double valueAt(int index) {
		ByteBuffer current = values;

		if (current == null) {
			throw new IllegalStateException("Memory has been destroyed");
		}

		if (index < 0 || index >= reference.getCount()) {
			throw new IndexOutOfBoundsException("Index " + index +
					" outside 0.." + (reference.getCount() - 1));
		}

		return reference.valueAt(current, index);
	}

	/**
	 * Releases this memory's claim on the file. The mapping goes when nothing
	 * is reading it any more.
	 */
	@Override
	protected void destroy() {
		FileMapping released = mapping;
		mapping = null;
		values = null;
		if (released != null) released.release();
	}
}
