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

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.tone.WesternChromatic;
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

	/**
	 * Requesting and releasing a provider's cached audio from several threads at once
	 * completes without raising, and leaves the provider usable.
	 *
	 * @throws InterruptedException if interrupted while joining the workers
	 */
	@Test(timeout = 60000)
	public void concurrentReleaseAndRequestDoNotRaise() throws InterruptedException {
		NoteAudioProvider note = NoteAudioProvider.create(getTestWavPath(), WesternChromatic.C1);

		int threads = 8;
		int iterationsPerThread = 20000;
		CountDownLatch start = new CountDownLatch(1);
		List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
		List<Thread> workers = new ArrayList<>();

		for (int t = 0; t < threads; t++) {
			boolean requester = (t % 2 == 0);
			Thread worker = new Thread(() -> {
				try {
					start.await();
					for (int i = 0; i < iterationsPerThread; i++) {
						if (requester) {
							note.getAudio(WesternChromatic.C1, i % 2);
						} else {
							note.releaseCachedAudio();
						}
					}
				} catch (Throwable e) {
					failures.add(e);
				}
			});
			workers.add(worker);
			worker.start();
		}

		start.countDown();
		for (Thread worker : workers) {
			worker.join();
		}

		Assert.assertTrue("concurrent release raised " + failures, failures.isEmpty());

		note.releaseCachedAudio();
		Assert.assertEquals(0, note.getCachedAudioCount());
		Assert.assertNotNull(note.getAudio(WesternChromatic.C1, 0));
	}
}
