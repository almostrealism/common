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

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Verifies the contract of {@link AudioLibrary#getDetailsForFile(String, boolean)}:
 * the returned future carries the computed details on success, and completes
 * exceptionally (never with {@code null}) when no details can be computed.
 */
public class AudioLibraryDetailsForFileTest extends TestSuiteBase {

	/**
	 * A file that does not exist is unreadable, so the analysis job completes with
	 * {@code null}; the returned future must instead complete exceptionally with an
	 * {@link IllegalStateException} that names the file.
	 */
	@Test(timeout = 60000)
	public void missingFileCompletesExceptionally() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			String path = new File(root, "missing.wav").getAbsolutePath();
			CompletableFuture<WaveDetails> future = library.getDetailsForFile(path, true);

			try {
				WaveDetails details = future.get(30, TimeUnit.SECONDS);
				Assert.fail("Expected exceptional completion, got " + details);
			} catch (ExecutionException e) {
				Assert.assertTrue("Cause must be IllegalStateException, was " + e.getCause(),
						e.getCause() instanceof IllegalStateException);
				Assert.assertTrue("Message must name the file: " + e.getCause().getMessage(),
						e.getCause().getMessage().contains(path));
			}

			Assert.assertTrue(future.isCompletedExceptionally());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A readable file must produce a future that completes normally with details
	 * whose frame count and sample rate match the file that was written.
	 */
	@Test(timeout = 120000)
	public void readableFileCompletesWithDetails() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			File file = new File(root, "tone.wav");
			int frames = 4410;
			try (WaveData data = new WaveData(1, frames, 44100)) {
				Assert.assertTrue("Fixture file could not be written", data.save(file));
			}

			WaveDetails details = library.getDetailsForFile(file.getAbsolutePath(), true)
					.get(90, TimeUnit.SECONDS);

			Assert.assertNotNull(details);
			Assert.assertEquals(frames, details.getFrameCount());
			Assert.assertEquals(44100, details.getSampleRate());
		} finally {
			library.stop(5);
		}
	}

	/** Creates a fresh temporary directory to serve as a library root. */
	private static File newRoot() throws IOException {
		File root = Files.createTempDirectory("audio-library-details-test").toFile();
		root.deleteOnExit();
		return root;
	}
}
