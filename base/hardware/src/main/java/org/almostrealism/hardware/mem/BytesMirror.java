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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.hardware.MemoryData;

/**
 * A {@link Bytes} root presenting the backing memory of another {@link MemoryData}, its
 * source, in memory order, and following that source wherever its memory is.
 *
 * <p>Unlike a {@link BytesView}, which is bound to the {@link Memory} it was created around,
 * a mirror reads the source's {@link MemoryData#getMem() memory} and {@link MemoryData#getOffset()
 * offset} each time it is asked, so it stays correct after the source is
 * {@link MemoryData#reallocate(MemoryProvider) reallocated} or {@link MemoryData#reassign(Memory)
 * reassigned}. Moving the mirror moves its source: reallocation and reassignment are forwarded
 * to it, so data written through the mirror is never stranded in memory the source no longer
 * uses. The mirror spans the source's {@link MemoryData#getDelegatedLength() delegated length},
 * the extent of the memory the source stores, and never deallocates that memory.</p>
 *
 * <p>The mirror carries no ordering of its own. It exists so that a view can address the
 * stored positions of an ordered collection directly, through an ordering of its own, rather
 * than through the source's ordering.</p>
 */
public class BytesMirror extends Bytes {
	/** The data whose backing memory this mirror presents. */
	private final MemoryData source;

	/**
	 * Creates a mirror of the backing memory of the given data.
	 *
	 * <p>The source must store its elements itself or address an unordered delegate: a view
	 * that reads its memory through an ordering inherited from its delegates has no contiguous
	 * region of its own, so its delegated length does not describe the memory it reads, and a
	 * mirror of it could read or move memory outside the backing allocation. Mirror the
	 * {@link MemoryData#getRootDelegate() root} of such a view instead.</p>
	 *
	 * @param source the data whose backing memory to present
	 * @throws IllegalArgumentException if the source reads its memory through an ordering of its
	 *                                  delegates
	 */
	public BytesMirror(MemoryData source) {
		super(source.getMem(), source.getDelegatedLength(), false);
		if (source.hasInheritedOrdering()) {
			throw new IllegalArgumentException("Cannot mirror a view that reads its memory through " +
					"an ordering of its delegates; mirror its root delegate instead");
		}

		this.source = source;
	}

	/** Returns the data whose backing memory this mirror presents. */
	public MemoryData getSource() { return source; }

	/** Returns the current backing memory of the {@link #getSource() source}. */
	@Override
	public Memory getMem() { return source.getMem(); }

	/** Returns the current offset of the {@link #getSource() source} within its memory. */
	@Override
	public int getOffset() { return source.getOffset(); }

	/** Moves the {@link #getSource() source} to the given provider, which this mirror follows. */
	@Override
	public void reallocate(MemoryProvider<?> provider) {
		source.reallocate(provider);
	}

	/** Gives the {@link #getSource() source} the given memory, which this mirror follows. */
	@Override
	public void reassign(Memory mem) {
		source.reassign(mem);
	}
}
