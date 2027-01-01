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

import java.util.concurrent.atomic.AtomicReference;

/**
 * The bytes a memory provider has reserved against its ceiling: how many are reserved now,
 * and the most that have been reserved at once.
 *
 * <p>The two figures change together, in a single compare-and-set of one immutable pair. Every
 * method may be called from any thread without a lock, and each takes effect at one instant, so
 * that at every instant:</p>
 * <ul>
 *   <li>the reserved bytes are exactly the reservations made and not yet released; no update is
 *       lost, and concurrent reservations never exceed the ceiling together (only
 *       {@link #revise(long, long)}, for a block that already exists, may pass it);</li>
 *   <li>the peak is exactly the largest reserved total since this budget was created or since
 *       the last {@link #resetPeak()}, and so is never below the reserved bytes. A reservation
 *       that races with a reset is counted wholly before it or wholly after it.</li>
 * </ul>
 *
 * <p>Reading {@link #getReserved()} and then {@link #getPeak()} is two readings, between which
 * other threads may reserve, release or reset.</p>
 *
 * @see HardwareMemoryProvider
 */
class MemoryBudget {
	/** The most bytes that may be reserved at once. */
	private final long max;

	/** The current totals, only ever replaced as a whole. */
	private final AtomicReference<Totals> totals = new AtomicReference<>(new Totals(0, 0));

	/**
	 * Creates a budget with nothing reserved.
	 *
	 * @param max the most bytes that may be reserved at once
	 */
	MemoryBudget(long max) {
		this.max = max;
	}

	/**
	 * Reserves {@code bytes} if they fit under the ceiling along with everything already
	 * reserved. A successful reservation is returned with {@link #release(long)}.
	 *
	 * @param bytes the bytes to reserve
	 * @return whether the bytes were reserved
	 * @throws IllegalArgumentException if {@code bytes} is negative
	 */
	boolean tryReserve(long bytes) {
		if (bytes < 0) throw new IllegalArgumentException("Cannot reserve " + bytes + " bytes");

		Totals current;

		do {
			current = totals.get();
			if (bytes > max - current.reserved()) return false;
		} while (!totals.compareAndSet(current, current.plus(bytes)));

		return true;
	}

	/**
	 * Returns {@code bytes} reserved earlier. The peak is unaffected.
	 *
	 * @param bytes the bytes to return
	 * @throws IllegalArgumentException if {@code bytes} is negative or more than is reserved
	 */
	void release(long bytes) {
		totals.updateAndGet(current -> current.minus(bytes));
	}

	/**
	 * Replaces an earlier reservation with the size the block it was made for turned out to have.
	 * The block already exists, so this succeeds even when the new size exceeds the ceiling.
	 *
	 * @param reserved the bytes reserved earlier
	 * @param actual   the bytes to have reserved instead
	 * @throws IllegalArgumentException if either is negative, or {@code reserved} is more than is
	 *                                  reserved
	 */
	void revise(long reserved, long actual) {
		if (actual < 0) throw new IllegalArgumentException("Cannot reserve " + actual + " bytes");
		totals.updateAndGet(current -> current.minus(reserved).plus(actual));
	}

	/** Returns the bytes reserved now. */
	long getReserved() { return totals.get().reserved(); }

	/** Returns the most bytes reserved at once since creation or the last {@link #resetPeak()}. */
	long getPeak() { return totals.get().peak(); }

	/** Returns the most bytes that may be reserved at once. */
	long getMax() { return max; }

	/** Starts a new measurement of the peak, from the bytes reserved now. */
	void resetPeak() {
		totals.updateAndGet(current -> new Totals(current.reserved(), current.reserved()));
	}

	/**
	 * The reserved bytes and their peak at one instant.
	 *
	 * @param reserved the bytes reserved
	 * @param peak     the most bytes reserved at once
	 */
	private record Totals(long reserved, long peak) {
		/**
		 * Returns the totals after reserving more bytes.
		 *
		 * @param bytes the bytes reserved
		 * @return the new totals
		 */
		Totals plus(long bytes) {
			return new Totals(reserved + bytes, Math.max(peak, reserved + bytes));
		}

		/**
		 * Returns the totals after returning bytes, which leaves the peak as it is.
		 *
		 * @param bytes the bytes returned
		 * @return the new totals
		 * @throws IllegalArgumentException if {@code bytes} is negative or more than is reserved
		 */
		Totals minus(long bytes) {
			if (bytes < 0 || bytes > reserved) {
				throw new IllegalArgumentException("Cannot release " + bytes + " of " +
						reserved + " reserved bytes");
			}

			return new Totals(reserved - bytes, peak);
		}
	}
}
