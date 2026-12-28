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
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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
	 * A buffer allocated and released at once, with no explicit sample and well within one tick of
	 * the sampling thread, still raises the peak by its size, because the sampler reads the tracked
	 * memory at every allocation. After the sampler stops, allocations are no longer sampled.
	 */
	@Test(timeout = 120000)
	public void briefAllocationIsSampled() {
		MemoryPeakSampler sampler = new MemoryPeakSampler().start();
		long bufferBytes;
		long before;

		try {
			before = allocatedMemory();
			sampler.resetPeaks();

			PackedCollection buffer = new PackedCollection(SIZE);
			bufferBytes = allocatedMemory() - before;
			buffer.destroy();

			assertTrue("the buffer must be tracked", bufferBytes > 0);
			assertTrue("the peak must include a buffer released before any sample",
					sampler.getPeakTracked() >= before + bufferBytes);
		} finally {
			sampler.stop();
		}

		settledAllocatedMemory(before, SETTLE_MILLIS);
		sampler.resetPeaks();
		new PackedCollection(SIZE).destroy();
		assertTrue("a stopped sampler must not sample allocations",
				sampler.getPeakTracked() < before + bufferBytes);
	}

	/**
	 * An allocation listener is told of each allocation of an accounting provider while the
	 * allocating thread does not hold that provider's monitor, whichever backend the provider is,
	 * so a listener that reads the memory of several providers cannot complete a lock cycle.
	 */
	@Test(timeout = 120000)
	public void allocationListenerRunsOutsideProviderMonitor() {
		AtomicInteger calls = new AtomicInteger();
		AtomicBoolean heldMonitor = new AtomicBoolean();
		List<HardwareMemoryProvider<?>> providers = accountingMemoryProviders();
		List<Consumer<RAM>> listeners = new ArrayList<>();

		for (HardwareMemoryProvider<?> provider : providers) {
			Consumer<RAM> listener = ram -> {
				calls.incrementAndGet();
				if (Thread.holdsLock(provider)) heldMonitor.set(true);
			};

			provider.addAllocationListener(listener);
			listeners.add(listener);
		}

		try {
			new PackedCollection(SIZE).destroy();
		} finally {
			for (int i = 0; i < providers.size(); i++) {
				providers.get(i).removeAllocationListener(listeners.get(i));
			}
		}

		assertTrue("an accounting provider must tell its listeners of the allocation", calls.get() > 0);
		assertFalse("a listener must not run under its provider's monitor", heldMonitor.get());
	}

	/**
	 * A sample taken on another thread while {@link MemoryPeakSampler#resetPeaks()} is reading the
	 * current tracked memory, of more memory than the reset reads, is kept in the new peak: it
	 * postdates the reset, so the reset's own lower reading must neither drop nor overwrite it.
	 */
	@Test(timeout = 60000)
	public void sampleDuringResetIsKept() {
		long low = 100;
		long high = 500;
		AtomicLong reading = new AtomicLong(low);
		AtomicReference<Runnable> duringRead = new AtomicReference<>();

		MemoryPeakSampler sampler = new MemoryPeakSampler() {
			@Override
			public long trackedBytes() {
				long value = reading.get();
				Runnable hook = duringRead.getAndSet(null);
				if (hook != null) hook.run();
				return value;
			}
		};

		AtomicBoolean joined = new AtomicBoolean();
		duringRead.set(() -> {
			reading.set(high);
			Thread other = new Thread(sampler::sampleTracked);
			other.start();

			try {
				other.join();
				joined.set(true);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}

			reading.set(low);
		});

		sampler.resetPeaks();
		assertTrue("the other sample must complete while the reset reads", joined.get());
		assertEquals("a sample taken during a reset must be kept in the peak",
				high, sampler.getPeakTracked());

		sampler.resetPeaks();
		assertEquals("a later reset must drop that sample", low, sampler.getPeakTracked());
	}
}
