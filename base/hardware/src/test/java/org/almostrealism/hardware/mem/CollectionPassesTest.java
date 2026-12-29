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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link CollectionPasses} runs one collection at a time: a thread that joins while a pass runs
 * shares it, a thread that asks for the next pass gets a collection of its own, and an
 * interrupted thread reports the interruption instead of waiting on.
 */
public class CollectionPassesTest {

	/**
	 * A collection that counts its runs and, while {@link #hold} is set, blocks until
	 * {@link #proceed} opens, so a test can keep a pass running.
	 */
	private static final class BlockingCollection implements Runnable {
		/** Times the collection has run. */
		private final AtomicInteger runs = new AtomicInteger();

		/** Opened by the first run, once the pass is under way. */
		private final CountDownLatch started = new CountDownLatch(1);

		/** Opened by the test to let a held run finish. */
		private final CountDownLatch proceed = new CountDownLatch(1);

		/** Whether the first run waits for {@link #proceed}. */
		private final boolean hold;

		/**
		 * @param hold whether the first run waits for {@link #proceed}
		 */
		BlockingCollection(boolean hold) {
			this.hold = hold;
		}

		@Override
		public void run() {
			boolean first = runs.incrementAndGet() == 1;
			started.countDown();

			if (hold && first) {
				try {
					proceed.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		}
	}

	/** A pass with nobody else collecting runs the collection once and completes. */
	@Test(timeout = 30000)
	public void joinRunsCollection() {
		BlockingCollection collection = new BlockingCollection(false);
		CollectionPasses passes = new CollectionPasses(collection);

		Assert.assertTrue(passes.join(0));
		Assert.assertTrue(passes.join(0));
		Assert.assertEquals(2, collection.runs.get());
		Assert.assertEquals(2, passes.getCompleted());
	}

	/** A thread that joins while a pass runs returns when it ends, without collecting again. */
	@Test(timeout = 30000)
	public void joinSharesRunningPass() throws Exception {
		BlockingCollection collection = new BlockingCollection(true);
		CollectionPasses passes = new CollectionPasses(collection);
		ExecutorService executor = Executors.newFixedThreadPool(2);

		try {
			Future<Boolean> runner = executor.submit(() -> passes.join(0));
			collection.started.await();

			Future<Boolean> joiner = executor.submit(() -> passes.join(0));
			Thread.sleep(100);
			Assert.assertFalse("The joiner must wait for the running pass", joiner.isDone());

			collection.proceed.countDown();
			Assert.assertTrue(runner.get(10, TimeUnit.SECONDS));
			Assert.assertTrue(joiner.get(10, TimeUnit.SECONDS));
			Assert.assertEquals("The joiner shared the pass", 1, collection.runs.get());
			Assert.assertEquals(1, passes.getCompleted());
		} finally {
			executor.shutdownNow();
		}
	}

	/** A thread asking for the next pass while one runs gets a collection that starts afterwards. */
	@Test(timeout = 30000)
	public void nextFollowsRunningPass() throws Exception {
		BlockingCollection collection = new BlockingCollection(true);
		CollectionPasses passes = new CollectionPasses(collection);
		ExecutorService executor = Executors.newFixedThreadPool(2);

		try {
			Future<Boolean> runner = executor.submit(() -> passes.join(0));
			collection.started.await();

			Future<Boolean> follower = executor.submit(() -> passes.next(0));
			Thread.sleep(100);
			Assert.assertFalse(follower.isDone());

			collection.proceed.countDown();
			Assert.assertTrue(runner.get(10, TimeUnit.SECONDS));
			Assert.assertTrue(follower.get(10, TimeUnit.SECONDS));
			Assert.assertEquals("The follower collected after the running pass", 2, collection.runs.get());
			Assert.assertEquals(2, passes.getCompleted());
		} finally {
			executor.shutdownNow();
		}
	}

	/** With no pass running, the next pass is simply this thread's own. */
	@Test(timeout = 30000)
	public void nextWithNothingRunning() {
		BlockingCollection collection = new BlockingCollection(false);
		CollectionPasses passes = new CollectionPasses(collection);

		Assert.assertTrue(passes.next(0));
		Assert.assertEquals(1, collection.runs.get());
		Assert.assertEquals(1, passes.getCompleted());
	}

	/**
	 * A thread interrupted while waiting for a pass returns {@code false} with its interrupt
	 * status kept, and the running pass still completes.
	 */
	@Test(timeout = 30000)
	public void interruptedJoinerReturnsFalse() throws Exception {
		BlockingCollection collection = new BlockingCollection(true);
		CollectionPasses passes = new CollectionPasses(collection);
		ExecutorService executor = Executors.newSingleThreadExecutor();

		try {
			Future<Boolean> runner = executor.submit(() -> passes.join(0));
			collection.started.await();

			Thread.currentThread().interrupt();
			try {
				Assert.assertFalse(passes.join(0));
				Assert.assertTrue("The interrupt status is kept", Thread.interrupted());
			} finally {
				Thread.interrupted();
			}

			collection.proceed.countDown();
			Assert.assertTrue(runner.get(10, TimeUnit.SECONDS));
			Assert.assertEquals(1, collection.runs.get());
			Assert.assertEquals(1, passes.getCompleted());
		} finally {
			executor.shutdownNow();
		}
	}

	/**
	 * A thread interrupted while it waits after its own collection returns {@code false}, and
	 * the pass is still counted as completed so that no joiner waits on it forever.
	 */
	@Test(timeout = 30000)
	public void interruptedRunnerCompletesPass() {
		BlockingCollection collection = new BlockingCollection(false);
		CollectionPasses passes = new CollectionPasses(collection);

		Thread.currentThread().interrupt();
		try {
			Assert.assertFalse(passes.join(10000));
			Assert.assertTrue(Thread.interrupted());
		} finally {
			Thread.interrupted();
		}

		Assert.assertEquals(1, collection.runs.get());
		Assert.assertEquals(1, passes.getCompleted());
		Assert.assertTrue("A later pass runs normally", passes.join(0));
		Assert.assertEquals(2, passes.getCompleted());
	}
}
