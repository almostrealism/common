/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.studio.persistence.test;

import org.almostrealism.audio.api.Audio;
import org.almostrealism.studio.persistence.AudioLibraryDataWriter;
import org.almostrealism.studio.persistence.LibraryDestination;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Verifies that an {@link AudioLibraryDataWriter} created from a group key and a path
 * prefix keeps every recording it writes, across more than one flush of its write queue.
 */
public class AudioLibraryDataWriterFlushTest extends TestSuiteBase {

	/** Number of recordings written: more than one flush of the write queue. */
	private static final int RECORDINGS = AudioLibraryDataWriter.WRITE_SIZE + 8;

	/** Temporary directory holding the destination, removed in teardown. */
	private Path tempDir;

	/**
	 * Creates the temporary directory.
	 *
	 * @throws IOException if directory creation fails
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("audio-library-data-writer-flush-test");
	}

	/**
	 * Recursively deletes the temporary directory.
	 *
	 * @throws IOException if directory traversal fails
	 */
	@After
	public void tearDown() throws IOException {
		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
			}
		}
	}

	/**
	 * Writes more recordings than one flush of the write queue holds, then reads the
	 * destination back: every recording must be there, not only those of the last flush.
	 */
	@Test(timeout = 120000)
	public void everyFlushIsKept() {
		assertEveryRecordingKept(tempDir.resolve("recordings").toString());
	}

	/**
	 * A prefix whose directory does not exist yet is created by the first flush, as it was
	 * before the destination was opened in append mode, so no recording is lost.
	 */
	@Test(timeout = 120000)
	public void missingParentDirectoryIsCreated() {
		Path parent = tempDir.resolve("new-dir").resolve("nested");
		Assert.assertFalse(Files.exists(parent));

		assertEveryRecordingKept(parent.resolve("recordings").toString());
		Assert.assertTrue(Files.isDirectory(parent));
	}

	/**
	 * Re-opening a writer on a prefix that already holds batch files adds new files after
	 * them instead of overwriting them, so recordings from both sessions are read back.
	 */
	@Test(timeout = 120000)
	public void reopenedWriterKeepsEarlierSessions() {
		String prefix = tempDir.resolve("recordings").toString();
		writeRecordings(prefix);
		writeRecordings(prefix);

		Assert.assertEquals("Recordings read back after two sessions",
				2 * RECORDINGS, countRecordings(prefix));
	}

	/**
	 * Writes {@link #RECORDINGS} recordings to the prefix and asserts that all of them are
	 * read back.
	 *
	 * @param prefix the destination path prefix
	 */
	private static void assertEveryRecordingKept(String prefix) {
		writeRecordings(prefix);
		Assert.assertEquals("Recordings read back from the destination",
				RECORDINGS, countRecordings(prefix));
	}

	/**
	 * Counts the recordings stored at the prefix.
	 *
	 * @param prefix the destination path prefix
	 * @return the number of recordings across all batch files
	 */
	private static int countRecordings(String prefix) {
		return new LibraryDestination(prefix).load().stream()
				.mapToInt(Audio.AudioLibraryData::getRecordingsCount).sum();
	}

	/**
	 * Writes {@link #RECORDINGS} recordings to the prefix through one writer session,
	 * more than one flush of the write queue.
	 *
	 * @param prefix the destination path prefix
	 */
	private static void writeRecordings(String prefix) {
		AudioLibraryDataWriter writer = new AudioLibraryDataWriter("group", prefix);

		try {
			for (int i = 0; i < RECORDINGS * AudioLibraryDataWriter.RECORD_SIZE; i++) {
				writer.bufferData(silence());
			}

			writer.reset();
		} finally {
			writer.destroy();
		}
	}

	/**
	 * Returns a silent wave-detail entry.
	 *
	 * @return the entry
	 */
	private static Audio.WaveDetailData silence() {
		return Audio.WaveDetailData.newBuilder()
				.setSampleRate(44100)
				.setChannelCount(1)
				.setFrameCount(100)
				.setSilent(true)
				.build();
	}
}
