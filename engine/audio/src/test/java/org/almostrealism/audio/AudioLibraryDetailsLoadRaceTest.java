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

package org.almostrealism.audio;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Proves that loading a record missing from an in-memory {@link AudioLibrary}'s details cache
 * (which runs outside the cache lock) is reconciled with the cache when it finishes: concurrent
 * misses return one instance, a load that finishes after {@link AudioLibrary#include} does not
 * overwrite the included record, and a load that finishes after {@link AudioLibrary#remove} does
 * not restore the removed record. A loaded copy that is not returned is released.
 *
 * <p>The loader blocks on latches the test controls, so each interleaving is forced rather than
 * left to timing.</p>
 */
public class AudioLibraryDetailsLoadRaceTest extends TestSuiteBase {
	/** The identifier every case loads. */
	private static final String ID = "loaded";

	/** The library under test, with no store. */
	private AudioLibrary library;

	/** The library's details cache. */
	private DetailsCache cache;

	/** Runs the loads, one thread each, so concurrent loads never wait for a pool thread. */
	private ExecutorService loads;

	/** Every copy the loader returned, in order. */
	private List<WaveDetails> loadedCopies;

	/**
	 * Creates the library over an empty directory.
	 *
	 * @throws Exception if the directory cannot be created
	 */
	@Before
	public void setUp() throws Exception {
		File root = Files.createTempDirectory("audio-library-load-race-test").toFile();
		root.deleteOnExit();
		library = new AudioLibrary(root, 44100);
		loadedCopies = new CopyOnWriteArrayList<>();
		loads = Executors.newCachedThreadPool();

		Field records = AudioLibrary.class.getDeclaredField("records");
		records.setAccessible(true);
		Field field = LibraryRecords.class.getDeclaredField("detailsCache");
		field.setAccessible(true);
		cache = (DetailsCache) field.get(records.get(library));
	}

	/** Stops the library's analysis worker and the load threads. */
	@After
	public void tearDown() {
		library.stop(1);
		loads.shutdownNow();
	}

	/** Two misses loading at once return the same instance, and the other copy is released. */
	@Test(timeout = 60000)
	public void concurrentMissesReturnOneInstance() throws Exception {
		CountDownLatch entered = blockingLoader(2, new CountDownLatch(0));
		CompletableFuture<WaveDetails> first = get();
		CompletableFuture<WaveDetails> second = get();

		WaveDetails a = first.get(30, TimeUnit.SECONDS);
		WaveDetails b = second.get(30, TimeUnit.SECONDS);
		Assert.assertEquals(0, entered.getCount());
		Assert.assertSame("concurrent misses returned different instances", a, b);
		Assert.assertSame(a, cache.get(ID));
		assertOnlyLoserReleased(a);
	}

	/** A load that finishes after the record was included returns the included record. */
	@Test(timeout = 60000)
	public void lateLoadDoesNotOverwriteIncludedRecord() throws Exception {
		WaveDetails included = new WaveDetails(ID);
		WaveDetails result = loadAround(() -> library.include(included));

		Assert.assertSame("the late load did not return the included record", included, result);
		Assert.assertSame("the late load overwrote the included record", included, cache.get(ID));
		assertOnlyLoserReleased(included);
	}

	/** A load that finishes after the record was removed neither returns nor caches it. */
	@Test(timeout = 60000)
	public void lateLoadDoesNotRestoreRemovedRecord() throws Exception {
		WaveDetails result = loadAround(() -> library.remove(ID));

		Assert.assertNull("the late load returned the removed record", result);
		Assert.assertNull("the late load restored the removed record", cache.get(ID));
		assertOnlyLoserReleased(null);
	}

	/**
	 * Starts {@code library.get(ID)} on another thread, runs {@code during} while its load is in
	 * flight, then lets the load finish.
	 *
	 * @param during the operation made while the load runs
	 * @return what the get returned
	 * @throws Exception if the get fails or does not finish
	 */
	private WaveDetails loadAround(Runnable during) throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch entered = blockingLoader(1, release);
		CompletableFuture<WaveDetails> load = get();

		Assert.assertTrue("the loader was not called", entered.await(30, TimeUnit.SECONDS));
		during.run();
		release.countDown();
		return load.get(30, TimeUnit.SECONDS);
	}

	/**
	 * Starts {@code library.get(ID)} on its own thread.
	 *
	 * @return the result of the get
	 */
	private CompletableFuture<WaveDetails> get() {
		return CompletableFuture.supplyAsync(() -> library.get(ID), loads);
	}

	/**
	 * Installs a loader that returns a new record with audio data, after every one of
	 * {@code callers} loads has entered it and {@code release} is open.
	 *
	 * @param callers the number of loads that must enter the loader before any returns
	 * @param release opened to let the loads return
	 * @return counted down by each load entering the loader
	 */
	private CountDownLatch blockingLoader(int callers, CountDownLatch release) {
		CountDownLatch entered = new CountDownLatch(callers);
		library.setDetailsLoader(id -> {
			entered.countDown();
			try {
				if (!entered.await(30, TimeUnit.SECONDS) || !release.await(30, TimeUnit.SECONDS)) {
					throw new IllegalStateException("the test did not release the loader");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}

			WaveDetails details = new WaveDetails(id);
			details.setData(new PackedCollection(shape(1)));
			loadedCopies.add(details);
			return details;
		});
		return entered;
	}

	/**
	 * Asserts that every loaded copy other than {@code kept} had its audio dropped, and that
	 * {@code kept} (when it is a loaded copy) still has its audio.
	 *
	 * @param kept the record the library returned, or {@code null}
	 */
	private void assertOnlyLoserReleased(WaveDetails kept) {
		Assert.assertFalse(loadedCopies.isEmpty());
		for (WaveDetails copy : loadedCopies) {
			if (copy == kept) {
				Assert.assertNotNull("the returned record was released", copy.getData());
			} else {
				Assert.assertNull("a discarded loaded copy was not released", copy.getData());
			}
		}
	}
}
