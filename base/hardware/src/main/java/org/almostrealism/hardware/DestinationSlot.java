/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.hardware;

import org.almostrealism.hardware.mem.AcceleratedProcessDetails;

import java.util.function.IntFunction;

/**
 * A single-buffer destination reuse slot for one kernel argument position.
 *
 * <p>An invocation checks the slot's buffer out with {@link #acquire(int, IntFunction)}
 * and returns it by running the release callback recorded on its
 * {@link AcceleratedProcessDetails} once the invocation's completion chain has fired.
 * While the buffer is checked out, an overlapping invocation of the same operation
 * receives {@code null} and allocates a fresh, unpooled destination — reuse is
 * opportunistic and never shares a buffer between in-flight invocations.</p>
 *
 * <p>Argument sizes are stable for a given operation in steady state, so a single
 * cached buffer per argument position captures nearly all reuse; a size change
 * destroys the cached buffer and allocates at the new size, mirroring
 * {@link org.almostrealism.hardware.mem.MemoryBankProvider}. A buffer destroyed
 * externally (its memory released elsewhere) is detected via {@link MemoryData#getMem()}
 * and replaced.</p>
 *
 * <p>Buffers are leased only while they remain internal to the invocation. The
 * output argument's buffer participates when the caller supplied an output bank
 * (the factory buffer is then staging, delivered by copy-out); when no output was
 * supplied it is what {@code evaluate()} returns to the caller, so under
 * {@link ProcessDetailsFactory#enablePortableResults} (the default) it is allocated fresh, and with
 * portable results disabled it is leased like any other — trading the
 * hold-it-indefinitely guarantee for allocation-rate and memory improvements.</p>
 */
public class DestinationSlot {
	/** The cached destination buffer, or null before first use or after destruction. */
	private MemoryData bank;
	/** Element size the cached buffer was allocated for. */
	private int size;
	/** True while the buffer is leased to an in-flight invocation. */
	private boolean inUse;

	/**
	 * Checks the slot's buffer out for one invocation, allocating or replacing it
	 * as needed.
	 *
	 * @param requestedSize the destination size for this invocation
	 * @param allocate      allocates a new destination of a given size
	 * @return the leased buffer, or {@code null} when the slot is already leased
	 *         (the caller should allocate an unpooled destination)
	 */
	public synchronized MemoryData acquire(int requestedSize, IntFunction<MemoryData> allocate) {
		if (inUse) return null;

		if (bank == null || bank.getMem() == null || size != requestedSize) {
			if (bank != null && bank.getMem() != null) {
				bank.destroy();
			}

			bank = allocate.apply(requestedSize);
			size = requestedSize;
		}

		if (bank == null) return null;

		inUse = true;
		return bank;
	}

	/** Returns the leased buffer to this slot for the next invocation. */
	public synchronized void release() {
		inUse = false;
	}

	/**
	 * Destroys the cached buffer unless it is currently leased, in which case it is
	 * abandoned to garbage collection instead of being destroyed mid-invocation.
	 */
	public synchronized void destroy() {
		if (!inUse && bank != null && bank.getMem() != null) {
			bank.destroy();
		}

		bank = null;
		size = 0;
	}
}
