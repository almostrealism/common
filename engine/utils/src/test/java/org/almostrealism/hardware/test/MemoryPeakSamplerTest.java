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

import io.almostrealism.code.Precision;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.nio.NativeMemoryProvider;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link MemoryPeakSampler} keeps the highest tracked memory seen since its last reset, after the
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
	 * Memory that was already garbage when the sampler started is released before its baseline
	 * is read, so that its release cannot offset what the measured stage allocates: a buffer of
	 * the same size allocated after starting raises the peak above the starting reading by its
	 * full size.
	 */
	@Test(timeout = 120000)
	public void garbageIsReleasedBeforeTheBaseline() {
		long empty = allocatedMemory();
		new PackedCollection(SIZE).fill(1.0);
		assertTrue("the abandoned buffer must still be tracked", allocatedMemory() > empty);

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long initial = sampler.trackedBytes();
			PackedCollection buffer = new PackedCollection(SIZE);
			buffer.fill(1.0);
			long bufferBytes = allocatedMemory() - initial;
			sampler.sampleTracked();

			assertTrue("the buffer must be tracked", bufferBytes > 0);
			assertTrue("the peak must rise by the whole buffer",
					sampler.getPeakTracked() - initial >= bufferBytes);
			buffer.destroy();
		}
	}

	/**
	 * A release of memory allocated before the reset does not offset the added memory of the
	 * stage: a buffer that already existed is released while a new one of the same size is held,
	 * which leaves tracked memory where it started, and the added peak is still the new buffer's
	 * whole size. Neither buffer counts once a reset has taken the new one into the baseline.
	 */
	@Test(timeout = 120000)
	public void earlierMemoryReleasedDuringStageDoesNotOffsetAdded() {
		PackedCollection earlier = new PackedCollection(SIZE);
		earlier.fill(1.0);

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			assertEquals(0, sampler.addedBytes());

			long initial = sampler.trackedBytes();
			PackedCollection buffer = new PackedCollection(SIZE);
			buffer.fill(1.0);
			long bufferBytes = (long) SIZE * Hardware.getLocalHardware().getPrecision().bytes();
			assertTrue("the buffer must be tracked", allocatedMemory() - initial >= bufferBytes);

			earlier.destroy();
			long after = settledAllocatedMemory(initial, SETTLE_MILLIS);
			assertTrue("the earlier buffer must be released", after <= initial);
			sampler.sampleTracked();

			assertTrue("the added memory must include the whole buffer",
					sampler.addedBytes() >= bufferBytes);
			assertTrue("the added peak must include the whole buffer",
					sampler.getPeakAdded() >= bufferBytes);
			assertTrue("tracked memory alone shows no growth",
					sampler.trackedBytes() - initial < bufferBytes);

			sampler.resetPeaks();
			assertEquals(0, sampler.addedBytes());
			buffer.destroy();
		}
	}

	/**
	 * The added peak keeps a buffer after it is released, and a reset drops it: a released block is
	 * no longer live, and the blocks live at the reset form the new baseline, so the peak reads 0.
	 */
	@Test(timeout = 120000)
	public void addedPeakOutlivesReleaseUntilReset() {
		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long initial = sampler.trackedBytes();
			PackedCollection buffer = new PackedCollection(SIZE);
			buffer.fill(1.0);
			long bufferBytes = (long) SIZE * Hardware.getLocalHardware().getPrecision().bytes();
			sampler.sampleTracked();
			buffer.destroy();
			settledAllocatedMemory(initial, SETTLE_MILLIS);

			assertTrue("the added peak must keep the released buffer",
					sampler.getPeakAdded() >= bufferBytes);

			sampler.resetPeaks();
			assertEquals(0, sampler.getPeakAdded());
		}
	}

	/**
	 * A sample taken while the backend is still freeing a block of the baseline, when the block is
	 * already claimed as freed but its bytes are still tracked, does not count that block as added.
	 * Nor does one taken after such a free has failed, which leaves the block allocated, whereas a
	 * block allocated since the reset counts throughout.
	 */
	@Test(timeout = 120000)
	public void baselineBlockBeingFreedIsNotAdded() {
		int earlierElements = 4096;
		int addedElements = 1024;
		long elementBytes = Precision.FP32.bytes();
		List<Long> tracked = new ArrayList<>();
		AtomicBoolean fail = new AtomicBoolean(true);
		AtomicReference<MemoryPeakSampler> sampling = new AtomicReference<>();

		NativeMemoryProvider provider = new NativeMemoryProvider(Precision.FP32, 1 << 20, false, null, true) {
			@Override
			protected synchronized void deallocate(NativeRef<RAM> ref) {
				if (ref.getSize() == earlierElements * elementBytes) {
					tracked.add(sampling.get().sampleTracked());
					if (fail.get()) throw new IllegalStateException("simulated");
				}

				super.deallocate(ref);
			}
		};

		try (MemoryPeakSampler sampler = new MemoryPeakSampler() {
			@Override
			public List<HardwareMemoryProvider<?>> accountingMemoryProviders() { return List.of(provider); }
		}) {
			sampling.set(sampler);
			RAM earlier = provider.allocate(earlierElements);
			sampler.resetPeaks();
			RAM added = provider.allocate(addedElements);

			Assert.assertThrows(IllegalStateException.class, () -> provider.deallocate(earlierElements, earlier));
			assertEquals(addedElements * elementBytes, sampler.addedBytes());

			fail.set(false);
			provider.deallocate(earlierElements, earlier);
			long both = (earlierElements + addedElements) * elementBytes;
			Assert.assertEquals("both blocks were tracked during each free", List.of(both, both), tracked);
			assertEquals(addedElements * elementBytes, sampler.trackedBytes());
			assertEquals(addedElements * elementBytes, sampler.getPeakAdded());

			provider.deallocate(addedElements, added);
			assertEquals(0, sampler.addedBytes());
		} finally {
			provider.destroy();
		}
	}

	/** On a backend that does not account for its allocations, every reading of memory is 0. */
	@Test(timeout = 120000)
	public void unaccountedBackendReadsZero() {
		try (MemoryPeakSampler sampler = new MemoryPeakSampler() {
			@Override
			public List<HardwareMemoryProvider<?>> accountingMemoryProviders() { return List.of(); }
		}) {
			sampler.resetPeaks();
			assertEquals(0, sampler.sampleTracked());
			assertEquals(0, sampler.addedBytes());
			assertEquals(0, sampler.getPeakAdded());
		}
	}
}
