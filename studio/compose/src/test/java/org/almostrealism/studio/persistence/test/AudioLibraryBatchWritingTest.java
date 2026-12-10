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
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.audio.synth.InterpolatedAudioSynthesisModel;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.studio.persistence.AudioLibraryPersistence;
import org.almostrealism.studio.persistence.GeneratedSourceLibrary;
import org.almostrealism.studio.persistence.LibraryDestination;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Pins how the protobuf library writers split their content into batches.
 *
 * <p>{@link AudioLibraryPersistence#saveLibrary}, {@link AudioLibraryPersistence#saveRecordings}
 * and {@link GeneratedSourceLibrary#save()} all fill an {@link Audio.AudioLibraryData} message
 * until its serialized size passes {@link AudioLibraryPersistence#batchSize}, then write it to the
 * next output stream. These tests record, for each of them, how many streams are requested, what
 * each batch holds, where the prototype index lands, and what is logged per batch.</p>
 */
public class AudioLibraryBatchWritingTest extends TestSuiteBase {

	/** The batch size in force before each test, restored afterwards. */
	private int originalBatchSize;

	/** Temporary directory for file-backed destinations, removed in teardown. */
	private Path tempDir;

	/**
	 * Records the global batch size and creates the temporary directory.
	 *
	 * @throws IOException if the directory cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		originalBatchSize = AudioLibraryPersistence.batchSize;
		tempDir = Files.createTempDirectory("audio-library-batch-test");
	}

	/**
	 * Restores the global batch size and deletes the temporary directory.
	 *
	 * @throws IOException if directory traversal fails
	 */
	@After
	public void tearDown() throws IOException {
		AudioLibraryPersistence.batchSize = originalBatchSize;

		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder())
						.map(Path::toFile)
						.forEach(File::delete);
			}
		}
	}

	/**
	 * Collects every stream a writer requests, so the batches can be decoded afterwards.
	 */
	private static class CapturingStreams implements Supplier<OutputStream> {
		/** The streams handed out, in request order. */
		private final List<ByteArrayOutputStream> streams = new ArrayList<>();

		@Override
		public OutputStream get() {
			ByteArrayOutputStream stream = new ByteArrayOutputStream();
			streams.add(stream);
			return stream;
		}

		/**
		 * Decodes every captured stream as one library batch.
		 *
		 * @return the batches, in the order they were written
		 * @throws IOException if a stream does not hold a valid message
		 */
		List<Audio.AudioLibraryData> batches() throws IOException {
			List<Audio.AudioLibraryData> batches = new ArrayList<>();
			for (ByteArrayOutputStream stream : streams) {
				batches.add(Audio.AudioLibraryData.parseFrom(stream.toByteArray()));
			}
			return batches;
		}
	}

	/**
	 * Runs the given action while recording every line logged to the root console.
	 *
	 * @param action the action to run
	 * @return the lines logged while it ran
	 * @throws IOException if the action fails
	 */
	private List<String> logged(IoAction action) throws IOException {
		List<String> lines = new CopyOnWriteArrayList<>();
		Consumer<String> listener = lines::add;
		Console.root().addListener(listener);

		try {
			action.run();
		} finally {
			Console.root().removeListener(listener);
		}

		return lines;
	}

	/** An action that may fail with an {@link IOException}. */
	@FunctionalInterface
	private interface IoAction {
		/**
		 * Runs the action.
		 *
		 * @throws IOException if it fails
		 */
		void run() throws IOException;
	}

	/**
	 * Returns a recording with the given key.
	 *
	 * @param key the recording key
	 * @return the recording
	 */
	private static Audio.WaveRecording recording(String key) {
		return Audio.WaveRecording.newBuilder().setKey(key).setOrderIndex(1).build();
	}

	/**
	 * Returns details complete enough to be streamed by {@link AudioLibrary#allDetails()}.
	 *
	 * @param identifier the details identifier
	 * @return the details
	 */
	private static WaveDetails completeDetails(String identifier) {
		WaveDetails details = new WaveDetails(identifier, 44100);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureData(new PackedCollection(1));
		details.setSimilarities(new HashMap<>());
		return details;
	}

	/**
	 * Returns a prototype index naming the given identifier.
	 *
	 * @param identifier the prototype identifier
	 * @return the index
	 */
	private static PrototypeIndexData prototypeIndex(String identifier) {
		return new PrototypeIndexData(1234L,
				List.of(new PrototypeIndexData.Community(identifier, 0.5, List.of(identifier))));
	}

	/**
	 * Returns a small synthesis model.
	 *
	 * @return the model
	 */
	private static InterpolatedAudioSynthesisModel model() {
		PackedCollection levelData = new PackedCollection(2, 3);
		levelData.fill(0.1, 0.2, 0.3, 0.4, 0.5, 0.6);
		return new InterpolatedAudioSynthesisModel(new double[] {1.0, 2.0}, 400.0, levelData);
	}

	/**
	 * With a batch size every message exceeds, each recording is written to its own stream, in
	 * order.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void recordingsAreWrittenOnePerBatchWhenEachExceedsTheBatchSize() throws IOException {
		AudioLibraryPersistence.batchSize = 0;
		CapturingStreams out = new CapturingStreams();

		AudioLibraryPersistence.saveRecordings(
				List.of(recording("a"), recording("b"), recording("c")), out);

		List<Audio.AudioLibraryData> batches = out.batches();
		Assert.assertEquals(3, batches.size());
		for (int i = 0; i < 3; i++) {
			Assert.assertEquals(1, batches.get(i).getRecordingsCount());
		}
		Assert.assertEquals("a", batches.get(0).getRecordings(0).getKey());
		Assert.assertEquals("b", batches.get(1).getRecordings(0).getKey());
		Assert.assertEquals("c", batches.get(2).getRecordings(0).getKey());
	}

	/**
	 * A batch is written only once its size strictly exceeds the batch size: with the batch size
	 * equal to one recording, the first two recordings share a batch and the last is written alone.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void aBatchClosesOnlyAfterItsSizeExceedsTheBatchSize() throws IOException {
		Audio.WaveRecording a = recording("a");
		AudioLibraryPersistence.batchSize = a.getSerializedSize();
		CapturingStreams out = new CapturingStreams();

		AudioLibraryPersistence.saveRecordings(List.of(a, recording("b"), recording("c")), out);

		List<Audio.AudioLibraryData> batches = out.batches();
		Assert.assertEquals(2, batches.size());
		Assert.assertEquals(2, batches.get(0).getRecordingsCount());
		Assert.assertEquals("a", batches.get(0).getRecordings(0).getKey());
		Assert.assertEquals("b", batches.get(0).getRecordings(1).getKey());
		Assert.assertEquals(1, batches.get(1).getRecordingsCount());
		Assert.assertEquals("c", batches.get(1).getRecordings(0).getKey());
	}

	/**
	 * A library with entries but no prototype index writes no index in any batch, and each write
	 * is logged with the number of entries it held.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void libraryWithoutPrototypeIndexWritesNoIndexAndLogsEntryCount() throws IOException {
		AudioLibrary library = new AudioLibrary(tempDir.toFile(), 44100);

		try {
			library.include(completeDetails("d-1"));
			library.include(completeDetails("d-2"));

			CapturingStreams out = new CapturingStreams();
			List<String> lines = logged(() -> AudioLibraryPersistence.saveLibrary(library, out));

			List<Audio.AudioLibraryData> batches = out.batches();
			Assert.assertEquals(1, batches.size());
			Assert.assertEquals(2, batches.get(0).getInfoCount());
			Assert.assertFalse(batches.get(0).hasPrototypeIndex());
			Assert.assertTrue("Expected a log line reporting 2 entries, got " + lines,
					lines.stream().anyMatch(l -> l.contains("Wrote 2 entries (")));
		} finally {
			library.stop();
		}
	}

	/**
	 * With the default batch size, every recording lands in a single stream, and the write is
	 * logged with the number of recordings it held.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void recordingsFitInOneBatchAndTheWriteIsLoggedWithItsCount() throws IOException {
		CapturingStreams out = new CapturingStreams();

		List<String> lines = logged(() -> AudioLibraryPersistence.saveRecordings(
				List.of(recording("a"), recording("b"), recording("c")), out));

		List<Audio.AudioLibraryData> batches = out.batches();
		Assert.assertEquals(1, batches.size());
		Assert.assertEquals(3, batches.get(0).getRecordingsCount());
		Assert.assertTrue("Expected a log line reporting 3 recordings, got " + lines,
				lines.stream().anyMatch(l -> l.contains("Wrote 3 recordings (")));
	}

	/**
	 * Saving no recordings requests no stream at all.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void savingNoRecordingsRequestsNoStream() throws IOException {
		CapturingStreams out = new CapturingStreams();
		AudioLibraryPersistence.saveRecordings(List.of(), out);
		Assert.assertEquals(0, out.batches().size());
	}

	/**
	 * A library is split into one batch per entry when every entry exceeds the batch size, and the
	 * prototype index is carried by the final batch only.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void libraryBatchesCarryThePrototypeIndexOnTheLastBatchOnly() throws IOException {
		AudioLibraryPersistence.batchSize = 0;
		AudioLibrary library = new AudioLibrary(tempDir.toFile(), 44100);

		try {
			library.include(completeDetails("d-1"));
			library.include(completeDetails("d-2"));
			library.include(completeDetails("d-3"));
			library.setPrototypeIndex(prototypeIndex("d-1"));

			CapturingStreams out = new CapturingStreams();
			AudioLibraryPersistence.saveLibrary(library, out);

			List<Audio.AudioLibraryData> batches = out.batches();
			Assert.assertEquals(3, batches.size());
			for (int i = 0; i < 3; i++) {
				Assert.assertEquals(1, batches.get(i).getInfoCount());
				Assert.assertEquals("Only the last batch may hold the prototype index",
						i == 2, batches.get(i).hasPrototypeIndex());
			}
			Assert.assertEquals(1234L, batches.get(2).getPrototypeIndex().getComputedAt());
		} finally {
			library.stop();
		}
	}

	/**
	 * A library with no entries but a prototype index writes one batch holding only the index;
	 * with neither, nothing is written.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void anEmptyLibraryWritesItsPrototypeIndexAloneOrNothing() throws IOException {
		AudioLibrary library = new AudioLibrary(tempDir.toFile(), 44100);

		try {
			CapturingStreams none = new CapturingStreams();
			AudioLibraryPersistence.saveLibrary(library, none);
			Assert.assertEquals(0, none.batches().size());

			library.setPrototypeIndex(prototypeIndex("p"));
			CapturingStreams indexOnly = new CapturingStreams();
			AudioLibraryPersistence.saveLibrary(library, indexOnly);

			List<Audio.AudioLibraryData> batches = indexOnly.batches();
			Assert.assertEquals(1, batches.size());
			Assert.assertEquals(0, batches.get(0).getInfoCount());
			Assert.assertTrue(batches.get(0).hasPrototypeIndex());
		} finally {
			library.stop();
		}
	}

	/**
	 * Generated source models are written one batch file per model when each exceeds the batch
	 * size, and every model reloads from those files.
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void generatedModelsAreWrittenOneBatchFilePerModel() throws IOException {
		AudioLibraryPersistence.batchSize = 0;
		String prefix = tempDir.resolve("models").toString();

		GeneratedSourceLibrary saved = new GeneratedSourceLibrary(new LibraryDestination(prefix, true));
		saved.add("synth:A", model());
		saved.add("synth:B", model());
		saved.save();

		for (int i = 0; i < 2; i++) {
			File batch = new File(prefix + "_" + i + ".bin");
			Assert.assertTrue("Batch file " + batch + " must have been written", batch.exists());
			Assert.assertEquals(1, Audio.AudioLibraryData.parseFrom(Files.readAllBytes(batch.toPath()))
					.getModelsCount());
		}
		Assert.assertFalse(new File(prefix + "_2.bin").exists());

		GeneratedSourceLibrary reloaded = new GeneratedSourceLibrary(new LibraryDestination(prefix, true));
		reloaded.load();
		Assert.assertNotNull(reloaded.getModel("synth:A"));
		Assert.assertNotNull(reloaded.getModel("synth:B"));
	}

	/**
	 * Saving generated models logs the number of models each batch held.
	 *
	 * <p>The batch loop in {@link GeneratedSourceLibrary#save()} was copied from
	 * {@link AudioLibraryPersistence#saveRecordings} and kept its log line, which counted the
	 * batch's recordings. A model batch holds no recordings, so every write was reported as
	 * {@code "Wrote 0 recordings"} whatever it held.</p>
	 *
	 * @throws IOException if writing fails
	 */
	@Test(timeout = 30000)
	public void savingGeneratedModelsLogsHowManyModelsWereWritten() throws IOException {
		String prefix = tempDir.resolve("logged").toString();
		GeneratedSourceLibrary library = new GeneratedSourceLibrary(new LibraryDestination(prefix, true));
		library.add("synth:A", model());
		library.add("synth:B", model());

		List<String> lines = logged(library::save);

		Assert.assertTrue("Expected a log line reporting 2 models, got " + lines,
				lines.stream().anyMatch(l -> l.contains("Wrote 2 models (")));
		Assert.assertFalse("A model batch must not be reported as recordings: " + lines,
				lines.stream().anyMatch(l -> l.contains("recordings (")));
	}
}
