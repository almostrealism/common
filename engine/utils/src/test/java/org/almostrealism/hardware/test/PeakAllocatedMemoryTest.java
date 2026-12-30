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

package org.almostrealism.hardware.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;

/**
 * {@link AllocationTestFeatures#peakAllocatedMemory()} reports exactly the most native memory
 * the configured backends held at once since {@link AllocationTestFeatures#resetPeakAllocatedMemory()},
 * read from each provider's own high-water mark rather than sampled, so buffers that were
 * allocated and freed between two readings are still counted.
 */
public class PeakAllocatedMemoryTest extends TestSuiteBase implements AllocationTestFeatures {
	/** The size of the larger buffers, in elements. */
	private static final int SIZE = 1 << 20;

	/** How long a reading may take to settle after a release, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/**
	 * Two buffers held together and then freed set the peak; a smaller buffer allocated after
	 * they are gone does not raise it. After a reset the peak is what is held at that moment,
	 * and the next buffer raises it by exactly that buffer's size.
	 */
	@Test(timeout = 120000)
	public void peakAfterResetIsTheMostHeldAtOnce() {
		resetPeakAllocatedMemory();
		long start = allocatedMemory();
		assertEquals("a reset starts from what is allocated now", start, peakAllocatedMemory());

		PackedCollection first = new PackedCollection(SIZE);
		PackedCollection second = new PackedCollection(SIZE);
		long firstBytes = allocatedMemoryOf(List.of(first));
		long secondBytes = allocatedMemoryOf(List.of(second));
		assertTrue("the buffers must be tracked", firstBytes > 0 && secondBytes > 0);

		first.destroy();
		second.destroy();
		long released = settledAllocatedMemory(start, SETTLE_MILLIS);
		assertEquals("the buffers must be released", start, released);

		PackedCollection third = new PackedCollection(SIZE / 4);
		long thirdBytes = allocatedMemoryOf(List.of(third));
		third.destroy();
		settledAllocatedMemory(start, SETTLE_MILLIS);

		assertEquals("the peak is both large buffers together",
				start + firstBytes + secondBytes, peakAllocatedMemory());

		resetPeakAllocatedMemory();
		long current = allocatedMemory();
		assertEquals("a reset drops the released buffers from the peak", current, peakAllocatedMemory());

		PackedCollection fourth = new PackedCollection(SIZE / 4);
		try {
			assertEquals(thirdBytes, allocatedMemoryOf(List.of(fourth)));
			assertEquals("the next buffer raises the peak by its size",
					current + thirdBytes, peakAllocatedMemory());
		} finally {
			fourth.destroy();
		}
	}
}
