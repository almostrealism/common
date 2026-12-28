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

package org.almostrealism.studio.persistence.test;

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.LibraryOrigins;
import org.almostrealism.audio.WavFile;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Verifies {@link LibraryOrigins#record(File, SampleOrigin)} over a
 * {@link ProtobufWaveDetailsStore}: an origin is added to an existing record, is held
 * pending for content not yet analysed and applied when analysis creates the record,
 * survives the library being closed and reopened before that analysis, and survives a
 * re-analysis that read the record before the origin was recorded.
 */
public class AudioLibraryOriginTest extends TestSuiteBase {

	/** Sample rate of the fixture files and the library. */
	private static final int SAMPLE_RATE = 44100;

	/** Frames in each fixture file. */
	private static final int FRAMES = 4410;

	/** The origin recorded in most tests. */
	private static final SampleOrigin ORIGIN =
			new SampleOrigin("store.example", "Pack 1", "https://store.example/packs/1");

	/** A second, different origin of the same content. */
	private static final SampleOrigin SECOND =
			new SampleOrigin("store.example", "Pack 2", null);

	/**
	 * An origin recorded on a record that exists is added to it; recording an equal one adds
	 * nothing; a second, different origin is appended after the first.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 120000)
	public void recordsOnExistingRecord() throws Exception {
		File root = newDir("origin-existing-root");
		File file = writeWav(root, "a.wav", 0.25);
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(newDir("origin-existing-store"));
		AudioLibrary library = new AudioLibrary(new FileWaveDataProviderNode(root), SAMPLE_RATE, store);
		try {
			Assert.assertNotNull(library.getDetailsForFileAwait(file.getPath(), false));

			Assert.assertTrue(library.getOrigins().record(file, ORIGIN));
			Assert.assertFalse("an equal origin adds nothing", library.getOrigins().record(file, ORIGIN));
			Assert.assertTrue(library.getOrigins().record(file, SECOND));

			String id = identifier(file);
			Assert.assertEquals(List.of(ORIGIN, SECOND), library.get(id).getOrigins().all());
			Assert.assertTrue(library.getOrigins().pending(id).isEmpty());
		} finally {
			library.stop();
			store.close();
		}
	}

	/**
	 * An origin recorded before the file has a record is pending, and is written into the
	 * record when analysis first creates it.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 120000)
	public void pendingOriginAppliedWhenRecordCreated() throws Exception {
		File root = newDir("origin-pending-root");
		File file = writeWav(root, "b.wav", 0.5);
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(newDir("origin-pending-store"));
		AudioLibrary library = new AudioLibrary(new FileWaveDataProviderNode(root), SAMPLE_RATE, store);
		try {
			String id = identifier(file);
			Assert.assertTrue(library.getOrigins().record(file, ORIGIN));
			Assert.assertNull(store.get(id));
			Assert.assertEquals(List.of(ORIGIN), library.getOrigins().pending(id));

			WaveDetails details = library.getDetailsForFileAwait(file.getPath(), false);
			Assert.assertEquals(List.of(ORIGIN), details.getOrigins().all());
			Assert.assertEquals(List.of(ORIGIN), store.get(id).getOrigins().all());
			Assert.assertTrue(library.getOrigins().pending(id).isEmpty());
		} finally {
			library.stop();
			store.close();
		}
	}

	/**
	 * A pending origin survives quitting before analysis: a library reopened over the same
	 * store applies it when the record is created, and the store forgets it once the record
	 * carrying it has been flushed.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 120000)
	public void pendingOriginSurvivesReopenBeforeAnalysis() throws Exception {
		File root = newDir("origin-reopen-root");
		File storeDir = newDir("origin-reopen-store");
		File file = writeWav(root, "c.wav", 0.75);
		String id = identifier(file);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir);
		AudioLibrary library = new AudioLibrary(new FileWaveDataProviderNode(root), SAMPLE_RATE, store);
		try {
			library.pause();
			Assert.assertTrue(library.getOrigins().record(file, ORIGIN));
		} finally {
			library.stop();
			store.close();
		}

		ProtobufWaveDetailsStore reopenedStore = new ProtobufWaveDetailsStore(storeDir);
		AudioLibrary reopened = new AudioLibrary(new FileWaveDataProviderNode(root), SAMPLE_RATE, reopenedStore);
		try {
			Assert.assertNull("no record was written before quitting", reopenedStore.get(id));
			Assert.assertEquals(List.of(ORIGIN), reopened.getOrigins().pending(id));

			WaveDetails details = reopened.getDetailsForFileAwait(file.getPath(), false);
			Assert.assertEquals(List.of(ORIGIN), details.getOrigins().all());
		} finally {
			reopened.stop();
			reopenedStore.close();
		}

		ProtobufWaveDetailsStore finalStore = new ProtobufWaveDetailsStore(storeDir);
		try {
			Assert.assertEquals(List.of(ORIGIN), finalStore.get(id).getOrigins().all());
			Assert.assertTrue("applied and flushed, so no longer pending", finalStore.pendingOrigins().isEmpty());
		} finally {
			finalStore.close();
		}
	}

	/**
	 * Deterministic interleaving of a re-analysis and an origin being recorded: the job
	 * reads the record (without the origin), the origin is recorded while the job is
	 * computing, then the job writes its copy back. The origin must survive.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 120000)
	public void originSurvivesConcurrentReanalysis() throws Exception {
		File root = newDir("origin-race-root");
		File file = writeWav(root, "d.wav", 0.125);
		String id = identifier(file);

		CountDownLatch jobHoldsStaleCopy = new CountDownLatch(1);
		CountDownLatch originRecorded = new CountDownLatch(1);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(newDir("origin-race-store"));
		AudioLibrary library = new AudioLibrary(new FileWaveDataProviderNode(root), SAMPLE_RATE, store) {
			@Override
			protected WaveDetails computeDetails(WaveDataProvider provider, WaveDetails existing, boolean persistent) {
				WaveDetails computed = super.computeDetails(provider, existing, persistent);
				if (existing != null) {
					jobHoldsStaleCopy.countDown();
					await(originRecorded);
				}
				return computed;
			}
		};

		try {
			// An incomplete record, so the next request re-analyses it in place
			library.include(new WaveDetails(id, SAMPLE_RATE));

			CompletableFuture<WaveDetails> job = library.getDetailsForFile(file.getPath(), true);
			Assert.assertTrue(jobHoldsStaleCopy.await(60, TimeUnit.SECONDS));

			Assert.assertTrue(library.getOrigins().record(file, ORIGIN));
			originRecorded.countDown();

			job.get(60, TimeUnit.SECONDS);
			Assert.assertEquals("the job's write-back kept the origin recorded after it read the record",
					List.of(ORIGIN), store.get(id).getOrigins().all());
		} finally {
			originRecorded.countDown();
			library.stop();
			store.close();
		}
	}

	/** Waits for a latch, failing the calling job if interrupted or timed out. */
	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("timed out");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	/** Returns the content identifier of a file. */
	private static String identifier(File file) {
		return new FileWaveDataProvider(file).getIdentifier();
	}

	/** Creates a temporary directory removed on exit. */
	private static File newDir(String prefix) throws IOException {
		File dir = Files.createTempDirectory(prefix).toFile();
		dir.deleteOnExit();
		return dir;
	}

	/**
	 * Writes a mono 16-bit WAV filled with a constant value, so distinct values give
	 * distinct content identities.
	 */
	private static File writeWav(File dir, String name, double value) throws IOException {
		File file = new File(dir, name);
		try (WavFile wav = WavFile.newWavFile(file, 1, FRAMES, 16, SAMPLE_RATE)) {
			double[][] data = new double[1][FRAMES];
			for (int i = 0; i < FRAMES; i++) data[0][i] = value;
			wav.writeFrames(data, FRAMES);
		}
		return file;
	}
}
