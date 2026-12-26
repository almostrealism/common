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

package org.almostrealism.studio.discovery.test;

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.studio.discovery.PrototypeDiscovery;
import org.almostrealism.studio.persistence.AudioLibraryPersistence;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.studio.persistence.LibraryDestination;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

/**
 * Tests for the console-application surface of {@link PrototypeDiscovery}: the
 * {@link PrototypeDiscovery#run()} pipeline that loads a pre-computed protobuf
 * library and logs discovered prototypes, and the {@link PrototypeDiscovery#main(String[])}
 * CLI entry point.
 *
 * <p>These tests persist a small library to protobuf with {@link AudioLibraryPersistence}
 * and then drive {@code run()} the way the CLI does. Because {@code run()} and {@code main()}
 * report their results only through the console, each test attaches a listener to
 * {@link Console#root()} and asserts on the captured output.</p>
 */
public class PrototypeDiscoveryRunTest extends TestSuiteBase {

	/** Audio sample rate used for all persisted libraries in these tests. */
	private static final int SAMPLE_RATE = 44100;

	/** Temporary directory holding the persisted protobuf batch files. */
	private File tempDir;

	/** Lines captured from {@link Console#root()} during a test. */
	private final List<String> captured = new ArrayList<>();

	/** The listener registered on the root console; removed on teardown. */
	private Consumer<String> listener;

	/**
	 * Creates a temporary directory and begins capturing root-console output.
	 *
	 * @throws IOException if the temporary directory cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("proto-discovery-run-test").toFile();
		listener = line -> {
			synchronized (captured) {
				captured.add(line);
			}
		};
		Console.root().addListener(listener);
	}

	/**
	 * Removes the console listener and deletes the temporary directory tree.
	 */
	@After
	public void tearDown() {
		if (listener != null) {
			Console.root().removeListener(listener);
		}
		if (tempDir != null) {
			deleteRecursively(tempDir);
		}
	}

	/**
	 * Verifies that {@code run()} over a persisted two-cluster library loads every
	 * featured sample, builds a similarity graph with edges, detects communities, and
	 * logs the discovered prototypes.
	 */
	@Test(timeout = 90000)
	public void runLogsDiscoveredPrototypes() throws Exception {
		String prefix = persistTwoClusterLibrary();

		new PrototypeDiscovery(prefix, null, 5, false).run();

		String output = output();
		Assert.assertTrue("run() should announce the pipeline",
				output.contains("=== Prototype Discovery ==="));
		Assert.assertTrue("run() should report the five featured samples loaded",
				output.contains("Loaded 5 samples with pre-computed features"));
		Assert.assertTrue("run() should print the prototypes banner",
				output.contains("DISCOVERED PROTOTYPES"));
		Assert.assertTrue("run() should print at least one cluster",
				output.contains("Cluster 1"));
		Assert.assertTrue("run() should finish cleanly", output.contains("Done."));
	}

	/**
	 * Verifies that when no samples directory is given, {@code run()} tells the user that
	 * prototypes will be shown as identifiers rather than file paths.
	 */
	@Test(timeout = 90000)
	public void runWithoutSamplesDirReportsIdentifierOnlyMode() throws Exception {
		String prefix = persistTwoClusterLibrary();

		new PrototypeDiscovery(prefix, null, 5, false).run();

		Assert.assertTrue("run() should note that no samples directory was specified",
				output().contains("No --samples directory specified"));
	}

	/**
	 * Verifies that a non-existent samples directory is reported as a warning and does
	 * not abort the pipeline, which still loads the pre-computed library and finishes.
	 */
	@Test(timeout = 90000)
	public void runWarnsWhenSamplesDirectoryMissing() throws Exception {
		String prefix = persistTwoClusterLibrary();
		File missing = new File(tempDir, "does-not-exist");

		new PrototypeDiscovery(prefix, missing.getAbsolutePath(), 5, false).run();

		String output = output();
		Assert.assertTrue("run() should warn that the samples directory is missing",
				output.contains("Samples directory does not exist: " + missing.getAbsolutePath()));
		Assert.assertTrue("run() should still complete the pipeline",
				output.contains("Done."));
	}

	/**
	 * Verifies that a library whose samples carry feature data but no pre-computed
	 * similarities drives the on-the-fly similarity computation path, so edges appear
	 * only after computation.
	 */
	@Test(timeout = 90000)
	public void runComputesMissingSimilarities() throws Exception {
		AudioLibrary library = new AudioLibrary(tempDir, SAMPLE_RATE);
		try {
			for (int i = 0; i < 4; i++) {
				library.include(withoutSimilarities("node-" + i));
			}
			String prefix = new File(tempDir, "nosim").getAbsolutePath();
			AudioLibraryPersistence.saveLibrary(library, prefix);

			new PrototypeDiscovery(prefix, null, 5, false).run();
		} finally {
			library.stop();
		}

		String output = output();
		Assert.assertTrue("run() should report no pre-computed edges",
				output.contains("No similarity edges found"));
		Assert.assertTrue("run() should compute similarities on the fly",
				output.contains("Computing similarities for 4 samples"));
	}

	/**
	 * Verifies that a persisted library whose records all lack feature data makes
	 * {@code run()} load them, filter every one out, warn, and stop before building a graph.
	 *
	 * <p>The records are written directly as a protobuf batch, because
	 * {@link AudioLibraryPersistence#saveLibrary(AudioLibrary, String)} omits incomplete
	 * details and would leave nothing on disk, which only exercises the empty-library path.</p>
	 */
	@Test(timeout = 90000)
	public void runWarnsWhenNoFeaturedSamples() throws Exception {
		String prefix = new File(tempDir, "nofeatures").getAbsolutePath();
		Audio.AudioLibraryData.Builder data = Audio.AudioLibraryData.newBuilder();
		for (String id : List.of("empty-1", "empty-2")) {
			data.putInfo(id, ProtobufWaveDetailsStore.encode(withoutFeatures(id), null));
		}
		new LibraryDestination(prefix).save(data.build());

		List<Audio.AudioLibraryData> persisted = new LibraryDestination(prefix).load();
		Assert.assertEquals("one batch file should be persisted", 1, persisted.size());
		Assert.assertEquals("both records should be persisted",
				2, persisted.get(0).getInfoCount());
		for (Audio.WaveDetailData record : persisted.get(0).getInfoMap().values()) {
			Assert.assertNull("persisted records should decode without feature data",
					ProtobufWaveDetailsStore.decode(record, true).getFeatureData());
		}

		new PrototypeDiscovery(prefix, null, 5, false).run();

		String output = output();
		Assert.assertTrue("run() should report that no featured samples were loaded",
				output.contains("Loaded 0 samples with pre-computed features"));
		Assert.assertTrue("run() should warn that no featured samples were found",
				output.contains("No samples with features found"));
		Assert.assertFalse("run() should not reach the prototypes banner",
				output.contains("DISCOVERED PROTOTYPES"));
	}

	/**
	 * Verifies that when an existing samples directory is supplied, {@code run()}
	 * initializes a library from it, loads the pre-computed data into that library, and
	 * still discovers prototypes. With no real audio files present the identifiers cannot
	 * be resolved to paths, so prototypes are shown by identifier.
	 */
	@Test(timeout = 90000)
	public void runWithExistingSamplesDirectoryLoadsThroughLibrary() throws Exception {
		String prefix = persistTwoClusterLibrary();
		File samplesDir = new File(tempDir, "samples");
		Assert.assertTrue("samples directory should be created", samplesDir.mkdirs());

		new PrototypeDiscovery(prefix, samplesDir.getAbsolutePath(), 5, false).run();

		String output = output();
		Assert.assertTrue("run() should initialize the library from the samples directory",
				output.contains("Initializing library from samples directory"));
		Assert.assertTrue("run() should load the featured samples through the library",
				output.contains("Loaded 5 samples with pre-computed features"));
		Assert.assertTrue("run() should print the prototypes banner",
				output.contains("DISCOVERED PROTOTYPES"));
	}

	/**
	 * Verifies that when {@code reveal} is requested but no samples directory is available
	 * to resolve identifiers to paths, {@code run()} warns that it cannot reveal each
	 * prototype rather than attempting to open a file manager.
	 */
	@Test(timeout = 90000)
	public void runWithRevealButNoPathsWarnsCannotReveal() throws Exception {
		String prefix = persistTwoClusterLibrary();

		new PrototypeDiscovery(prefix, null, 5, true).run();

		String output = output();
		Assert.assertTrue("run() should warn that it cannot reveal without a file path",
				output.contains("Cannot reveal: no file path for identifier"));
	}

	/**
	 * Verifies that {@code main --help} prints the usage text and does not require any
	 * data files.
	 */
	@Test(timeout = 30000)
	public void mainHelpPrintsUsage() throws Exception {
		PrototypeDiscovery.main(new String[] {"--help"});

		String output = output();
		Assert.assertTrue("help should print the usage line",
				output.contains("Usage: PrototypeDiscovery [options]"));
		Assert.assertTrue("help should document the --clusters option",
				output.contains("--clusters"));
		Assert.assertTrue("help should document the --data option",
				output.contains("--data"));
	}

	/**
	 * Verifies that {@code main} runs the full pipeline when pointed at a persisted
	 * protobuf library via {@code --data}, honoring the {@code --clusters} limit.
	 */
	@Test(timeout = 90000)
	public void mainRunsPipelineFromDataPrefix() throws Exception {
		String prefix = persistTwoClusterLibrary();

		PrototypeDiscovery.main(new String[] {"--data", prefix, "--clusters", "2"});

		String output = output();
		Assert.assertTrue("main should load the persisted samples",
				output.contains("Loaded 5 samples with pre-computed features"));
		Assert.assertTrue("main should honor the requested cluster count",
				output.contains("Max clusters: 2"));
		Assert.assertTrue("main should print the prototypes banner",
				output.contains("DISCOVERED PROTOTYPES"));
	}

	// ── Helpers ─────────────────────────────────────────────────────────

	/** Returns all captured console lines joined into one string. */
	private String output() {
		synchronized (captured) {
			return String.join("\n", captured);
		}
	}

	/**
	 * Persists a two-cluster library (cluster A of three samples, cluster B of two) with
	 * the same similarity structure the API test uses, and returns the data prefix.
	 *
	 * @return the path prefix the persisted protobuf batch files were written under
	 */
	private String persistTwoClusterLibrary() {
		AudioLibrary library = new AudioLibrary(tempDir, SAMPLE_RATE);
		try {
			WaveDetails a1 = createDetails("a1");
			WaveDetails a2 = createDetails("a2");
			WaveDetails a3 = createDetails("a3");
			setSimilarity(a1, a2, 0.9);
			setSimilarity(a1, a3, 0.85);
			setSimilarity(a2, a3, 0.88);

			WaveDetails b1 = createDetails("b1");
			WaveDetails b2 = createDetails("b2");
			setSimilarity(b1, b2, 0.92);

			setSimilarity(a1, b1, 0.1);
			setSimilarity(a1, b2, 0.12);
			setSimilarity(a2, b1, 0.11);
			setSimilarity(a2, b2, 0.09);
			setSimilarity(a3, b1, 0.08);
			setSimilarity(a3, b2, 0.13);

			for (WaveDetails d : List.of(a1, a2, a3, b1, b2)) {
				library.include(d);
			}

			String prefix = new File(tempDir, "library").getAbsolutePath();
			AudioLibraryPersistence.saveLibrary(library, prefix);
			return prefix;
		} finally {
			library.stop();
		}
	}

	/**
	 * Creates wave details with feature data and an empty similarity map.
	 *
	 * @param identifier the content identifier
	 * @return the wave details
	 */
	private WaveDetails createDetails(String identifier) {
		WaveDetails details = new WaveDetails(identifier, SAMPLE_RATE);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureData(new PackedCollection(1));
		details.setSimilarities(new HashMap<>());
		return details;
	}

	/**
	 * Creates wave details with feature data but a deliberately empty similarity map, so
	 * the loaded graph has no edges until they are computed.
	 *
	 * @param identifier the content identifier
	 * @return the wave details
	 */
	private WaveDetails withoutSimilarities(String identifier) {
		WaveDetails details = new WaveDetails(identifier, SAMPLE_RATE);
		double base = Math.abs(identifier.hashCode()) % 7;
		PackedCollection features = PackedCollection.of(
				base, base + 1.0, base + 2.0, base + 3.0).reshape(2, 2);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureData(features);
		details.setSimilarities(new HashMap<>());
		return details;
	}

	/**
	 * Creates wave details with no feature data, so {@code run()} filters it out.
	 *
	 * @param identifier the content identifier
	 * @return the wave details
	 */
	private WaveDetails withoutFeatures(String identifier) {
		WaveDetails details = new WaveDetails(identifier, SAMPLE_RATE);
		details.setFreqData(new PackedCollection(1));
		details.setSimilarities(new HashMap<>());
		return details;
	}

	/**
	 * Sets the mutual similarity between two wave details.
	 *
	 * @param a     the first wave details
	 * @param b     the second wave details
	 * @param value the similarity value to set in both directions
	 */
	private void setSimilarity(WaveDetails a, WaveDetails b, double value) {
		a.getSimilarities().put(b.getIdentifier(), value);
		b.getSimilarities().put(a.getIdentifier(), value);
	}

	/**
	 * Recursively deletes a directory tree.
	 *
	 * @param file the file or directory to delete
	 */
	private void deleteRecursively(File file) {
		File[] children = file.listFiles();
		if (children != null) {
			for (File child : children) {
				deleteRecursively(child);
			}
		}
		file.delete();
	}
}
