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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.io.Console;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Tests that {@link WaveData#save(File)} gives up and reports failure when the audio
 * cannot be written, so a caller never takes a file with frames missing for a saved one.
 */
public class WaveDataSaveFailureTest extends TestSuiteBase {

	/** Length in bytes of the WAV header written before the first frame. */
	private static final int HEADER_LENGTH = 44;

	/** Enough stereo 24-bit frames that they cannot all wait in a pipe nobody reads. */
	private static final int FRAMES = 1 << 16;

	/** Holds the pipe. */
	@Rule public TemporaryFolder folder = new TemporaryFolder();

	/**
	 * A write refused part way through the audio ends the save at once and is reported. The save
	 * must not carry on with the frames after the refused one: if writing worked again meanwhile
	 * (space was freed, say), that would leave a file with a gap in it, reported as saved.
	 * Carrying on shows as one warning for every remaining frame. The writes are refused by a
	 * named pipe whose reader takes the header and leaves.
	 *
	 * @throws Exception if the pipe cannot be created or read
	 */
	@Test(timeout = 30000)
	public void refusedWriteEndsTheSave() throws Exception {
		File pipe = new File(folder.getRoot(), "refusing.wav");
		Process create = new ProcessBuilder("mkfifo", pipe.getPath()).inheritIO().start();
		Assert.assertEquals("the pipe is created", 0, create.waitFor());

		CompletableFuture<Integer> header = CompletableFuture.supplyAsync(() -> {
			try (DataInputStream in = new DataInputStream(new FileInputStream(pipe))) {
				byte[] read = new byte[HEADER_LENGTH];
				in.readFully(read);
				return read.length;
			} catch (IOException e) {
				throw new IllegalStateException(e);
			}
		});

		WaveData data = new WaveData(2, FRAMES, OutputLine.sampleRate);
		List<String> warnings = new CopyOnWriteArrayList<>();
		Consumer<String> listener = line -> {
			if (line.contains("Broken pipe")) warnings.add(line);
		};

		Console.root().addListener(listener);
		try {
			Assert.assertFalse("a refused write is not a saved file", data.save(pipe));
		} finally {
			Console.root().removeListener(listener);
			data.destroy();
		}

		Assert.assertEquals("the header was accepted, so the audio was refused",
				HEADER_LENGTH, header.get(10, TimeUnit.SECONDS).intValue());
		Assert.assertEquals("the save stops at the first refused write", 1, warnings.size());
	}
}
