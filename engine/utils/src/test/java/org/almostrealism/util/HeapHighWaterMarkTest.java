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

package org.almostrealism.util;

import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests for {@link HeapHighWaterMark}: the peak heap usage it records over a period, the
 * collections it observes, and that it stops observing once closed.
 */
public class HeapHighWaterMarkTest extends TestSuiteBase {

	/** Size of each block allocated by the tests, in bytes. */
	private static final int BLOCK = 1 << 20;

	/**
	 * Holding 32 MB live across a collection during the period raises both marks to at least that
	 * much, and the collection is counted.
	 */
	@Test(timeout = 60000)
	public void recordsHeldAllocationAcrossCollection() {
		List<byte[]> held = new ArrayList<>();
		long peakUsed;
		long peakLive;
		long collections;

		try (HeapHighWaterMark mark = new HeapHighWaterMark()) {
			for (int i = 0; i < 32; i++) {
				held.add(new byte[BLOCK]);
			}

			long before = mark.getCollections();
			System.gc();
			waitForCollection(mark, before);
			mark.close();

			peakUsed = mark.getPeakUsedBytes();
			peakLive = mark.getPeakLiveBytes();
			collections = mark.getCollections();
		}

		Assert.assertEquals(32, held.size());
		Assert.assertTrue("collections=" + collections, collections > 0);
		Assert.assertTrue("peakUsed=" + peakUsed, peakUsed >= 32L * BLOCK);
		Assert.assertTrue("peakLive=" + peakLive, peakLive >= 32L * BLOCK);
	}

	/** Collections after the period has been closed are not counted. */
	@Test(timeout = 60000)
	public void ignoresCollectionsAfterClose() {
		HeapHighWaterMark mark = new HeapHighWaterMark();
		mark.close();
		long collections = mark.getCollections();
		long peakUsed = mark.getPeakUsedBytes();

		System.gc();
		sleepBriefly();

		Assert.assertEquals(collections, mark.getCollections());
		Assert.assertEquals(peakUsed, mark.getPeakUsedBytes());
		Assert.assertTrue("peakUsed=" + peakUsed, peakUsed > 0);
	}

	/** Closing twice is harmless: the listener is already removed and the figures are re-read. */
	@Test(timeout = 60000)
	public void closingTwiceIsHarmless() {
		HeapHighWaterMark mark = new HeapHighWaterMark();
		mark.close();
		mark.close();
		Assert.assertTrue(mark.getPeakUsedBytes() > 0);
	}

	/**
	 * Waits, for up to five seconds, until the mark has received a collection notification beyond
	 * those it had already counted, since the JVM delivers notifications asynchronously.
	 *
	 * @param mark    the high-water mark
	 * @param counted the collections the mark had counted before the awaited one was requested
	 */
	private static void waitForCollection(HeapHighWaterMark mark, long counted) {
		for (int i = 0; i < 50 && mark.getCollections() <= counted; i++) {
			sleepBriefly();
		}
	}

	/** Sleeps for 100 milliseconds. */
	private static void sleepBriefly() {
		try {
			Thread.sleep(100);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
