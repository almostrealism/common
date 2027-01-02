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

package org.almostrealism.hardware.cl;

import org.jocl.cl_command_queue;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

/**
 * The block sizes {@link CLMemoryProvider} accepts. A size OpenCL cannot provide is refused
 * before any bytes are reserved and before the OpenCL context is used, so the provider under
 * test has no context, its queue refers to no device's, and these tests need no OpenCL device.
 * Like the other tests of this module, this does not extend {@code TestSuiteBase}, which belongs
 * to a module above it.
 */
public class CLMemoryProviderSizeTest {
	/** The number of bytes in one element. */
	private static final int NUMBER_SIZE = 4;

	/** The most elements that fit in {@link Integer#MAX_VALUE} bytes. */
	private static final int MAX_ELEMENTS = Integer.MAX_VALUE / NUMBER_SIZE;

	/** The provider under test, with a ceiling that never refuses an allocation. */
	private final CLMemoryProvider provider = new CLMemoryProvider(null, new cl_command_queue(),
			NUMBER_SIZE, Long.MAX_VALUE, CLMemoryProvider.Location.DEVICE);

	/** Destroys the provider. */
	@After
	public void destroyProvider() {
		provider.destroy();
	}

	/** The size of an acceptable block is its elements times their size, up to the limit. */
	@Test(timeout = 30000)
	public void acceptedSizesAreExact() {
		Assert.assertEquals(NUMBER_SIZE, provider.getAllocationSize(1));
		Assert.assertEquals((long) NUMBER_SIZE * MAX_ELEMENTS, provider.getAllocationSize(MAX_ELEMENTS));
	}

	/**
	 * A block over {@link Integer#MAX_VALUE} bytes is refused, whether its size would overflow an
	 * int to a negative number or to a small positive one, and nothing is counted for it.
	 */
	@Test(timeout = 30000)
	public void blockBeyondLimitIsRefused() {
		int wrapsPositive = (1 << 30) + 1;
		Assert.assertTrue(NUMBER_SIZE * wrapsPositive > 0);

		for (int elements : new int[] { MAX_ELEMENTS + 1, wrapsPositive, Integer.MAX_VALUE }) {
			Assert.assertThrows(ArithmeticException.class, () -> provider.allocate(elements));
			assertNothingCounted();
		}
	}

	/** A block of no elements, or of a negative number of them, is refused and not counted. */
	@Test(timeout = 30000)
	public void blockWithoutElementsIsRefused() {
		for (int elements : new int[] { 0, -1, Integer.MIN_VALUE }) {
			Assert.assertThrows(IllegalArgumentException.class, () -> provider.allocate(elements));
			assertNothingCounted();
		}
	}

	/** A provider without the queue it zeroes new buffers on is refused when it is created. */
	@Test(timeout = 30000)
	public void missingQueueIsRefused() {
		Assert.assertThrows(NullPointerException.class, () -> new CLMemoryProvider(null, null,
				NUMBER_SIZE, Long.MAX_VALUE, CLMemoryProvider.Location.DEVICE));
	}

	/** Asserts that no block is tracked and that no bytes were ever reserved. */
	private void assertNothingCounted() {
		Assert.assertEquals(0, provider.getAllocatedCount());
		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertEquals(0, provider.getPeakAllocatedMemory());
	}
}
