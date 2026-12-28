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

package org.almostrealism.audio.notes;

import io.almostrealism.relation.Producer;
import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.audio.tone.KeyboardTuning;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Pins that a single {@link NoteAudioProvider} can have its cached audio requested
 * and released from several threads at once.
 *
 * <p>A note source that rebuilds its providers releases the ones it replaced, and two
 * rebuilds running at once (a library change arriving while background analysis is
 * underway) release the same discarded provider concurrently. The provider's
 * per-note bookkeeping must tolerate that rather than raising
 * {@link java.util.ConcurrentModificationException} from one release iterating its
 * entries while another clears them.</p>
 */
public class NoteAudioProviderConcurrencyTest extends TestSuiteBase implements AudioTestFeatures {

	/** Number of worker threads started by each concurrent scenario. */
	private static final int THREADS = 8;

	/** Number of operations each worker performs. */
	private static final int ITERATIONS_PER_THREAD = 20000;

	/**
	 * Requesting and releasing a provider's cached audio from several threads at once
	 * completes without raising, and leaves the provider usable.
	 *
	 * @throws InterruptedException if interrupted while joining the workers
	 */
	@Test(timeout = 60000)
	public void concurrentReleaseAndRequestDoNotRaise() throws InterruptedException {
		NoteAudioProvider note = NoteAudioProvider.create(getTestWavPath(), WesternChromatic.C1);

		List<Throwable> failures = runConcurrently((t, i) -> {
			if (t % 2 == 0) {
				note.getAudio(WesternChromatic.C1, i % 2);
			} else {
				note.releaseCachedAudio();
			}
		});

		Assert.assertTrue("concurrent release raised " + failures, failures.isEmpty());

		note.releaseCachedAudio();
		Assert.assertEquals(0, note.getCachedAudioCount());
		Assert.assertNotNull(note.getAudio(WesternChromatic.C1, 0));
	}

	/**
	 * Changing a provider's tuning while other threads request its audio completes
	 * without raising. A tuning change releases the per-note cache, so it races
	 * {@link NoteAudioProvider#getAudio} exactly as an explicit release does.
	 *
	 * @throws InterruptedException if interrupted while joining the workers
	 */
	@Test(timeout = 60000)
	public void concurrentTuningChangeAndRequestDoNotRaise() throws InterruptedException {
		NoteAudioProvider note = NoteAudioProvider.create(getTestWavPath(), WesternChromatic.C1);
		KeyboardTuning first = new DefaultKeyboardTuning();
		KeyboardTuning second = new DefaultKeyboardTuning(432);

		List<Throwable> failures = runConcurrently((t, i) -> {
			if (t % 2 == 0) {
				note.getAudio(WesternChromatic.A4, i % 2);
			} else {
				note.setTuning(i % 2 == 0 ? first : second);
			}
		});

		Assert.assertTrue("concurrent tuning change raised " + failures, failures.isEmpty());

		note.setTuning(null);
		Assert.assertEquals(0, note.getCachedAudioCount());
		Assert.assertNotNull(note.getAudio(WesternChromatic.A4, 0));
	}

	/**
	 * Setting the tuning a provider already has keeps its per-note producers, while
	 * setting a different tuning discards them so the next request recomputes the audio
	 * at the new pitch.
	 */
	@Test(timeout = 60000)
	public void setTuningReleasesOnlyWhenTuningChanges() {
		KeyboardTuning tuning = new DefaultKeyboardTuning();
		NoteAudioProvider note = NoteAudioProvider.create(getTestWavPath(), WesternChromatic.C1, tuning);

		Producer<PackedCollection> original = note.getAudio(WesternChromatic.A4, 0);
		Assert.assertSame(original, note.getAudio(WesternChromatic.A4, 0));

		note.setTuning(tuning);
		Assert.assertSame("same tuning must keep the cached producer",
				original, note.getAudio(WesternChromatic.A4, 0));

		note.setTuning(new DefaultKeyboardTuning(432));
		Assert.assertNotSame("a new tuning must discard the cached producer",
				original, note.getAudio(WesternChromatic.A4, 0));
	}

	/**
	 * Runs {@link #THREADS} workers, released together, each invoking {@code action}
	 * with its thread index and iteration number {@link #ITERATIONS_PER_THREAD} times.
	 * Workers are daemon threads, so a worker stalled by a deadlock cannot keep the test
	 * JVM alive after the test's timeout interrupts the joining thread.
	 *
	 * @param action the operation each worker performs per iteration
	 * @return every throwable a worker raised, empty when none did
	 * @throws InterruptedException if interrupted while joining the workers
	 */
	private static List<Throwable> runConcurrently(WorkerAction action) throws InterruptedException {
		CountDownLatch start = new CountDownLatch(1);
		List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
		List<Thread> workers = new ArrayList<>();

		for (int t = 0; t < THREADS; t++) {
			int thread = t;
			Thread worker = new Thread(() -> {
				try {
					start.await();
					for (int i = 0; i < ITERATIONS_PER_THREAD; i++) {
						action.run(thread, i);
					}
				} catch (Throwable e) {
					failures.add(e);
				}
			});
			worker.setDaemon(true);
			workers.add(worker);
			worker.start();
		}

		start.countDown();
		for (Thread worker : workers) {
			worker.join();
		}

		return failures;
	}

	/** One iteration of a concurrent worker. */
	@FunctionalInterface
	private interface WorkerAction {
		/**
		 * Performs one iteration.
		 *
		 * @param thread    index of the worker thread
		 * @param iteration iteration number within that worker
		 */
		void run(int thread, int iteration);
	}
}
