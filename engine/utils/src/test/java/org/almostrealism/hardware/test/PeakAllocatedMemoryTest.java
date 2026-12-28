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
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.nio.NativeMemoryProvider;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tests the device-memory high-water mark that every accounting memory provider keeps
 * ({@link HardwareMemoryProvider#getPeakAllocatedMemory()}), and its aggregation by
 * {@link AllocationTestFeatures}: an allocation that is released
 * again before anyone reads the allocated bytes still raises the mark, a reset restarts it from
 * what is held at that moment, and allocations racing each other are all reflected in it.
 */
public class PeakAllocatedMemoryTest extends TestSuiteBase implements AllocationTestFeatures {
	/** Elements per block allocated from a standalone provider. */
	private static final int BLOCK_ELEMENTS = 1024;

	/** Bytes per block, for 4-byte elements. */
	private static final long BLOCK_BYTES = 4L * BLOCK_ELEMENTS;

	/** Ceiling of the standalone providers, in bytes. */
	private static final long CEILING = 1024 * BLOCK_BYTES;

	/** The size of the larger collections, in elements. */
	private static final int SIZE = 1 << 20;

	/** How long a reading may take to settle after a release, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/**
	 * Allocating two blocks and releasing them raises the mark to both, a reset brings it down
	 * to what is held (nothing), and a later smaller allocation is what the mark then reports.
	 */
	@Test(timeout = 60000)
	public void markFollowsAllocateReleaseAndReset() {
		NativeMemoryProvider provider = new NativeMemoryProvider(Precision.FP32, CEILING, false, null, true);

		try {
			assertEquals(0, provider.getPeakAllocatedMemory());

			RAM a = provider.allocate(BLOCK_ELEMENTS);
			RAM b = provider.allocate(2 * BLOCK_ELEMENTS);
			provider.deallocate(BLOCK_ELEMENTS, a);
			provider.deallocate(2 * BLOCK_ELEMENTS, b);

			assertEquals(0, provider.getAllocatedMemory());
			assertEquals(3 * BLOCK_BYTES, provider.getPeakAllocatedMemory());

			provider.resetPeakAllocatedMemory();
			assertEquals(0, provider.getPeakAllocatedMemory());

			RAM c = provider.allocate(BLOCK_ELEMENTS);
			provider.resetPeakAllocatedMemory();
			assertEquals("a reset restarts the mark from what is still held",
					BLOCK_BYTES, provider.getPeakAllocatedMemory());
			provider.deallocate(BLOCK_ELEMENTS, c);
			assertEquals(BLOCK_BYTES, provider.getPeakAllocatedMemory());
		} finally {
			provider.destroy();
		}
	}

	/**
	 * Concurrent reservations, all held at the same moment, raise the mark to exactly their
	 * total, however the compare-and-set loops of the reservations and of the mark interleave.
	 */
	@Test(timeout = 60000)
	public void concurrentReservationsAreAllCounted() throws Exception {
		int threads = 8;
		int blocksPerThread = 50;
		ReservingProvider provider = new ReservingProvider();
		AtomicLong used = new AtomicLong();
		CyclicBarrier held = new CyclicBarrier(threads);
		ExecutorService executor = Executors.newFixedThreadPool(threads);

		try {
			List<Future<?>> tasks = new ArrayList<>();
			for (int t = 0; t < threads; t++) {
				tasks.add(executor.submit(() -> {
					for (int i = 0; i < blocksPerThread; i++) {
						assertTrue(provider.reserveBlock(used));
					}

					held.await(30, TimeUnit.SECONDS);
					used.addAndGet(-blocksPerThread * BLOCK_BYTES);
					return null;
				}));
			}

			for (Future<?> task : tasks) task.get(30, TimeUnit.SECONDS);

			assertEquals(0, used.get());
			assertEquals((long) threads * blocksPerThread * BLOCK_BYTES, provider.getPeakAllocatedMemory());

			provider.resetPeakAllocatedMemory();
			assertEquals(0, provider.getPeakAllocatedMemory());
		} finally {
			executor.shutdownNow();
			provider.destroy();
		}
	}

	/**
	 * A collection allocated from the configured backend and destroyed before any reading is
	 * taken is still included in the peak reported by {@link #peakAllocatedMemory()}, and a
	 * reset drops it again.
	 */
	@Test(timeout = 60000)
	public void releasedCollectionRemainsInPeakUntilReset() {
		int size = 1 << 20;
		resetPeakAllocatedMemory();
		long before = peakAllocatedMemory();

		PackedCollection buffer = new PackedCollection(size);
		long bytes = (long) size * buffer.getMem().getProvider().getNumberSize();
		buffer.destroy();

		assertTrue("the peak must include the released collection",
				peakAllocatedMemory() >= before + bytes);

		resetPeakAllocatedMemory();
		assertTrue("a reset must drop the released collection from the peak",
				peakAllocatedMemory() < before + bytes);
	}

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

	/** A provider that exposes {@link #reserve} so that reservations can race each other. */
	private static class ReservingProvider extends NativeMemoryProvider {
		/** Creates a direct-buffer provider with the test ceiling. */
		ReservingProvider() {
			super(Precision.FP32, CEILING, false, null, true);
		}

		/**
		 * Reserves one block against {@code used}.
		 *
		 * @param used the usage counter
		 * @return whether the block was reserved
		 */
		boolean reserveBlock(AtomicLong used) {
			return reserve(used, CEILING, BLOCK_BYTES);
		}
	}
}
