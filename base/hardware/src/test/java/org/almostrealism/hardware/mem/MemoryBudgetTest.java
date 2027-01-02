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
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * {@link MemoryBudget} admits reservations only up to its ceiling, and its reserved total and
 * peak are exact however many threads reserve, release and reset at once.
 */
public class MemoryBudgetTest {

	/** A reservation is admitted up to exactly the ceiling, and a rejected one changes nothing. */
	@Test(timeout = 30000)
	public void reservesUpToTheCeiling() {
		MemoryBudget budget = new MemoryBudget(100);

		Assert.assertTrue(budget.tryReserve(60));
		Assert.assertFalse(budget.tryReserve(41));
		Assert.assertEquals(60, budget.getReserved());
		Assert.assertEquals(60, budget.getPeak());

		Assert.assertTrue(budget.tryReserve(40));
		Assert.assertFalse(budget.tryReserve(1));
		Assert.assertTrue("Reserving nothing always fits", budget.tryReserve(0));
		Assert.assertEquals(100, budget.getReserved());
	}

	/** Without a ceiling, a request near the largest {@code long} does not overflow the check. */
	@Test(timeout = 30000)
	public void checkDoesNotOverflow() {
		MemoryBudget budget = new MemoryBudget(Long.MAX_VALUE);

		Assert.assertTrue(budget.tryReserve(10));
		Assert.assertFalse(budget.tryReserve(Long.MAX_VALUE - 9));
		Assert.assertTrue(budget.tryReserve(Long.MAX_VALUE - 10));
		Assert.assertEquals(Long.MAX_VALUE, budget.getReserved());
	}

	/** Releasing lowers the reserved bytes and not the peak, which only a reset lowers. */
	@Test(timeout = 30000)
	public void onlyResetLowersThePeak() {
		MemoryBudget budget = new MemoryBudget(1000);
		budget.tryReserve(300);
		budget.tryReserve(200);
		budget.release(300);
		Assert.assertEquals(200, budget.getReserved());
		Assert.assertEquals(500, budget.getPeak());

		budget.resetPeak();
		Assert.assertEquals(200, budget.getReserved());
		Assert.assertEquals(200, budget.getPeak());
	}

	/** Revising a reservation replaces it, past the ceiling if need be, and raises the peak with it. */
	@Test(timeout = 30000)
	public void revisedReservationReplacesTheOriginal() {
		MemoryBudget budget = new MemoryBudget(100);
		budget.tryReserve(60);
		budget.tryReserve(40);

		budget.revise(40, 10);
		Assert.assertEquals(70, budget.getReserved());
		Assert.assertEquals(100, budget.getPeak());

		budget.revise(10, 50);
		Assert.assertEquals(110, budget.getReserved());
		Assert.assertEquals(110, budget.getPeak());
		Assert.assertFalse(budget.tryReserve(1));

		Assert.assertThrows(IllegalArgumentException.class, () -> budget.revise(111, 0));
		Assert.assertThrows(IllegalArgumentException.class, () -> budget.revise(10, -1));
		Assert.assertEquals(110, budget.getReserved());
	}

	/** Negative amounts, and releasing more than is reserved, are refused and change nothing. */
	@Test(timeout = 30000)
	public void refusesAmountsThatCannotBeRight() {
		MemoryBudget budget = new MemoryBudget(100);
		budget.tryReserve(10);

		Assert.assertThrows(IllegalArgumentException.class, () -> budget.tryReserve(-1));
		Assert.assertThrows(IllegalArgumentException.class, () -> budget.release(-1));
		Assert.assertThrows(IllegalArgumentException.class, () -> budget.release(11));
		Assert.assertEquals(10, budget.getReserved());

		long measurement = budget.measure(10);
		Assert.assertThrows(IllegalArgumentException.class, () -> budget.measure(-1));
		Assert.assertThrows(IllegalArgumentException.class, () -> budget.release(11, measurement));
		Assert.assertEquals(10, budget.getReserved());
		Assert.assertEquals(10, budget.getAdded());
		Assert.assertEquals(10, budget.getPeakAdded());
	}

	/**
	 * Bytes reserved for a block that never comes to exist are not added bytes, whether they are
	 * held, revised or returned, and returning them leaves those of a counted block alone.
	 */
	@Test(timeout = 30000)
	public void uncountedReservationsAreNotAdded() {
		MemoryBudget budget = new MemoryBudget(1000);
		budget.tryReserve(300);
		budget.measure(300);

		budget.tryReserve(200);
		budget.revise(200, 250);
		Assert.assertEquals(550, budget.getReserved());
		Assert.assertEquals(300, budget.getAdded());

		budget.release(250);
		Assert.assertEquals(300, budget.getReserved());
		Assert.assertEquals(300, budget.getAdded());
		Assert.assertEquals(300, budget.getPeakAdded());
	}

	/**
	 * The added bytes count only the blocks measured since the last reset: releasing a block
	 * measured before it lowers the reserved bytes but not the added bytes or their peak, and a
	 * block measured after it raises both, however little is reserved overall.
	 */
	@Test(timeout = 30000)
	public void addedBytesIgnoreReleasesOfEarlierBlocks() {
		MemoryBudget budget = new MemoryBudget(1000);
		budget.tryReserve(300);
		long earlier = budget.measure(300);

		budget.resetPeak();
		Assert.assertEquals(0, budget.getAdded());
		Assert.assertEquals(0, budget.getPeakAdded());

		budget.release(300, earlier);
		budget.tryReserve(200);
		long later = budget.measure(200);
		Assert.assertEquals(200, budget.getReserved());
		Assert.assertEquals(300, budget.getPeak());
		Assert.assertEquals(200, budget.getAdded());
		Assert.assertEquals(200, budget.getPeakAdded());

		budget.release(200, later);
		Assert.assertEquals(0, budget.getAdded());
		Assert.assertEquals(200, budget.getPeakAdded());

		budget.resetPeak();
		Assert.assertEquals(0, budget.getPeakAdded());
	}

	/**
	 * While threads reserve, count and release against a ceiling only some of them fit under, and
	 * another keeps resetting the peak, no thread ever sees more reserved than the ceiling or
	 * added bytes outside it, and once they finish nothing is left reserved or added and a reset
	 * leaves no peak.
	 */
	@Test(timeout = 60000)
	public void concurrentUpdatesAreExact() throws Exception {
		int threads = 8;
		int rounds = 20000;
		MemoryBudget budget = new MemoryBudget(20);
		CyclicBarrier start = new CyclicBarrier(threads + 1);
		ExecutorService executor = Executors.newFixedThreadPool(threads + 1);

		try {
			List<Future<?>> work = new ArrayList<>();

			for (int t = 0; t < threads; t++) {
				int bytes = t + 1;
				work.add(executor.submit(() -> {
					start.await(10, TimeUnit.SECONDS);
					for (int i = 0; i < rounds; i++) {
						if (!budget.tryReserve(bytes)) continue;
						long reserved = budget.getReserved();
						Assert.assertTrue("reserved=" + reserved, reserved >= bytes && reserved <= 20);
						Assert.assertTrue("The peak covers this reservation", budget.getPeak() >= bytes);
						long measurement = budget.measure(bytes);
						long added = budget.getAdded();
						Assert.assertTrue("added=" + added, added >= 0 && added <= 20);
						budget.release(bytes, measurement);
					}
					return null;
				}));
			}

			work.add(executor.submit(() -> {
				start.await(10, TimeUnit.SECONDS);
				for (int i = 0; i < rounds; i++) budget.resetPeak();
				return null;
			}));

			for (Future<?> f : work) f.get(50, TimeUnit.SECONDS);
		} finally {
			executor.shutdownNow();
		}

		Assert.assertEquals(0, budget.getReserved());
		Assert.assertEquals(0, budget.getAdded());
		budget.resetPeak();
		Assert.assertEquals(0, budget.getPeak());
	}
}
