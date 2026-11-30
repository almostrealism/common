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

import org.almostrealism.audio.data.WaveDetailsJob;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Verifies the contract of {@link AudioLibrary#stop(int)}: when the analysis
 * worker ignores the interrupt sent by {@code shutdownNow()} and keeps running,
 * {@code stop} must report that the worker may still be running by returning
 * {@code false}, so callers know the backing store has to stay open.
 */
public class AudioLibraryStopTest extends TestSuiteBase {

	/**
	 * Submits a job whose runner swallows interrupts and only completes once a
	 * latch is released. {@code stop(1)} resumes the worker, waits one second,
	 * interrupts it, and waits one more second; because the interrupt is ignored
	 * it must return {@code false}.
	 */
	@Test(timeout = 60000)
	public void stopReturnsFalseWhenWorkerIgnoresInterrupt() throws Exception {
		File root = Files.createTempDirectory("audio-library-stop-test").toFile();
		root.deleteOnExit();

		AudioLibrary library = new AudioLibrary(root, 44100);

		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		WaveDetailsJob job = new WaveDetailsJob(j -> {
			started.countDown();
			boolean released = false;
			while (!released) {
				try {
					release.await();
					released = true;
				} catch (InterruptedException e) {
					// deliberately ignore the interrupt to model a worker that
					// does not honor shutdownNow()
				}
			}
			return null;
		}, null, true, 1.0);

		try {
			library.submitJob(job);
			Assert.assertTrue("Worker never started", started.await(10, TimeUnit.SECONDS));

			Assert.assertFalse("stop() must report the worker may still be running",
					library.stop(1));
		} finally {
			release.countDown();
			library.stop(1);
		}
	}
}
