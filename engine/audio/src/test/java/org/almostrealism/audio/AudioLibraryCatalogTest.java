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

import org.almostrealism.audio.data.DynamicWaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;

/**
 * Verifies the in-memory catalog contract of {@link AudioLibrary} — a library
 * over an empty directory with no backing store and no feature provider — for
 * records added directly with {@link AudioLibrary#include}: which records count
 * as complete, how they are retrieved, removed and cleaned up, and how the
 * library's simple configuration accessors behave.
 *
 * <p>With no feature provider configured, a record is complete when it carries
 * frequency data and a legacy feature slot.</p>
 */
public class AudioLibraryCatalogTest extends TestSuiteBase {

	/** Sample rate of the library and its records. */
	private static final int SAMPLE_RATE = 44100;

	/**
	 * Creates a library over a fresh, empty temporary directory.
	 *
	 * @return the library
	 * @throws IOException if the directory cannot be created
	 */
	private AudioLibrary library() throws IOException {
		File root = Files.createTempDirectory("audio-library-catalog").toFile();
		root.deleteOnExit();
		return new AudioLibrary(root, SAMPLE_RATE);
	}

	/**
	 * Creates a record that is complete for a library with no feature provider.
	 *
	 * @param id the record identifier
	 * @return the record
	 */
	private WaveDetails complete(String id) {
		WaveDetails d = new WaveDetails(id, SAMPLE_RATE);
		d.setFrameCount(SAMPLE_RATE);
		d.setFreqData(new PackedCollection(1));
		d.setFeatureData(new PackedCollection(2));
		return d;
	}

	/**
	 * A refresh that queues no analysis still ends with a progress tick reading
	 * complete, sent once the job marking the end of the refresh has run on the
	 * analysis worker. The tick the refresh sends itself comes while that marker
	 * may still be waiting, so a listener could otherwise be left short of complete.
	 */
	@Test(timeout = 60000)
	public void refreshWithNoWorkEndsWithACompleteTick() throws Exception {
		AudioLibrary library = library();
		try {
			Thread caller = Thread.currentThread();
			List<Double> workerTicks = new ArrayList<>();
			library.setProgressListener(progress -> {
				if (Thread.currentThread() != caller) {
					synchronized (workerTicks) { workerTicks.add(progress); }
				}
			});

			library.refresh().get(30, TimeUnit.SECONDS);

			synchronized (workerTicks) {
				Assert.assertFalse("no progress was reported once the refresh drained", workerTicks.isEmpty());
				Assert.assertEquals(1.0, workerTicks.get(workerTicks.size() - 1), 0.0);
			}
			Assert.assertEquals(1.0, library.getProgress(), 0.0);
		} finally {
			library.stop();
		}
	}

	/** A record without an identifier cannot be included. */
	@Test(timeout = 60000)
	public void includeRequiresAnIdentifier() throws IOException {
		AudioLibrary library = library();

		try {
			library.include(new WaveDetails());
			Assert.fail("a record without an identifier must be refused");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(library.getAllIdentifiers().isEmpty());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A complete record is listed and retrievable through every identifier-based
	 * accessor, without any analysis being scheduled.
	 */
	@Test(timeout = 60000)
	public void completeRecordIsRetrievable() throws IOException {
		AudioLibrary library = library();

		try {
			WaveDetails details = complete("kick");
			library.include(details);

			Assert.assertEquals(Set.of("kick"), library.getAllIdentifiers());
			Assert.assertTrue(library.isComplete(details));
			Assert.assertSame(details, library.get("kick"));
			Assert.assertSame(details, library.getDetailsNow("kick").orElseThrow());
			Assert.assertSame(details, library.getDetailsAwait("kick", 1));

			List<WaveDetails> delivered = new ArrayList<>();
			library.getDetails("kick", delivered::add, true);
			Assert.assertEquals("a complete record is delivered at once", List.of(details), delivered);
			Assert.assertEquals(List.of(details), library.allDetails().toList());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * An identifier that is neither complete nor backed by a file in the library
	 * resolves to nothing, and no consumer is called for it.
	 */
	@Test(timeout = 60000)
	public void unknownIdentifierResolvesToNothing() throws IOException {
		AudioLibrary library = library();

		try {
			Assert.assertTrue(library.getDetailsNow("missing").isEmpty());
			Assert.assertNull(library.getDetailsAwait("missing", 1));
			Assert.assertNull(library.get("missing"));

			List<WaveDetails> delivered = new ArrayList<>();
			library.getDetails("missing", delivered::add, false);
			Assert.assertTrue(delivered.isEmpty());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * An incomplete record is held but not listed, and replacing a complete record
	 * with an incomplete one removes it from the complete set.
	 */
	@Test(timeout = 60000)
	public void incompleteRecordIsNotListed() throws IOException {
		AudioLibrary library = library();

		try {
			library.include(complete("snare"));
			Assert.assertEquals(Set.of("snare"), library.getAllIdentifiers());

			WaveDetails incomplete = new WaveDetails("snare", SAMPLE_RATE);
			Assert.assertFalse("no frequency data", library.isComplete(incomplete));
			library.include(incomplete);

			Assert.assertTrue(library.getAllIdentifiers().isEmpty());
			Assert.assertEquals(0, library.allDetails().count());
			Assert.assertSame("the incomplete record is still held", incomplete, library.get("snare"));
		} finally {
			library.stop(5);
		}
	}

	/** Removing a record forgets it entirely; removing an unknown or null identifier does nothing. */
	@Test(timeout = 60000)
	public void removeForgetsTheRecord() throws IOException {
		AudioLibrary library = library();

		try {
			WaveDetails kept = complete("kept");
			WaveDetails dropped = complete("dropped");
			dropped.setPersistent(true);
			library.include(kept);
			library.include(dropped);
			Assert.assertEquals(Set.of("dropped"), library.getPersistentIdentifiers());

			library.remove("dropped");
			library.remove("never-included");
			library.remove(null);

			Assert.assertEquals(Set.of("kept"), library.getAllIdentifiers());
			Assert.assertTrue(library.getPersistentIdentifiers().isEmpty());
			Assert.assertNull(library.get("dropped"));
			Assert.assertSame(kept, library.get("kept"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Cleanup drops complete records that have no file in the library, unless they
	 * are persistent or preserved by the predicate.
	 */
	@Test(timeout = 60000)
	public void cleanupKeepsPersistentAndPreservedRecords() throws IOException {
		AudioLibrary library = library();

		try {
			WaveDetails persistent = complete("persistent");
			persistent.setPersistent(true);
			library.include(persistent);
			library.include(complete("preserved"));
			library.include(complete("orphan"));

			library.cleanup(id -> id.equals("preserved"));
			Assert.assertEquals(Set.of("persistent", "preserved"), library.getAllIdentifiers());
			Assert.assertNull("the orphan is evicted", library.get("orphan"));

			library.cleanup(null);
			Assert.assertEquals("without a predicate only persistent records survive",
					Set.of("persistent"), library.getAllIdentifiers());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A record made persistent after cleanup chose it for removal, but before the removal took the
	 * record's lock, is kept: it stays complete and held. The {@code preserve} predicate runs during the
	 * scan, after the persistence filter has passed the record, so making the record persistent from it
	 * forces exactly that interleaving.
	 */
	@Test(timeout = 60000)
	public void cleanupKeepsARecordMadePersistentAfterTheScan() throws IOException {
		AudioLibrary library = library();

		try {
			WaveDetails late = complete("late");
			library.include(late);
			library.include(complete("orphan"));

			library.cleanup(id -> {
				if (id.equals("late")) {
					Assert.assertNotNull(library.update("late", d -> d.setPersistent(true)));
				}

				return false;
			});

			Assert.assertEquals(Set.of("late"), library.getPersistentIdentifiers());
			Assert.assertEquals("a record made persistent after the scan was evicted from the completeness index",
					Set.of("late"), library.getAllIdentifiers());
			Assert.assertSame("a record made persistent after the scan was evicted from the cache",
					late, library.get("late"));
			Assert.assertNull("the orphan is evicted", library.get("orphan"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A cached record that {@code getDetails(provider, true, priority)} marks persistent is not removed by a
	 * cleanup that scans it while the mark is in flight. The mark is held (by
	 * {@link AudioLibrary#persistenceMarkHook}) after the record's flag is set and before it is added to the
	 * persistent identifiers; cleanup then runs on another thread, its scan passes the record (the latch in its
	 * {@code preserve} predicate is reached for it), and the mark is released only once cleanup has either
	 * finished or is blocked waiting for the record's lock. An outstanding analysis ticket keeps any tombstone
	 * the removal would leave, so the test can assert none was left.
	 */
	@Test(timeout = 60000)
	public void cleanupWaitsForAPersistenceMarkOnACachedRecord() throws Exception {
		AudioLibrary library = library();
		RecordWrites writes = library.recordWrites();
		long ticket = writes.begin();
		AtomicReference<Thread> cleaner = new AtomicReference<>();
		AtomicReference<Throwable> cleanupFailure = new AtomicReference<>();
		CountDownLatch scanned = new CountDownLatch(1);

		try {
			WaveDetails late = complete("late");
			library.include(late);

			library.persistenceMarkHook = id -> {
				Thread cleanup = new Thread(() -> library.cleanup(other -> {
					if (other.equals("late")) scanned.countDown();
					return false;
				}), "cleanup");
				cleanup.setUncaughtExceptionHandler((t, e) -> cleanupFailure.set(e));
				cleaner.set(cleanup);
				cleanup.start();

				try {
					scanned.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}

				awaitBlockedOrDone(cleanup);
			};

			WaveDetails marked = library.getDetails(
					new DynamicWaveDataProvider("late", SAMPLE_RATE), true, AudioLibrary.HIGH_PRIORITY).get();
			library.persistenceMarkHook = null;

			Assert.assertNotNull("the persistence mark never ran", cleaner.get());
			cleaner.get().join();
			Assert.assertNull("cleanup failed", cleanupFailure.get());

			Assert.assertSame(late, marked);
			Assert.assertTrue(late.isPersistent());
			Assert.assertEquals(Set.of("late"), library.getPersistentIdentifiers());
			Assert.assertEquals("a record marked persistent during cleanup was evicted from the completeness index",
					Set.of("late"), library.getAllIdentifiers());
			Assert.assertSame("a record marked persistent during cleanup was evicted from the cache",
					late, library.get("late"));
			Assert.assertEquals("a record marked persistent during cleanup was tombstoned",
					0, writes.tombstoneCount());
		} finally {
			library.persistenceMarkHook = null;
			writes.end(ticket);
			library.stop(5);
		}
	}

	/**
	 * Two analyses requested at once from different threads are both submitted. The first request
	 * is held while it reads its provider's identifier for the submission, and the second request
	 * is made and submitted in that window; the first must then still return its job's future
	 * rather than fail because another submission was made while it was being prepared.
	 */
	@Test(timeout = 60000)
	public void concurrentRequestsAreBothSubmitted() throws Exception {
		AudioLibrary library = library();
		CountDownLatch holding = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		DynamicWaveDataProvider held = new DynamicWaveDataProvider("held", SAMPLE_RATE) {
			/** How many times the identifier has been read. */
			private final AtomicInteger reads = new AtomicInteger();

			@Override
			public String getIdentifier() {
				if (reads.incrementAndGet() == 2) {
					holding.countDown();

					try {
						release.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(e);
					}
				}

				return super.getIdentifier();
			}
		};

		FutureTask<CompletableFuture<WaveDetails>> first = new FutureTask<>(
				() -> library.getDetails(held, false, AudioLibrary.BACKGROUND_PRIORITY));

		try {
			new Thread(first, "first-request").start();
			// A submission that does not read the identifier again never reaches the hold
			holding.await(5, TimeUnit.SECONDS);
			Assert.assertNotNull(library.getDetails(
					new DynamicWaveDataProvider("other", SAMPLE_RATE), false, AudioLibrary.BACKGROUND_PRIORITY));
			release.countDown();

			// get() rethrows, as an ExecutionException, any failure of the first request
			Assert.assertNotNull("the first request was not submitted", first.get(30, TimeUnit.SECONDS));
		} finally {
			release.countDown();
			library.stop(5);
		}
	}

	/**
	 * Waits until the given thread has finished or is blocked on a monitor; the only monitor contended while
	 * the persistence mark is held is the record's lock, which the waiting thread holds.
	 *
	 * @param thread the thread to wait for
	 */
	private static void awaitBlockedOrDone(Thread thread) {
		Thread.State state = thread.getState();
		while (state != Thread.State.BLOCKED && state != Thread.State.TERMINATED) {
			Thread.onSpinWait();
			state = thread.getState();
		}
	}

	/** Resetting similarities clears the similarity map of every held record. */
	@Test(timeout = 60000)
	public void resetSimilaritiesClearsHeldRecords() throws IOException {
		AudioLibrary library = library();

		try {
			WaveDetails a = complete("a");
			WaveDetails b = complete("b");
			a.getSimilarities().put("b", 0.75);
			b.getSimilarities().put("a", 0.75);
			library.include(a);
			library.include(b);

			library.resetSimilarities();

			Assert.assertTrue(a.getSimilarities().isEmpty());
			Assert.assertTrue(b.getSimilarities().isEmpty());
		} finally {
			library.stop(5);
		}
	}

	/** The library's configuration accessors return what was set. */
	@Test(timeout = 60000)
	public void configurationAccessors() throws IOException {
		AudioLibrary library = library();

		try {
			Assert.assertEquals(SAMPLE_RATE, library.getSampleRate());
			Assert.assertNotNull(library.getRoot());
			Assert.assertNull("no store is configured", library.getStore());
			Assert.assertNull("no feature provider is configured", library.currentModelId());
			Assert.assertNull(library.getPrototypeIndex());
			Assert.assertTrue("a missing prototype index is stale", library.isPrototypeIndexStale());
			Assert.assertFalse("a library without a store never re-analyses", library.isReanalysisNeeded());

			DoubleConsumer progress = p -> { };
			Consumer<Exception> errors = e -> { };
			library.setProgressListener(progress);
			library.setErrorListener(errors);
			Assert.assertSame(progress, library.getProgressListener());
			Assert.assertSame(errors, library.getErrorListener());

			Assert.assertFalse(library.isPaused());
			library.pause();
			Assert.assertTrue(library.isPaused());
			library.resume();
			Assert.assertFalse(library.isPaused());
		} finally {
			library.stop(5);
		}
	}
}
