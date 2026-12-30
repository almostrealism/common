/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.hardware.test;

import io.almostrealism.code.Precision;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.nio.NativeMemoryProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

/**
 * A {@link NativeMemoryProvider} in calloc mode can only ask {@code Malloc} for a block of up to
 * {@link Integer#MAX_VALUE} bytes, and a direct buffer can hold no more. A larger block must be
 * refused, rather than allocated at a size that overflowed, and refused before any bytes are
 * reserved for it.
 */
public class NativeMemoryProviderCallocSizeTest extends TestSuiteBase {
	/** The provider under test, with a ceiling that never refuses an allocation. */
	private final NativeMemoryProvider provider =
			new NativeMemoryProvider(Precision.FP32, Long.MAX_VALUE, false, null, false);

	/** Destroys the provider. */
	@After
	public void destroyProvider() {
		provider.destroy();
	}

	/**
	 * A block one element past the largest calloc request is refused before anything is
	 * reserved, leaves nothing counted, does not raise the peak, and does not prevent a later
	 * allocation.
	 */
	@Test(timeout = 120000)
	public void blockLargerThanCallocCanProvideIsRefused() {
		int elements = Integer.MAX_VALUE / 4 + 1;
		long bytes = 4L * elements;
		Assert.assertTrue(bytes > Integer.MAX_VALUE);

		Assert.assertThrows(ArithmeticException.class, () -> provider.allocate(elements));
		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertEquals(0, provider.getAllocatedCount());
		Assert.assertEquals(0, provider.getPeakAllocatedMemory());

		RAM block = provider.allocate(256);
		Assert.assertEquals(1024, block.getSize());
		Assert.assertEquals(1024, provider.getAllocatedMemory());

		provider.deallocate(256, block);
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/**
	 * A direct buffer cannot hold more than {@link Integer#MAX_VALUE} bytes either, so in direct
	 * mode the same block is refused before anything is reserved, instead of being created at a
	 * capacity that overflowed.
	 */
	@Test(timeout = 120000)
	public void blockLargerThanDirectBufferCanHoldIsRefused() {
		NativeMemoryProvider direct =
				new NativeMemoryProvider(Precision.FP32, Long.MAX_VALUE, false, null, true);

		try {
			Assert.assertThrows(ArithmeticException.class, () -> direct.allocate(Integer.MAX_VALUE / 4 + 1));
			Assert.assertEquals(0, direct.getAllocatedMemory());
			Assert.assertEquals(0, direct.getAllocatedCount());
			Assert.assertEquals(0, direct.getPeakAllocatedMemory());
		} finally {
			direct.destroy();
		}
	}

	/**
	 * A direct buffer whose size in bytes would overflow to a small positive number is refused,
	 * rather than created with that small capacity, and leaves nothing counted.
	 */
	@Test(timeout = 120000)
	public void bufferWhoseSizeOverflowsIsRefused() {
		int elements = (1 << 30) + 1;
		Assert.assertTrue((int) (4L * elements) > 0);

		NativeMemoryProvider direct =
				new NativeMemoryProvider(Precision.FP32, Long.MAX_VALUE, false, null, true);

		try {
			Assert.assertThrows(ArithmeticException.class, () -> direct.allocate(elements));
			Assert.assertEquals(0, direct.getAllocatedMemory());
			Assert.assertEquals(0, direct.getAllocatedCount());
		} finally {
			direct.destroy();
		}
	}
}
