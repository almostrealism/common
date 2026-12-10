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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.SupplierWaveDataProvider;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Concurrency regression test for {@code WaveDataProviderAdapter}'s shared cache.
 *
 * <p>The cache of loaded {@link WaveData} is static and shared by every thread that loads
 * audio (sample playback, analysis, render-ahead). An earlier implementation backed it with
 * a plain {@code HashMap} and performed several independent lookups per {@code get()} call
 * (presence check, put, init, read), so a concurrent eviction or a competing put between those
 * lookups could make a lookup return {@code null} and throw a {@link NullPointerException}. This
 * test loads and evicts the same keys from many threads at once and asserts that no call fails
 * and every {@code get()} returns non-null data.</p>
 */
public class WaveDataProviderAdapterConcurrencyTest extends TestSuiteBase {

	/** Number of sample frames in each in-memory fixture. */
	private static final int FRAMES = 16;

	/** Sample rate reported by the in-memory fixtures. */
	private static final int SAMPLE_RATE = 44100;

	/** Distinct cache keys the loader and eviction threads contend over. */
	private static final int KEYS = 4;

	/** Threads that repeatedly load audio. */
	private static final int LOADER_THREADS = 8;

	/** Threads that repeatedly evict cache entries. */
	private static final int EVICTOR_THREADS = 4;

	/** Load/evict iterations each thread performs. */
	private static final int ITERATIONS = 400;

	/**
	 * A provider that exposes the adapter's protected cache-eviction method so the test can
	 * drive removal from another thread while loads are in flight.
	 */
	private static class EvictableProvider extends SupplierWaveDataProvider {
		/**
		 * Creates a provider for the given cache key backed by an in-memory fixture.
		 *
		 * @param key the cache key this provider loads under
		 */
		private EvictableProvider(String key) {
			super(key, () -> new PackedCollection(FRAMES), SAMPLE_RATE);
		}

		/** Evicts this provider's cache entry, exposing the adapter's protected removal. */
		private void evict() { clearKey(getKey()); }
	}

	/**
	 * Hammers {@code get()} and the cache-eviction method from several threads over providers
	 * that share a small set of keys, asserting that no call throws and every load returns
	 * non-null audio data.
	 */
	@Test(timeout = 120000)
	public void concurrentLoadAndEvictNeverReturnsNull() throws InterruptedException {
		List<EvictableProvider> providers = new ArrayList<>();
		for (int i = 0; i < KEYS; i++) {
			providers.add(new EvictableProvider("concurrency-key-" + i));
		}

		int threadCount = LOADER_THREADS + EVICTOR_THREADS;
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(threadCount);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		List<Thread> threads = new ArrayList<>();

		for (int t = 0; t < LOADER_THREADS; t++) {
			int offset = t;
			threads.add(new Thread(() -> {
				try {
					start.await();
					for (int i = 0; i < ITERATIONS; i++) {
						EvictableProvider provider = providers.get((offset + i) % KEYS);
						WaveData data = provider.get();
						if (data == null || data.getData() == null) {
							throw new IllegalStateException("get() returned null data for " + provider.getKey());
						}
					}
				} catch (Throwable e) {
					failure.compareAndSet(null, e);
				} finally {
					done.countDown();
				}
			}));
		}

		for (int t = 0; t < EVICTOR_THREADS; t++) {
			int offset = t;
			threads.add(new Thread(() -> {
				try {
					start.await();
					for (int i = 0; i < ITERATIONS; i++) {
						providers.get((offset + i) % KEYS).evict();
					}
				} catch (Throwable e) {
					failure.compareAndSet(null, e);
				} finally {
					done.countDown();
				}
			}));
		}

		for (Thread thread : threads) {
			thread.setDaemon(true);
			thread.start();
		}
		start.countDown();

		boolean finished = done.await(90, TimeUnit.SECONDS);
		if (!finished) {
			threads.forEach(Thread::interrupt);
		}
		for (Thread thread : threads) {
			thread.join(5000);
		}
		try {
			Assert.assertTrue("threads did not finish within the timeout", finished);

			if (failure.get() != null) {
				throw new AssertionError("a concurrent get()/evict() call failed", failure.get());
			}

			for (EvictableProvider provider : providers) {
				Assert.assertNotNull("a final get() returned null", provider.get());
				Assert.assertNotNull("a final get() returned null data", provider.get().getData());
			}
		} finally {
			for (EvictableProvider provider : providers) {
				WaveData cached = provider.get();
				provider.evict();
				if (cached != null) cached.destroy();
			}
		}
	}
}
