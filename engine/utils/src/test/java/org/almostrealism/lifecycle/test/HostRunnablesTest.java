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

package org.almostrealism.lifecycle.test;

import io.almostrealism.lifecycle.Memoizing;
import org.almostrealism.lifecycle.RepeatedRunnable;
import org.almostrealism.lifecycle.SuppliedRunnable;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests the shared host runnables of the lifecycle package, {@link RepeatedRunnable} and
 * {@link SuppliedRunnable}: each runs as its definition says, and each forwards a release to the
 * runnable it holds, which nothing else refers to.
 */
public class HostRunnablesTest extends TestSuiteBase {

	/** A repetition runs its operation the given number of times on every run, and none for zero. */
	@Test(timeout = 10000)
	public void repetitionRunsTheGivenNumberOfTimes() {
		AtomicInteger runs = new AtomicInteger();

		new RepeatedRunnable(runs::incrementAndGet, 3).run();
		Assert.assertEquals(3, runs.get());

		new RepeatedRunnable(runs::incrementAndGet, 0).run();
		Assert.assertEquals(3, runs.get());
	}

	/** Releasing a repetition releases its operation once, without running it. */
	@Test(timeout = 10000)
	public void repetitionForwardsTheRelease() {
		AtomicInteger runs = new AtomicInteger();
		ReleaseCountingEvaluable<Integer> operation =
				new ReleaseCountingEvaluable<>(args -> runs.incrementAndGet(), new AtomicInteger());

		Memoizing.releaseMemoized(new RepeatedRunnable(operation, 4));
		Assert.assertEquals(1, operation.releases().get());
		Assert.assertEquals(0, runs.get());
	}

	/** The supplied runnable is created on the first run only, and run on every run. */
	@Test(timeout = 10000)
	public void suppliedRunnableIsCreatedOnce() {
		AtomicInteger created = new AtomicInteger();
		AtomicInteger runs = new AtomicInteger();

		SuppliedRunnable runnable = new SuppliedRunnable(() -> {
			created.incrementAndGet();
			return runs::incrementAndGet;
		});

		Assert.assertEquals(0, created.get());
		runnable.run();
		runnable.run();
		Assert.assertEquals(1, created.get());
		Assert.assertEquals(2, runs.get());
	}

	/**
	 * Runs started on several threads at once create the supplied runnable only once.
	 *
	 * @throws Exception if a run on another thread fails
	 */
	@Test(timeout = 30000)
	public void suppliedRunnableIsCreatedOnceAcrossThreads() throws Exception {
		int threads = 4;
		AtomicInteger created = new AtomicInteger();
		AtomicInteger runs = new AtomicInteger();
		CountDownLatch start = new CountDownLatch(1);

		SuppliedRunnable runnable = new SuppliedRunnable(() -> {
			created.incrementAndGet();
			return runs::incrementAndGet;
		});

		ExecutorService executor = Executors.newFixedThreadPool(threads);

		try {
			Future<?>[] futures = new Future<?>[threads];

			for (int i = 0; i < threads; i++) {
				futures[i] = executor.submit(() -> {
					start.await();
					runnable.run();
					return null;
				});
			}

			start.countDown();

			for (Future<?> future : futures) {
				future.get();
			}
		} finally {
			executor.shutdownNow();
		}

		Assert.assertEquals(1, created.get());
		Assert.assertEquals(threads, runs.get());
	}

	/**
	 * Releasing a supplied runnable does not create it, and once it has been created releases what
	 * it has memoized, leaving it usable.
	 */
	@Test(timeout = 10000)
	public void suppliedRunnableForwardsTheRelease() {
		AtomicInteger created = new AtomicInteger();
		AtomicInteger runs = new AtomicInteger();
		ReleaseCountingEvaluable<Integer> operation =
				new ReleaseCountingEvaluable<>(args -> runs.incrementAndGet(), new AtomicInteger());

		SuppliedRunnable runnable = new SuppliedRunnable(() -> {
			created.incrementAndGet();
			return operation;
		});

		runnable.releaseMemoized();
		Assert.assertEquals("the release must not create the runnable", 0, created.get());
		Assert.assertEquals(0, operation.releases().get());

		runnable.run();
		Memoizing.releaseMemoized(runnable);
		Assert.assertEquals(1, operation.releases().get());

		runnable.run();
		Assert.assertEquals(1, created.get());
		Assert.assertEquals(2, runs.get());
	}
}
