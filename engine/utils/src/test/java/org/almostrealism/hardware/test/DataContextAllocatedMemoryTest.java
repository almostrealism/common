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

import io.almostrealism.code.DataContext;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link DataContext#getAllocatedMemory()}: the context reports the storage its memory
 * providers hold, which grows by at least the size of a new collection while it is alive and
 * falls back when the collection is destroyed.
 */
public class DataContextAllocatedMemoryTest extends TestSuiteBase {
	/** Elements of the collection allocated by the tests, large enough to need its own block. */
	private static final int ELEMENTS = 1024 * 1024;

	/** The context's figure is the sum of what each of its memory providers reports. */
	@Test(timeout = 60000)
	public void allocatedMemoryIsTheSumOfTheProviders() {
		DataContext<?> context = Hardware.getLocalHardware().getDataContext();
		try (PackedCollection held = new PackedCollection(ELEMENTS)) {
			long sum = 0;
			for (MemoryProvider<?> provider : context.getMemoryProviders()) {
				sum += provider.getAllocatedMemory();
			}

			Assert.assertEquals(sum, context.getAllocatedMemory());
			Assert.assertTrue("a live collection is counted", context.getAllocatedMemory() > 0);
		}
	}

	/** Allocating a collection raises the figure by at least its size; destroying it lowers it again. */
	@Test(timeout = 60000)
	public void allocatedMemoryFollowsACollection() {
		DataContext<?> context = Hardware.getLocalHardware().getDataContext();
		long bytes = (long) ELEMENTS * context.getPrecision().bytes();

		long before = context.getAllocatedMemory();
		PackedCollection collection = new PackedCollection(ELEMENTS);
		long during = context.getAllocatedMemory();
		collection.destroy();
		long after = context.getAllocatedMemory();

		Assert.assertTrue("allocated " + bytes + " bytes but the figure went from " + before + " to " + during,
				during - before >= bytes);
		Assert.assertTrue("destroying the collection releases its storage (" + during + " -> " + after + ")",
				during - after >= bytes);
	}
}
