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
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Verifies that {@link AudioLibrary#getStoredDetailsForFile(String)} reports what a
 * library already holds for a file and never has anything computed.
 */
public class AudioLibraryStoredDetailsTest extends TestSuiteBase {
	/** The library directory. */
	private File root;

	/** The library under test. */
	private AudioLibrary library;

	/**
	 * Opens a library over an empty directory.
	 *
	 * @throws IOException if the directory cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		root = Files.createTempDirectory("audio-library-stored-details").toFile();
		root.deleteOnExit();
		library = new AudioLibrary(root, 44100);
	}

	/** Stops the library. */
	@After
	public void tearDown() { library.stop(5); }

	/** A file that has not been analysed has no stored details, and asking submits no job. */
	@Test(timeout = 60000)
	public void unanalysedFileIsNotAnalysed() {
		File file = tone("tone.wav");
		int jobs = library.getTotalJobs();

		Assert.assertEquals(Optional.empty(), library.getStoredDetailsForFile(file.getPath()));
		Assert.assertEquals("no job is submitted", jobs, library.getTotalJobs());
	}

	/**
	 * The details of an analysed file are found by its path, and by the path of a copy
	 * with the same content, without a further job.
	 *
	 * @throws Exception if the file cannot be analysed or copied
	 */
	@Test(timeout = 120000)
	public void analysedFileIsFoundByContent() throws Exception {
		File file = tone("tone.wav");
		WaveDetails analysed = library.getDetailsForFile(file.getPath(), true).get(90, TimeUnit.SECONDS);
		int jobs = library.getTotalJobs();

		File copy = new File(root, "copy.wav");
		Files.copy(file.toPath(), copy.toPath());

		for (File f : new File[] { file, copy }) {
			WaveDetails stored = library.getStoredDetailsForFile(f.getPath()).orElseThrow();
			Assert.assertEquals(analysed.getIdentifier(), stored.getIdentifier());
			Assert.assertEquals(4410, stored.getFrameCount());
		}

		Assert.assertEquals("no job is submitted", jobs, library.getTotalJobs());
	}

	/** A path that names no readable file has no stored details. */
	@Test(timeout = 60000)
	public void missingFileHasNone() {
		Assert.assertEquals(Optional.empty(), library.getStoredDetailsForFile(null));
		Assert.assertEquals(Optional.empty(),
				library.getStoredDetailsForFile(new File(root, "missing.wav").getPath()));
	}

	/** Writes a tenth of a second of audio to the given name in the library directory. */
	private File tone(String name) {
		File file = new File(root, name);
		try (WaveData data = new WaveData(1, 4410, 44100)) {
			Assert.assertTrue("Fixture file could not be written", data.save(file));
		}
		return file;
	}
}
