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

package org.almostrealism.hardware.mem;

import org.junit.Assert;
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
 * {@link HardwareMemoryProvider#getPeakAllocatedMemory()} is the high-water mark of a
 * provider's running count of allocated bytes, and
 * {@link HardwareMemoryProvider#resetPeakAllocatedMemory()} starts a new measurement from what
 * is allocated at the time.
 *
 * <p>Like {@link HardwareMemoryProviderAllocationLoggingTest}, this needs no real hardware and
 * does not extend {@code TestSuiteBase}. The provider reserves bytes through
 * {@link HardwareMemoryProvider#allocateReserved}, the path the accelerator providers use, with a
 * backend call that allocates nothing, and frees them by returning the bytes to its counter as
 * a release does.</p>
 */
public class HardwareMemoryProviderPeakTest {

	/** The ceiling of the test provider, far above anything the tests allocate. */
	private static final long MAX = 1L << 40;

	/** A provider that only counts the bytes it is asked to allocate and free. */
	private static class CountingProvider extends HardwareMemoryProvider<RAM> {
		/** The bytes currently allocated. */
		private final AtomicLong used = new AtomicLong();

		/**
		 * Allocates {@code bytes}, as a backend allocation would after its reservation.
		 *
		 * @param bytes the bytes to allocate
		 */
		void allocateBytes(long bytes) {
			allocateReserved(used, MAX, bytes, () -> Boolean.TRUE);
		}

		/**
		 * Frees {@code bytes}, as a release does.
		 *
		 * @param bytes the bytes to free
		 */
		void freeBytes(long bytes) {
			used.addAndGet(-bytes);
		}

		@Override
		public long getAllocatedMemory() { return used.get(); }

		@Override
		protected void deallocate(NativeRef<RAM> ref) {
			throw new UnsupportedOperationException("No allocation is ever registered by these tests");
		}

		@Override
		public void getMem(RAM mem, int sOffset, double[] out, int oOffset, int length) {
			throw new UnsupportedOperationException("No allocation is ever registered by these tests");
		}

		@Override
		public int getNumberSize() { return 1; }

		@Override
		public String getName() { return "peak-test-provider"; }
	}

	/**
	 * Allocating and freeing buffers leaves the peak at the most held at once, and after a
	 * reset the peak starts from what is held at that moment and rises only past it.
	 */
	@Test(timeout = 30000)
	public void peakIsTheMostHeldAtOnceAndResetStartsFromTheCurrentTotal() {
		CountingProvider provider = new CountingProvider();
		try {
			Assert.assertEquals(0, provider.getPeakAllocatedMemory());

			provider.allocateBytes(1000);
			provider.allocateBytes(500);
			provider.freeBytes(1000);
			provider.allocateBytes(200);
			Assert.assertEquals("Two buffers of 1000 and 500 bytes were held together", 1500,
					provider.getPeakAllocatedMemory());
			Assert.assertEquals(700, provider.getAllocatedMemory());

			provider.resetPeakAllocatedMemory();
			Assert.assertEquals("A reset starts from what is allocated now", 700,
					provider.getPeakAllocatedMemory());

			provider.allocateBytes(300);
			provider.freeBytes(500);
			provider.freeBytes(300);
			provider.allocateBytes(100);
			Assert.assertEquals("The peak after the reset is 700 + 300 bytes", 1000,
					provider.getPeakAllocatedMemory());

			provider.freeBytes(300);
			provider.resetPeakAllocatedMemory();
			Assert.assertEquals("With nothing allocated a reset leaves no peak", 0,
					provider.getPeakAllocatedMemory());
		} finally {
			provider.destroy();
		}
	}

	/**
	 * Threads that allocate at the same moment never lose each other's contribution to the
	 * peak: when every thread holds its buffer at once, the peak is all of them together, and
	 * it never exceeds that.
	 */
	@Test(timeout = 60000)
	public void concurrentAllocationsReachTheExactPeak() throws Exception {
		int threads = 8;
		int rounds = 200;
		long bytes = 64;
		CountingProvider provider = new CountingProvider();
		ExecutorService executor = Executors.newFixedThreadPool(threads);

		try {
			for (int round = 0; round < rounds; round++) {
				provider.resetPeakAllocatedMemory();
				CyclicBarrier allHeld = new CyclicBarrier(threads);
				List<Future<?>> work = new ArrayList<>();

				for (int t = 0; t < threads; t++) {
					work.add(executor.submit(() -> {
						provider.allocateBytes(bytes);
						allHeld.await(10, TimeUnit.SECONDS);
						provider.freeBytes(bytes);
						return null;
					}));
				}

				for (Future<?> f : work) f.get(10, TimeUnit.SECONDS);

				Assert.assertEquals("Round " + round, threads * bytes, provider.getPeakAllocatedMemory());
				Assert.assertEquals("Round " + round, 0, provider.getAllocatedMemory());
			}
		} finally {
			executor.shutdownNow();
			provider.destroy();
		}
	}
}
