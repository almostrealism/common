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
 * <p>Each {@link #resetPeak()} also starts a new <em>measurement</em>, numbered from 0 when the
 * budget is created. The bytes of a block are {@linkplain #measure(long) counted} in the
 * measurement current when the block comes to exist, and the <em>added</em> bytes are those of
 * the blocks counted in the current measurement and not yet released, with their own peak.
 * Releasing a block counted in an earlier measurement lowers the reserved bytes but not the
 * added bytes, so the added peak is the most held at once by the blocks created since the reset,
 * however much of what existed before it is released meanwhile; the reserved peak less the
 * reserved bytes at the reset would be lowered by such releases.</p>
 *
 * @see HardwareMemoryProvider
 */
class MemoryBudget {
	/** The most bytes that may be reserved at once. */
	private final long max;

	/** The measurement of a release whose bytes were never {@linkplain #measure(long) counted}. */
	static final long UNMEASURED = -1;

	/** The current totals, only ever replaced as a whole. */
	private final AtomicReference<Totals> totals = new AtomicReference<>(new Totals(0, 0, 0, 0, 0));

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
	 * Returns {@code bytes} reserved earlier for a block that was never
	 * {@linkplain #measure(long) counted}. The peaks are unaffected.
	 *
	 * @param bytes the bytes to return
	 * @throws IllegalArgumentException if {@code bytes} is negative or more than is reserved
	 */
	void release(long bytes) {
		release(bytes, UNMEASURED);
	}

	/**
	 * Returns {@code bytes} reserved earlier, for a block counted in {@code measurement}. They
	 * leave the added bytes too when that is the current measurement. The peaks are unaffected.
	 *
	 * @param bytes       the bytes to return
	 * @param measurement the measurement {@link #measure(long)} returned for the block, or
	 *                    {@link #UNMEASURED}
	 * @throws IllegalArgumentException if {@code bytes} is negative or more than is reserved
	 */
	void release(long bytes, long measurement) {
		totals.updateAndGet(current -> current.minus(bytes, measurement));
	}

	/**
	 * Counts {@code bytes}, already reserved, for a block that now exists, in the current
	 * measurement of the added bytes. The block's release passes the returned measurement to
	 * {@link #release(long, long)}.
	 *
	 * @param bytes the bytes of the block
	 * @return the measurement the bytes were counted in
	 * @throws IllegalArgumentException if {@code bytes} is negative
	 */
	long measure(long bytes) {
		if (bytes < 0) throw new IllegalArgumentException("Cannot measure " + bytes + " bytes");
		return totals.updateAndGet(current -> current.measured(bytes)).measurement();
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
		totals.updateAndGet(current -> current.minus(reserved, UNMEASURED).plus(actual));
	}

	/** Returns the bytes reserved now. */
	long getReserved() { return totals.get().reserved(); }

	/** Returns the most bytes reserved at once since creation or the last {@link #resetPeak()}. */
	long getPeak() { return totals.get().peak(); }

	/** Returns the most bytes that may be reserved at once. */
	long getMax() { return max; }

	/** Returns the bytes of the blocks counted in the current measurement and not yet released. */
	long getAdded() { return totals.get().added(); }

	/** Returns the most bytes {@link #getAdded()} has been since the current measurement began. */
	long getPeakAdded() { return totals.get().peakAdded(); }

	/**
	 * Starts a new measurement: the peak becomes the bytes reserved now, and the added bytes and
	 * their peak become 0.
	 */
	void resetPeak() {
		totals.updateAndGet(current -> new Totals(current.reserved(), current.reserved(),
				current.measurement() + 1, 0, 0));
	}

	/**
	 * The reserved bytes and the added bytes of the current measurement, with their peaks, at
	 * one instant.
	 *
	 * @param reserved    the bytes reserved
	 * @param peak        the most bytes reserved at once
	 * @param measurement the number of the current measurement
	 * @param added       the bytes of the blocks counted in the current measurement and not yet
	 *                    released
	 * @param peakAdded   the most bytes {@code added} has been
	 */
	private record Totals(long reserved, long peak, long measurement, long added, long peakAdded) {
		/**
		 * Returns the totals after reserving more bytes.
		 *
		 * @param bytes the bytes reserved
		 * @return the new totals
		 */
		Totals plus(long bytes) {
			return new Totals(reserved + bytes, Math.max(peak, reserved + bytes),
					measurement, added, peakAdded);
		}

		/**
		 * Returns the totals after counting the bytes of a block in the current measurement.
		 *
		 * @param bytes the bytes of the block
		 * @return the new totals
		 */
		Totals measured(long bytes) {
			return new Totals(reserved, peak, measurement, added + bytes,
					Math.max(peakAdded, added + bytes));
		}

		/**
		 * Returns the totals after returning bytes, which leaves the peaks as they are.
		 *
		 * @param bytes the bytes returned
		 * @param of    the measurement the bytes were counted in, or {@link #UNMEASURED}
		 * @return the new totals
		 * @throws IllegalArgumentException if {@code bytes} is negative or more than is reserved
		 */
		Totals minus(long bytes, long of) {
			if (bytes < 0 || bytes > reserved) {
				throw new IllegalArgumentException("Cannot release " + bytes + " of " +
						reserved + " reserved bytes");
			}

			return new Totals(reserved - bytes, peak, measurement,
					of == measurement ? added - bytes : added, peakAdded);
		}
	}
}
