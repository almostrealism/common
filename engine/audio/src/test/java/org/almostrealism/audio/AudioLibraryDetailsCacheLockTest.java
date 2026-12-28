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
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Proves that every access an in-memory {@link AudioLibrary} makes to its details cache (which is
 * not thread-safe) takes one shared cache lock, so operations on different identifiers, which hold
 * different record locks, cannot reach the cache at once; and that the lock is not held while a
 * record is loaded.
 *
 * <p>Each case holds the cache lock on the test thread, starts the operation on another thread and
 * waits until that thread is {@link Thread.State#BLOCKED blocked} on the lock. An operation that
 * reaches the cache without the lock finishes instead, and the case fails. Nothing depends on
 * timing.</p>
 */
public class AudioLibraryDetailsCacheLockTest extends TestSuiteBase {
	/** The library under test, with no store. */
	private AudioLibrary library;

	/** The lock of the library's details cache. */
	private Object cacheLock;

	/**
	 * Creates the library over an empty directory and caches one record, {@code "a"}.
	 *
	 * @throws Exception if the directory cannot be created
	 */
	@Before
	public void setUp() throws Exception {
		File root = Files.createTempDirectory("audio-library-cache-lock-test").toFile();
		root.deleteOnExit();
		library = new AudioLibrary(root, 44100);
		library.include(new WaveDetails("a"));

		Field records = AudioLibrary.class.getDeclaredField("records");
		records.setAccessible(true);
		Field field = LibraryRecords.class.getDeclaredField("detailsCache");
		field.setAccessible(true);
		cacheLock = ((DetailsCache) field.get(records.get(library))).lock();
	}

	/** Stops the library's analysis worker. */
	@After
	public void tearDown() {
		library.stop(1);
	}

	/** Including a record puts it into the cache under the cache lock. */
	@Test(timeout = 60000)
	public void includeTakesTheCacheLock() throws Exception {
		assertWaitsForTheCacheLock(() -> library.include(new WaveDetails("b")));
		Assert.assertNotNull(library.get("b"));
	}

	/** Persisting a record puts it into the cache under the cache lock. */
	@Test(timeout = 60000)
	public void persistTakesTheCacheLock() throws Exception {
		assertWaitsForTheCacheLock(() -> library.persist(new WaveDetails("c")));
		Assert.assertNotNull(library.get("c"));
	}

	/** Reading a record reads the cache under the cache lock. */
	@Test(timeout = 60000)
	public void getTakesTheCacheLock() throws Exception {
		assertWaitsForTheCacheLock(() -> library.get("a"));
	}

	/** Removing a record evicts it from the cache under the cache lock. */
	@Test(timeout = 60000)
	public void removeTakesTheCacheLock() throws Exception {
		assertWaitsForTheCacheLock(() -> library.remove("a"));
		Assert.assertNull(library.get("a"));
	}

	/** Clearing similarities walks the cache under the cache lock. */
	@Test(timeout = 60000)
	public void resetSimilaritiesTakesTheCacheLock() throws Exception {
		assertWaitsForTheCacheLock(library::resetSimilarities);
	}

	/** A record missing from the cache is loaded without the cache lock held, then cached. */
	@Test(timeout = 60000)
	public void loadingRunsOutsideTheCacheLock() {
		AtomicBoolean lockHeld = new AtomicBoolean();
		library.setDetailsLoader(id -> {
			lockHeld.set(Thread.holdsLock(cacheLock));
			return new WaveDetails(id);
		});

		Assert.assertNotNull(library.get("loaded"));
		Assert.assertFalse("the cache lock was held while loading", lockHeld.get());
	}

	/**
	 * Holds the cache lock, runs {@code operation} on another thread, and asserts that the thread
	 * blocks on the lock until it is released, then finishes.
	 *
	 * @param operation the library operation
	 * @throws Exception if the thread fails to finish
	 */
	private void assertWaitsForTheCacheLock(Runnable operation) throws Exception {
		Thread thread = new Thread(operation, "cache-lock-test");

		synchronized (cacheLock) {
			thread.start();
			while (thread.getState() != Thread.State.BLOCKED) {
				Assert.assertTrue("the operation reached the cache without its lock", thread.isAlive());
				Thread.onSpinWait();
			}
		}

		thread.join(TimeUnit.SECONDS.toMillis(30));
		Assert.assertFalse("the operation did not finish once the lock was released", thread.isAlive());
	}
}
