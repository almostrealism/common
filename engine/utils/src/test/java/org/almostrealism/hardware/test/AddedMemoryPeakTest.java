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
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * The added memory of the providers of the configured backends
 * ({@link HardwareMemoryProvider#getAddedMemory()} and its peak) counts exactly the blocks
 * registered since the last peak reset: one released before any reading is still part of the
 * peak, one allocated before the reset never counts even when it is released meanwhile, and a
 * reset starts again from nothing.
 */
public class AddedMemoryPeakTest extends TestSuiteBase implements AllocationTestFeatures {
	/** The size of each buffer, in elements. */
	private static final int SIZE = 1 << 22;

	/** How long a reading may take to settle after a release, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/**
	 * A buffer allocated and released after the reset, with no reading taken between, raises the
	 * added peak by its whole size, and no longer counts as added once released.
	 */
	@Test(timeout = 120000)
	public void blockReleasedBeforeAnyReadingIsInThePeak() {
		resetPeakAllocatedMemory();
		long before = allocatedMemory();
		PackedCollection buffer = new PackedCollection(SIZE);
		long bufferBytes = allocatedMemory() - before;
		buffer.destroy();
		settledAllocatedMemory(before, SETTLE_MILLIS);

		assertTrue("the buffer must be counted by its provider", bufferBytes > 0);
		assertTrue("the peak must include the released buffer", peakAddedMemory() >= bufferBytes);
		assertTrue("the released buffer must no longer count", addedMemory() < bufferBytes);
	}

	/**
	 * A buffer that existed before the reset, and is released while a new buffer of the same size
	 * is held, leaves the provider total where it started, but the added memory still counts the
	 * whole of the new buffer.
	 */
	@Test(timeout = 120000)
	public void earlierBlockReleasedAfterTheResetDoesNotOffsetIt() {
		PackedCollection earlier = new PackedCollection(SIZE);
		resetPeakAllocatedMemory();

		long initial = allocatedMemory();
		PackedCollection buffer = new PackedCollection(SIZE);
		long bufferBytes = allocatedMemory() - initial;
		assertTrue("the buffer must be counted by its provider", bufferBytes > 0);

		earlier.destroy();
		long after = settledAllocatedMemory(initial, SETTLE_MILLIS);
		assertTrue("the provider total must show no growth", after - initial < bufferBytes);

		assertTrue("the added memory must count the whole buffer", addedMemory() >= bufferBytes);
		assertTrue("the peak must include the whole buffer", peakAddedMemory() >= bufferBytes);
		buffer.destroy();
	}

	/**
	 * A reset starts the added memory and its peak from nothing: a buffer allocated before it does
	 * not count, nor does releasing it afterwards lower the added memory below nothing. Providers
	 * may release asynchronously, so the release is awaited before the added memory is read.
	 */
	@Test(timeout = 120000)
	public void resetStartsFromNothing() {
		long before = allocatedMemory();
		PackedCollection buffer = new PackedCollection(SIZE);
		long held = allocatedMemory();
		assertTrue("the buffer must be counted by its provider", held > before);
		resetPeakAllocatedMemory();
		assertEquals(0, peakAddedMemory());

		buffer.destroy();
		assertTrue("the buffer must be released",
				settledAllocatedMemory(before, SETTLE_MILLIS) < held);
		assertEquals(0, addedMemory());
		assertEquals(0, peakAddedMemory());
	}
}
