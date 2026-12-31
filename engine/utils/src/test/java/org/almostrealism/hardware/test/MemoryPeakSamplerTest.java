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
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * {@link MemoryPeakSampler} reports the highest tracked memory since its last reset, after the
 * memory that produced it has been released, and a reset brings the peak back down to the
 * current reading.
 */
public class MemoryPeakSamplerTest extends TestSuiteBase implements AllocationTestFeatures {
	/** The size of the buffer allocated and released, in elements. */
	private static final int SIZE = 1 << 22;

	/** How long a reading may take to settle after a release, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/**
	 * A buffer allocated and released between two readings raises the peak by its size, and the
	 * peak outlives the release until {@link MemoryPeakSampler#resetPeaks()}.
	 */
	@Test(timeout = 120000)
	public void peakOutlivesReleaseUntilReset() {
		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long before = allocatedMemory();
			assertEquals(before, sampler.trackedBytes());

			PackedCollection buffer = new PackedCollection(SIZE);
			buffer.fill(1.0);
			long bufferBytes = allocatedMemory() - before;
			assertTrue("the buffer must be tracked", bufferBytes > 0);
			sampler.sampleTracked();
			buffer.destroy();

			long after = settledAllocatedMemory(before, SETTLE_MILLIS);
			assertTrue("the peak must include the released buffer",
					sampler.getPeakTracked() >= before + bufferBytes);

			MemoryPeakSampler.Reading reading = sampler.settle();
			assertTrue(reading.peakTracked() >= before + bufferBytes);
			assertTrue(reading.tracked() <= after);
			assertTrue(reading.row("stage", 0).startsWith("| stage | 0.0 |"));

			sampler.resetPeaks();
			assertTrue("a reset must drop the released buffer from the peak",
					sampler.getPeakTracked() < before + bufferBytes);
		}
	}

	/**
	 * A buffer allocated and released at once, with no sample taken while it is held, still raises
	 * the peak by its size, because the providers record their own peak at every allocation.
	 */
	@Test(timeout = 120000)
	public void briefAllocationRaisesPeak() {
		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long before = allocatedMemory();
			sampler.resetPeaks();

			PackedCollection buffer = new PackedCollection(SIZE);
			long bufferBytes = allocatedMemory() - before;
			buffer.destroy();

			assertTrue("the buffer must be tracked", bufferBytes > 0);
			assertTrue("the peak must include a buffer released before any sample",
					sampler.getPeakTracked() >= before + bufferBytes);
		}
	}
}
