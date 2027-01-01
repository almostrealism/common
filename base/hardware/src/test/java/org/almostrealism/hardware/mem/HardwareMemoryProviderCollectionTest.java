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

import org.almostrealism.hardware.HardwareException;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link HardwareMemoryProvider} runs one collection pass at a time: allocations at the ceiling
 * share a pass that is running, {@link HardwareMemoryProvider#collectReleased()} gets one that
 * starts afterwards, and an interrupted thread reports the interruption instead of waiting on.
 */
public class HardwareMemoryProviderCollectionTest {
	/** The value of {@link HardwareMemoryProvider#reclaimAttempts} before each test. */
	private int attempts;

	/** The value of {@link HardwareMemoryProvider#reclaimWaitMs} before each test. */
	private long waitMs;

	/** Runs the threads that share passes with the test thread. */
	private ExecutorService executor;

	/** Makes an allocation at the ceiling wait for exactly one pass. */
	@Before
	public void reclaimOnce() {
		attempts = HardwareMemoryProvider.reclaimAttempts;
		waitMs = HardwareMemoryProvider.reclaimWaitMs;
		HardwareMemoryProvider.reclaimAttempts = 1;
		HardwareMemoryProvider.reclaimWaitMs = 0;
		executor = Executors.newFixedThreadPool(2);
	}

	/** Restores the reclaim settings and stops the threads. */
	@After
	public void restore() {
		executor.shutdownNow();
		HardwareMemoryProvider.reclaimAttempts = attempts;
		HardwareMemoryProvider.reclaimWaitMs = waitMs;
	}

	/** With no pass running, each request runs a collection of its own. */
	@Test(timeout = 30000)
	public void requestsRunCollections() {
		CollectingProvider provider = new CollectingProvider(false);

		Assert.assertTrue(provider.collectReleased());
		Assert.assertEquals(1, provider.runs.get());
		Assert.assertTrue(provider.isAllocationRefused());
		Assert.assertEquals(2, provider.runs.get());
	}

	/** An allocation that reaches the ceiling while a pass runs waits for it, without collecting again. */
	@Test(timeout = 30000)
	public void allocationSharesRunningPass() throws Exception {
		CollectingProvider provider = new CollectingProvider(true);
		Future<Boolean> runner = executor.submit(provider::isAllocationRefused);
		provider.started.await();

		Future<Boolean> joiner = executor.submit(provider::isAllocationRefused);
		Thread.sleep(100);
		Assert.assertFalse("The joiner must wait for the running pass", joiner.isDone());

		provider.proceed.countDown();
		Assert.assertTrue(runner.get(10, TimeUnit.SECONDS));
		Assert.assertTrue(joiner.get(10, TimeUnit.SECONDS));
		Assert.assertEquals("The joiner shared the pass", 1, provider.runs.get());
	}

	/** Collecting released memory while a pass runs waits for it and then collects again. */
	@Test(timeout = 30000)
	public void collectReleasedFollowsRunningPass() throws Exception {
		CollectingProvider provider = new CollectingProvider(true);
		Future<Boolean> runner = executor.submit(provider::isAllocationRefused);
		provider.started.await();

		Future<Boolean> follower = executor.submit(provider::collectReleased);
		Thread.sleep(100);
		Assert.assertFalse(follower.isDone());
		Assert.assertEquals(1, provider.runs.get());

		provider.proceed.countDown();
		Assert.assertTrue(runner.get(10, TimeUnit.SECONDS));
		Assert.assertTrue(follower.get(10, TimeUnit.SECONDS));
		Assert.assertEquals("The follower collected after the running pass", 2, provider.runs.get());
	}

	/**
	 * An allocation that joins a pass already running retries after a pass that starts once the
	 * joined one has finished, so memory that pass finds released is reserved, rather than the
	 * allocation failing because the only pass it waited for began too early.
	 */
	@Test(timeout = 30000)
	public void retryAfterJoinedPassRunsFreshPass() throws Exception {
		HardwareMemoryProvider.reclaimAttempts = 2;
		CollectingProvider provider = new CollectingProvider(true);
		provider.releaseOnRun = 2;

		Future<Boolean> runner = executor.submit(provider::collectReleased);
		provider.started.await();

		Future<RAM> joiner = executor.submit(() -> provider.allocate(1));
		Thread.sleep(100);
		Assert.assertFalse("The joiner must wait for the running pass", joiner.isDone());

		provider.proceed.countDown();
		Assert.assertTrue(runner.get(10, TimeUnit.SECONDS));
		Assert.assertEquals(1, joiner.get(10, TimeUnit.SECONDS).getSize());
		Assert.assertEquals("The retry ran a pass of its own", 2, provider.runs.get());
		Assert.assertEquals(1, provider.getAllocatedMemory());
	}

	/**
	 * A thread interrupted while waiting for another's pass gives up with its interrupt status
	 * kept, and the running pass still completes.
	 */
	@Test(timeout = 30000)
	public void interruptedWaiterGivesUp() throws Exception {
		CollectingProvider provider = new CollectingProvider(true);
		Future<Boolean> runner = executor.submit(provider::isAllocationRefused);
		provider.started.await();

		try {
			Thread.currentThread().interrupt();
			Assert.assertTrue(provider.isAllocationRefused());
			Assert.assertTrue("The interrupt status is kept", Thread.interrupted());

			Thread.currentThread().interrupt();
			Assert.assertFalse(provider.collectReleased());
			Assert.assertTrue("The interrupt status is kept", Thread.interrupted());
		} finally {
			Thread.interrupted();
		}

		Assert.assertFalse(runner.isDone());
		provider.proceed.countDown();
		Assert.assertTrue(runner.get(10, TimeUnit.SECONDS));
		Assert.assertEquals(1, provider.runs.get());
	}

	/**
	 * A thread interrupted while it waits after its own collection reports the interruption, and
	 * its pass still completes, so that later passes run normally.
	 */
	@Test(timeout = 30000)
	public void interruptedRunnerCompletesPass() {
		CollectingProvider provider = new CollectingProvider(false);
		HardwareMemoryProvider.reclaimWaitMs = 10000;

		try {
			Thread.currentThread().interrupt();
			Assert.assertFalse(provider.collectReleased());
			Assert.assertTrue("The interrupt status is kept", Thread.interrupted());
		} finally {
			Thread.interrupted();
		}

		HardwareMemoryProvider.reclaimWaitMs = 0;
		Assert.assertEquals(1, provider.runs.get());
		Assert.assertTrue("A later pass runs normally", provider.collectReleased());
		Assert.assertEquals(2, provider.runs.get());
	}

	/** A collection that fails completes its pass, so that later passes run normally. */
	@Test(timeout = 30000)
	public void failedCollectionCompletesPass() {
		CollectingProvider provider = new CollectingProvider(false);
		IllegalStateException failure = new IllegalStateException("simulated");
		provider.failure = failure;
		Assert.assertSame(failure,
				Assert.assertThrows(IllegalStateException.class, provider::collectReleased));

		provider.failure = null;
		Assert.assertTrue(provider.collectReleased());
		Assert.assertEquals(2, provider.runs.get());
	}

	/**
	 * A collection that fails while another thread waits for its pass fails for that thread too,
	 * rather than letting it proceed as though memory had been collected and run a pass of its own.
	 */
	@Test(timeout = 30000)
	public void failedCollectionReachesJoiner() throws Exception {
		CollectingProvider provider = new CollectingProvider(true);
		IllegalStateException failure = new IllegalStateException("simulated");
		provider.failure = failure;

		Future<Boolean> runner = executor.submit(provider::collectReleased);
		provider.started.await();

		Future<RAM> joiner = executor.submit(() -> provider.allocate(1));
		Thread.sleep(100);
		Assert.assertFalse("The joiner must wait for the running pass", joiner.isDone());

		provider.proceed.countDown();
		ExecutionException runnerFailure = Assert.assertThrows(ExecutionException.class,
				() -> runner.get(10, TimeUnit.SECONDS));
		Assert.assertSame(failure, runnerFailure.getCause());
		ExecutionException joinerFailure = Assert.assertThrows(ExecutionException.class,
				() -> joiner.get(10, TimeUnit.SECONDS));
		Assert.assertSame(failure, joinerFailure.getCause());
		Assert.assertEquals("The joiner shared the failed pass", 1, provider.runs.get());
		Assert.assertEquals("Nothing was reserved for the joiner", 1, provider.getAllocatedMemory());
	}

	/**
	 * A provider filled to its ceiling that counts the collections it requests instead of running
	 * them, and can hold the first one open so that a test can keep a pass running.
	 */
	private static class CollectingProvider extends SimulatedMemoryProvider {
		/** Times a collection has been requested. */
		private final AtomicInteger runs = new AtomicInteger();

		/** Opened by the first collection, once its pass is under way. */
		private final CountDownLatch started = new CountDownLatch(1);

		/** Opened by the test to let a held collection finish. */
		private final CountDownLatch proceed = new CountDownLatch(1);

		/** Whether the first collection waits for {@link #proceed}. */
		private final boolean hold;

		/**
		 * The collection that finds the ceiling's block released, as a collection finds
		 * unreachable memory, or zero for none.
		 */
		private volatile int releaseOnRun;

		/** Thrown by each collection, if set. */
		private RuntimeException failure;

		/** The block that fills the ceiling, kept reachable so that it is never released. */
		private final RAM block;

		/**
		 * Creates a provider with no room left.
		 *
		 * @param hold whether the first collection waits for {@link #proceed}
		 */
		CollectingProvider(boolean hold) {
			super(1);
			this.hold = hold;
			this.block = allocate(1);
		}

		/**
		 * Attempts an allocation, for which there is never room.
		 *
		 * @return whether it was refused at the ceiling, while the ceiling's block was still held
		 */
		boolean isAllocationRefused() {
			Assert.assertThrows(HardwareException.class, () -> allocate(1));
			return !isReleased(block);
		}

		@Override
		protected void collectGarbage() {
			int run = runs.incrementAndGet();
			boolean first = run == 1;
			if (run == releaseOnRun) deallocate(1, block);
			started.countDown();

			if (hold && first) {
				try {
					proceed.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}

			if (failure != null) throw failure;
		}
	}
}
