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
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Verifies that an {@link AudioLibrary} asked for details once it has been
 * {@link AudioLibrary#stop(int) stopped} answers as for a failed analysis, rather
 * than failing in its caller: a file added to the library's folder while the
 * library is stopping (by an import, say) is simply not analysed then.
 */
public class AudioLibraryStoppedRequestTest extends TestSuiteBase {

	/**
	 * Details asked for after stop are empty (non-blocking request) or a failed
	 * future (asynchronous request), and the stopped library counts no job.
	 */
	@Test(timeout = 60000)
	public void requestAfterStopIsAnsweredAsFailed() throws IOException {
		File root = Files.createTempDirectory("audio-library-stopped-test").toFile();
		root.deleteOnExit();

		AudioLibrary library = new AudioLibrary(root, 44100);
		Assert.assertTrue("library did not stop", library.stop(5));

		File file = new File(root, "added.wav");
		Files.write(file.toPath(), "wave-content".getBytes());
		file.deleteOnExit();

		int jobs = library.getTotalJobs();

		Optional<WaveDetails> now = library.getDetailsForFileNow(file.getPath(), true);
		Assert.assertTrue("a stopped library returned details", now.isEmpty());

		CompletableFuture<WaveDetails> later = library.getDetailsForFile(file.getPath(), true);
		Assert.assertTrue("a stopped library left the request waiting", later.isDone());
		Assert.assertTrue("a stopped library did not fail the request", later.isCompletedExceptionally());

		Assert.assertEquals("a stopped library counted a job it did not run", jobs, library.getTotalJobs());
	}
}
