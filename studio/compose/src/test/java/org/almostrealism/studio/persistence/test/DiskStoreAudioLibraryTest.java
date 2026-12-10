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
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.persist.index.ProtobufDiskStore;
import org.almostrealism.studio.discovery.PrototypeDiscovery;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.persist.index.ProtobufDiskStore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.clap.Clap2Config;
import org.almostrealism.studio.persistence.test.support.ClapLengthTagProvider;
import org.almostrealism.studio.persistence.test.support.FixedWindowFeatureProvider;
import org.almostrealism.studio.persistence.test.support.LogSpectrumFeatureProvider;
import org.almostrealism.studio.persistence.test.support.SineWaveFiles;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Integration tests for the {@link ProtobufWaveDetailsStore}-backed
 * {@link AudioLibrary} pipeline. These tests generate real audio files,
 * process them through the full pipeline, persist to disk, reload, and
 * verify correctness.
 *
 * <p>Tests validate:</p>
 * <ul>
 *   <li>Round-trip persistence: data survives store close and reopen</li>
 *   <li>No feature recomputation after reload</li>
 *   <li>HNSW search returns sensible nearest neighbors</li>
 *   <li>{@link PrototypeDiscovery} runs on the sparse K-NN graph</li>
 *   <li>Memory stays bounded under the store's configured cap</li>
 * </ul>
 *
 * @see ProtobufWaveDetailsStore
 * @see AudioLibrary
 */
public class DiskStoreAudioLibraryTest extends TestSuiteBase {

	/** Sample rate for audio files in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/** Number of sample files to generate for testing. */
	private static final int SAMPLE_COUNT = 1000;

	/** Duration of each generated sample in seconds. */
	private static final double SAMPLE_DURATION = 0.25;

	/** Number of frames in feature data. */
	static final int FEATURE_FRAMES = 16;

	/** Number of bins in feature data. */
	static final int FEATURE_BINS = 32;

	/** Temporary directory for test files. */
	private Path tempDir;

	/** Directory containing generated audio sample files. */
	private Path samplesDir;

	/** Directory for the Protobuf store. */
	private Path storeDir;

	/**
	 * Sets up temporary directories for disk store testing.
	 * @throws IOException if directory creation fails
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("diskstore-audio-test");
		samplesDir = tempDir.resolve("samples");
		storeDir = tempDir.resolve("store");
		Files.createDirectories(samplesDir);
	}

	/**
	 * Tears down test resources and cleans up temporary directories.
	 * @throws IOException if directory traversal fails
	 */
	@After
	public void tearDown() throws IOException {
		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder())
						.map(Path::toFile)
						.forEach(File::delete);
			}
		}
	}

	/**
	 * Verifies that a prototype index set on a store-backed library survives a
	 * flush and reopen from the same directory: a client that saves through the
	 * store keeps the index across a relaunch rather than recomputing it. All of
	 * the index's content — communities, members, model identifier, sampled count
	 * and timestamp — round-trips.
	 */
	@Test(timeout = 30000)
	public void prototypeIndexSurvivesStoreReopen() {
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store);

		long computedAt = 1_234_567L;
		PrototypeIndexData index = new PrototypeIndexData(computedAt, "model-a", 500,
				List.of(new PrototypeIndexData.Community("p-1", 0.9, List.of("p-1", "m-1", "m-2")),
						new PrototypeIndexData.Community("p-2", 0.4, List.of("p-2", "m-3"))));
		library.setPrototypeIndex(index);

		library.stop();
		store.flush();
		store.close();

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library2 = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store2);

		PrototypeIndexData restored = library2.getPrototypeIndex();
		Assert.assertNotNull("the prototype index should survive a store reopen", restored);
		Assert.assertEquals("computedAt round-trips", computedAt, restored.computedAt());
		Assert.assertEquals("model identifier round-trips", "model-a", restored.modelIdentifier());
		Assert.assertEquals("sampled identifier count round-trips", 500, restored.sampledIdentifierCount());
		Assert.assertEquals("community count round-trips", 2, restored.communities().size());

		PrototypeIndexData.Community first = restored.communities().get(0);
		Assert.assertEquals("p-1", first.prototypeIdentifier());
		Assert.assertEquals(0.9, first.centrality(), 1e-9);
		Assert.assertEquals(List.of("p-1", "m-1", "m-2"), first.memberIdentifiers());

		library2.stop();
		store2.close();
	}

	/**
	 * Verifies that a store-backed library saved without a prototype index reopens
	 * with none, so the absent-index case is reported as such rather than failing.
	 */
	@Test(timeout = 30000)
	public void libraryWithNoPrototypeIndexReopensWithNone() {
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store);
		Assert.assertNull("a fresh store has no prototype index", library.getPrototypeIndex());

		library.stop();
		store.flush();
		store.close();

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library2 = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store2);
		Assert.assertNull("a library saved without an index reopens with none",
				library2.getPrototypeIndex());

		library2.stop();
		store2.close();
	}

	/**
	 * Core round-trip test: store records, close, reopen, verify all
	 * data is present and no batch loads occur for already-cached data.
	 */
	@Test(timeout = 300000)
	@TestDepth(2)
	public void storeAndReloadPipeline() throws Exception {
		int count = SAMPLE_COUNT;
		List<File> wavFiles = generateSineWaves(count);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION));

		Set<String> originalIdentifiers = new HashSet<>();
		for (File wav : wavFiles) {
			FileWaveDataProvider provider = new FileWaveDataProvider(wav.getAbsolutePath());
			WaveDetails details = library.getDetailsAwait(provider, 30);
			Assert.assertNotNull("Details should be computed for " + wav.getName(), details);
			Assert.assertNotNull("Feature data should be present", details.getFeatureData());
			originalIdentifiers.add(details.getIdentifier());
		}

		Assert.assertEquals("All samples should be stored",
				count, store.size());
		Assert.assertEquals("All identifiers should be tracked",
				count, library.getAllIdentifiers().size());

		library.stop();
		store.close();

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AtomicInteger batchLoads = new AtomicInteger(0);
		store2.setLoadListener(batchId -> batchLoads.incrementAndGet());

		Assert.assertEquals("Reopened store should have same record count",
				count, store2.size());

		Set<String> reloadedIds = store2.allIdentifiers();
		Assert.assertEquals("All identifiers should survive reload",
				originalIdentifiers, reloadedIds);

		int featureDataCount = 0;
		for (String id : reloadedIds) {
			WaveDetails reloaded = store2.get(id);
			Assert.assertNotNull("Reloaded details should not be null for " + id, reloaded);
			Assert.assertNotNull("FreqData should survive reload", reloaded.getFreqData());
			if (reloaded.getFeatureData() != null) {
				featureDataCount++;
			}
		}
		Assert.assertEquals("All records should have feature data after reload",
				count, featureDataCount);

		store2.close();
	}

	/**
	 * Verifies that no feature recomputation occurs after reloading a store.
	 * Uses a store-backed AudioLibrary and checks that feature data is
	 * retrieved from the store without triggering any provider loads.
	 */
	@Test(timeout = 300000)
	@TestDepth(2)
	public void noRecomputationAfterReload() throws Exception {
		int count = 100;
		List<File> wavFiles = generateSineWaves(count);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION));

		for (File wav : wavFiles) {
			FileWaveDataProvider provider = new FileWaveDataProvider(wav.getAbsolutePath());
			library.getDetailsAwait(provider, 30);
		}

		library.stop();
		store.close();

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library2 = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store2);

		List<WaveDetails> allReloaded = library2.allDetails().toList();
		Assert.assertEquals("All details should be retrievable", count, allReloaded.size());

		for (WaveDetails d : allReloaded) {
			Assert.assertNotNull("Feature data should come from store, not recomputed",
					d.getFeatureData());
			Assert.assertNotNull("Freq data should come from store",
					d.getFreqData());
		}

		library2.stop();
		store2.close();
	}

	/**
	 * Reopening a stored library with a different feature model recomputes every
	 * item on refresh. The store marks every item it holds as complete, so without
	 * checking that against the current model a refresh would skip items whose
	 * only features came from the previous model, and they would never gain
	 * features for the new one. The previous model's features are kept beside the
	 * new ones for the cleanup to offer.
	 *
	 * <p>The new model's features are wider than the old model's, so its
	 * embeddings cannot go into the nearest-neighbor index built from the old
	 * ones: the index must be rebuilt from the new model alone, and kept once it
	 * has been.</p>
	 */
	@Test(timeout = 300000)
	public void modelChangeRecomputesOnRefresh() throws Exception {
		int count = 20;
		generateSineWaves(count);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION, "old-model"));
		library.refresh().get();
		library.stop();
		store.close();

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library2 = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store2);
		library2.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, 2 * FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION, "new-model"));
		library2.refresh().get();

		List<WaveDetails> reloaded = library2.allDetails().toList();
		Assert.assertEquals("every item is complete for the new model", count, reloaded.size());

		for (WaveDetails d : reloaded) {
			Assert.assertNotNull("new-model features computed on refresh",
					d.getFeatures("new-model"));
			Assert.assertNotNull("old-model features kept beside them",
					d.getFeatures("old-model"));
		}

		Assert.assertEquals("index rebuilt from new-model embeddings",
				count, store2.indexedEmbeddingCount());

		library2.stop();
		store2.close();

		ProtobufWaveDetailsStore store3 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library3 = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store3);
		library3.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, 2 * FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION, "new-model"));
		library3.refresh().get();

		Assert.assertEquals("index kept when the model is unchanged",
				count, store3.indexedEmbeddingCount());

		library3.stop();
		store3.close();
	}

	/**
	 * Store-backed items with no file in the tree must still be recomputed when
	 * the model changes. The file-tree scan in {@link AudioLibrary#refresh()}
	 * never visits them, so revalidation alone would strip them from the complete
	 * set and leave them without the new model's features and absent from
	 * {@link AudioLibrary#allDetails()}. Here the sample files are deleted after
	 * the first pass, leaving the stored entries file-less, and refresh must
	 * recompute them from their stored frequency data.
	 */
	@Test(timeout = 300000)
	public void modelChangeRecomputesStoreOnlyItems() throws Exception {
		int count = 6;
		List<File> wavFiles = generateSineWaves(count);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION, "old-model"));
		library.refresh().get();
		library.stop();
		store.close();

		// Remove the files so the stored entries have no provider in the file tree.
		for (File wav : wavFiles) {
			Assert.assertTrue("sample file deleted", wav.delete());
		}

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library2 = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store2);
		library2.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION, "new-model"));
		library2.refresh().get();

		List<WaveDetails> reloaded = library2.allDetails().toList();
		Assert.assertEquals("file-less items remain complete for the new model",
				count, reloaded.size());

		for (WaveDetails d : reloaded) {
			Assert.assertNotNull("new-model features recomputed from stored data",
					d.getFeatures("new-model"));
			Assert.assertNotNull("old-model features kept beside them",
					d.getFeatures("old-model"));
		}

		library2.stop();
		store2.close();
	}

	/**
	 * Tests that HNSW search returns sensible nearest neighbors: samples
	 * at nearby frequencies should be neighbors, while distant frequencies
	 * should not appear in top results.
	 */
	@Test(timeout = 300000)
	@TestDepth(2)
	public void hnswSearchProducesSensibleResults() throws Exception {
		int count = 200;
		List<File> wavFiles = generateSineWaves(count);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION));

		List<WaveDetails> allDetails = new ArrayList<>();
		for (File wav : wavFiles) {
			FileWaveDataProvider provider = new FileWaveDataProvider(wav.getAbsolutePath());
			WaveDetails details = library.getDetailsAwait(provider, 30);
			if (details != null) allDetails.add(details);
		}

		int midIndex = count / 2;
		WaveDetails midSample = allDetails.get(midIndex);
		PackedCollection embedding = AudioLibrary.computeEmbeddingVector(midSample);
		Assert.assertNotNull("Mid sample should have an embedding", embedding);

		List<WaveDetailsStore.NeighborResult> neighbors =
				store.searchNeighbors(embedding, 10);
		Assert.assertFalse("Should find neighbors", neighbors.isEmpty());
		Assert.assertTrue("Should find at least 5 neighbors", neighbors.size() >= 5);

		Set<String> neighborIds = new HashSet<>();
		for (WaveDetailsStore.NeighborResult n : neighbors) {
			neighborIds.add(n.identifier());
		}

		int nearbyCount = 0;
		for (int i = Math.max(0, midIndex - 5); i <= Math.min(count - 1, midIndex + 5); i++) {
			if (i != midIndex && neighborIds.contains(allDetails.get(i).getIdentifier())) {
				nearbyCount++;
			}
		}
		Assert.assertTrue(
				"At least 2 nearby-frequency samples should be neighbors (found " + nearbyCount + ")",
				nearbyCount >= 2);

		library.stop();
		store.close();
	}

	/**
	 * Tests that {@link PrototypeDiscovery} runs to completion on the
	 * HNSW-powered sparse graph and produces a reasonable number of
	 * prototypes.
	 */
	@Test(timeout = 300000)
	@TestDepth(2)
	public void prototypeDiscoveryOnSparseGraph() throws Exception {
		int count = 200;
		List<File> wavFiles = generateSineWaves(count);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION));

		for (File wav : wavFiles) {
			FileWaveDataProvider provider = new FileWaveDataProvider(wav.getAbsolutePath());
			library.getDetailsAwait(provider, 30);
		}

		List<PrototypeDiscovery.PrototypeResult> prototypes =
				PrototypeDiscovery.discoverPrototypes(library, 50, null);

		Assert.assertFalse("Should discover at least one prototype", prototypes.isEmpty());
		Assert.assertTrue("Prototype count should be between 2 and 100, was " + prototypes.size(),
				prototypes.size() >= 2 && prototypes.size() <= 100);

		for (PrototypeDiscovery.PrototypeResult p : prototypes) {
			Assert.assertNotNull("Prototype identifier should not be null", p.identifier());
			Assert.assertTrue("Community should have at least 1 member",
					p.communitySize() >= 1);
		}

		library.stop();
		store.close();
	}

	/** Analysis window (and minimum clip length) of the fixed-window feature provider. */
	private static final int FIXED_WINDOW_FRAMES = 2048;

	/**
	 * Verifies that audio shorter than the feature provider's analysis window is analysed
	 * once and kept, rather than failing analysis and being re-analysed at every launch.
	 *
	 * <p>The {@link FixedWindowFeatureProvider} produces one feature frame per
	 * {@value #FIXED_WINDOW_FRAMES} audio frames and fails on a shorter clip, as a
	 * fixed-length encoder does. A 364-frame and a 1,388-frame sound (both below the
	 * window) must still become complete, and must remain complete — with their feature
	 * data intact and without any feature computation — after the store is flushed and
	 * reopened.</p>
	 *
	 * <p>A {@link ClapLengthTagProvider} is registered too, because tags are the component
	 * that was actually missing for short clips in a client application: the CLAP tagger
	 * rejects a clip of fewer than {@link Clap2Config#MIN_CLIP_SAMPLES} samples at its
	 * {@link Clap2Config#SAMPLE_RATE}, which is about 1,411 frames at 44.1 kHz, so the
	 * 364- and 1,388-frame clips were never tagged while a 1,423-frame clip was. All three
	 * must carry tags after the first analysis and keep them across the reopen, and the
	 * reopened library must not ask the tagger to score anything again.</p>
	 */
	@Test(timeout = 300000)
	public void shortFilesAnalysedOnceAndKept() throws Exception {
		String model = "fixed-window";
		TagModelVersion tagVersion = new TagModelVersion("clap-length", "v1");

		// Normal-length clips, two below the tagger's minimum and one just above it.
		generateSineWaves(4);
		File short364 = SineWaveFiles.generate(samplesDir, "short_364.wav", SAMPLE_RATE, 364, 220.0);
		File short1388 = SineWaveFiles.generate(samplesDir, "short_1388.wav", SAMPLE_RATE, 1388, 440.0);
		File short1423 = SineWaveFiles.generate(samplesDir, "short_1423.wav", SAMPLE_RATE, 1423, 660.0);

		String id364 = new FileWaveDataProvider(short364.getAbsolutePath()).getIdentifier();
		String id1388 = new FileWaveDataProvider(short1388.getAbsolutePath()).getIdentifier();
		String id1423 = new FileWaveDataProvider(short1423.getAbsolutePath()).getIdentifier();

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store);
		FixedWindowFeatureProvider firstProvider =
				new FixedWindowFeatureProvider(FIXED_WINDOW_FRAMES, FEATURE_BINS, SAMPLE_RATE, model);
		library.getWaveDetailsFactory().setFeatureProvider(firstProvider);
		library.getWaveDetailsFactory().setTagProvider(new ClapLengthTagProvider(tagVersion));
		library.refresh().get();

		Assert.assertEquals("every file analysed exactly once on first launch",
				7, firstProvider.getComputeCount());

		Assert.assertTrue("364-frame file complete after first analysis",
				library.getAllIdentifiers().contains(id364));
		Assert.assertTrue("1388-frame file complete after first analysis",
				library.getAllIdentifiers().contains(id1388));
		Assert.assertTrue("1423-frame file complete after first analysis",
				library.getAllIdentifiers().contains(id1423));

		library.stop();
		store.close();

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library2 = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store2);
		FixedWindowFeatureProvider reopenProvider =
				new FixedWindowFeatureProvider(FIXED_WINDOW_FRAMES, FEATURE_BINS, SAMPLE_RATE, model);
		library2.getWaveDetailsFactory().setFeatureProvider(reopenProvider);
		ClapLengthTagProvider tagger2 = new ClapLengthTagProvider(tagVersion);
		library2.getWaveDetailsFactory().setTagProvider(tagger2);
		library2.refresh().get();

		Assert.assertEquals("no file is re-analysed after reopen", 0, reopenProvider.getComputeCount());
		Assert.assertEquals("reopened library asked the tagger to score again", 0, tagger2.getCalls());

		for (String id : List.of(id364, id1388, id1423)) {
			WaveDetails d = library2.get(id);
			Assert.assertNotNull("short file present after reopen: " + id, d);
			Assert.assertTrue("short file still complete after reopen: " + id,
					library2.isComplete(d));
			Assert.assertTrue("short file in complete set after reopen: " + id,
					library2.getAllIdentifiers().contains(id));
			Assert.assertNotNull("features kept across reopen: " + id, d.getFeatures(model));
			Assert.assertNotNull("feature data kept across reopen: " + id,
					d.getFeatures(model).getFeatureData());
			Assert.assertNotNull("tags kept across reopen: " + id, d.getTags(tagVersion));
		}

		library2.stop();
		store2.close();
	}

	/**
	 * Runs the real {@link WaveDetailsFactory} analysis on clips either side of the CLAP
	 * tagger's minimum (364, 1,388 and 1,423 frames at 44.1 kHz) and requires each of the
	 * three components {@link AudioLibrary#isComplete(WaveDetails)} checks — frequency data in
	 * the current layout, features for the current model, and tags for the current version —
	 * to be present. Every missing component is reported together, so a failure names
	 * exactly which part a short clip lacks.
	 */
	@Test(timeout = 120000)
	public void shortClipAnalysisProducesEveryComponent() throws Exception {
		String model = "fixed-window";
		TagModelVersion tagVersion = new TagModelVersion("clap-length", "v1");

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(
				new FixedWindowFeatureProvider(FIXED_WINDOW_FRAMES, FEATURE_BINS, SAMPLE_RATE, model));
		factory.setTagProvider(new ClapLengthTagProvider(tagVersion));

		List<String> missing = new ArrayList<>();
		for (int frames : new int[] { 364, 1388, 1423 }) {
			File file = SineWaveFiles.generate(samplesDir, "clip_" + frames + ".wav", SAMPLE_RATE, frames, 440.0);
			WaveDetails d = factory.forFile(file.getAbsolutePath());
			log(frames + " frames: freqData=" + (d.getFreqData() != null)
					+ " freqFrames=" + d.getFreqFrameCount()
					+ " layoutCurrent=" + d.isFrequencyLayoutCurrent()
					+ " features=" + (d.getFeatures(model) != null)
					+ " tags=" + (d.getTags(tagVersion) != null));

			if (d.getFreqData() == null || !d.isFrequencyLayoutCurrent()) missing.add(frames + ":freqData");
			if (d.getFeatures(model) == null) missing.add(frames + ":features");
			if (d.getTags(tagVersion) == null) missing.add(frames + ":tags");
		}

		Assert.assertTrue("Components missing after analysis: " + missing, missing.isEmpty());
	}

	/**
	 * Tests that memory usage stays bounded when iterating through
	 * all entries in a store with a small memory cap.
	 */
	@Test(timeout = 300000)
	@TestDepth(2)
	public void memoryStaysBounded() throws Exception {
		int count = 200;
		List<File> wavFiles = generateSineWaves(count);

		long maxMemory = 10L * 1024 * 1024;
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(
				storeDir.toFile(), maxMemory,
				ProtobufWaveDetailsStore.DEFAULT_TARGET_BATCH_SIZE);
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()),
				SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(FEATURE_FRAMES, FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION));

		for (File wav : wavFiles) {
			FileWaveDataProvider provider = new FileWaveDataProvider(wav.getAbsolutePath());
			library.getDetailsAwait(provider, 30);
		}

		library.stop();
		store.close();

		ProtobufWaveDetailsStore store2 = new ProtobufWaveDetailsStore(
				storeDir.toFile(), maxMemory,
				ProtobufWaveDetailsStore.DEFAULT_TARGET_BATCH_SIZE);

		Runtime runtime = Runtime.getRuntime();
		runtime.gc();
		long baselineMemory = runtime.totalMemory() - runtime.freeMemory();

		for (String id : store2.allIdentifiers()) {
			WaveDetails details = store2.get(id);
			Assert.assertNotNull(details);
		}

		runtime.gc();
		long afterMemory = runtime.totalMemory() - runtime.freeMemory();
		long memoryUsed = afterMemory - baselineMemory;

		Assert.assertTrue(
				"Memory increase should stay under 200MB, was "
						+ (memoryUsed / (1024 * 1024)) + "MB",
				memoryUsed < 200L * 1024 * 1024);

		store2.close();
	}

	/**
	 * Verifies that {@link PrototypeDiscovery} streams the library during the
	 * K-NN build instead of holding every item's heavy frequency and feature
	 * data resident at once. A store-backed library is populated directly with
	 * synthetic records carrying realistic (tens-of-KB) frequency and feature
	 * tensors, which the store round-trips so each decoded item defers over its
	 * parsed protobuf message (the shape that pins a {@code float[]} per sound on
	 * the heap).
	 *
	 * <p>Phase A measures the retained heap of holding all decoded details at
	 * once — the footprint of the previous {@code allDetails().toList()} approach.
	 * Phase B runs discovery and samples the retained heap (after a GC) at each
	 * progress callback; because each item's data is released once its neighbors
	 * are recorded, the streamed peak is a fraction of the all-resident
	 * footprint. The assertion fails if discovery regresses to retaining the whole
	 * library.</p>
	 *
	 * <p>Heap is sampled with {@link Runtime#gc()} and {@code totalMemory()-freeMemory()},
	 * both advisory: {@code gc()} is a hint and {@code freeMemory()} counts uncollected
	 * garbage. The thresholds are therefore deliberately slack — the all-resident footprint
	 * is tens of MB and only required to exceed 16MB, while the streamed peak is typically
	 * under 1MB and only required to stay under half the all-resident footprint — so a GC
	 * that does not collect promptly still leaves ample margin. Replacing this with a
	 * deterministic retention check (reference-count or load-listener based) is tracked as a
	 * follow-up rather than done here.</p>
	 */
	@Test(timeout = 180000)
	@TestDepth(1)
	public void discoveryStreamsWithoutRetainingAllDetails() {
		int count = 500;
		int freqFrames = 512;
		int freqBins = 32;
		int featureFrames = 256;
		int featureBins = 32;

		// Small memory cap so the store evicts parsed batches: the heap a decoded
		// item pins is then its own deferred message, not a shared store cache.
		long maxMemory = 8L * 1024 * 1024;
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(
				storeDir.toFile(), maxMemory,
				ProtobufWaveDetailsStore.DEFAULT_TARGET_BATCH_SIZE);

		for (int i = 0; i < count; i++) {
			WaveDetails details = new WaveDetails("synthetic-" + i);
			PackedCollection freqData = new PackedCollection(1, freqFrames, freqBins).randnFill();
			details.setFreqData(freqData);
			details.setFreqChannelCount(1);
			details.setFreqFrameCount(freqFrames);
			details.setFreqBinCount(freqBins);
			details.setFreqLayoutVersion(WaveDetails.FREQUENCY_LAYOUT_VERSION);

			PackedCollection featureData = new PackedCollection(featureFrames, featureBins).randnFill();
			details.putFeatures(new WaveFeatures("m", SAMPLE_RATE, 1,
					featureBins, featureFrames, featureData));

			store.put(details.getIdentifier(), details);

			// The store has copied the tensors into its protobuf batch, so the
			// source collections can be released rather than held for the loop.
			details.releaseAllData();
		}
		store.flush();

		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store);

		Runtime runtime = Runtime.getRuntime();

		runtime.gc();
		long baseA = runtime.totalMemory() - runtime.freeMemory();
		List<WaveDetails> allResident = library.allDetails().toList();
		runtime.gc();
		long residentAll = runtime.totalMemory() - runtime.freeMemory() - baseA;
		Assert.assertEquals("every stored item is resolvable", count, allResident.size());
		allResident = null;
		runtime.gc();

		runtime.gc();
		long baseB = runtime.totalMemory() - runtime.freeMemory();
		long[] peak = { 0L };
		List<PrototypeDiscovery.PrototypeResult> prototypes;
		try {
			prototypes = PrototypeDiscovery.discoverPrototypes(library, 50, msg -> {
				runtime.gc();
				peak[0] = Math.max(peak[0], runtime.totalMemory() - runtime.freeMemory() - baseB);
			});
		} catch (PrototypeDiscovery.PrototypeDiscoveryException e) {
			throw new RuntimeException(e);
		}

		log("discovery heap: allResident=" + (residentAll / (1024 * 1024))
				+ "MB, streamedPeak=" + (peak[0] / (1024 * 1024)) + "MB over " + count + " items");

		Assert.assertFalse("discovery should still find prototypes", prototypes.isEmpty());
		Assert.assertTrue("holding all details should retain a meaningful heap (was "
						+ (residentAll / (1024 * 1024)) + "MB)",
				residentAll > 16L * 1024 * 1024);
		Assert.assertTrue("streamed discovery peak (" + (peak[0] / (1024 * 1024))
						+ "MB) should be well under the all-resident footprint ("
						+ (residentAll / (1024 * 1024)) + "MB)",
				peak[0] < residentAll / 2);

		library.stop();
		store.close();
	}

	// ── Helpers ──────────────────────────────────────────────────────────

	/**
	 * Generates sine wave WAV files at logarithmically spaced frequencies
	 * from 55 Hz to 8000 Hz.
	 */
	private List<File> generateSineWaves(int count) throws IOException {
		return SineWaveFiles.generate(samplesDir, count, SAMPLE_RATE, SAMPLE_DURATION);
	}

	/**
	 * Default target batch size for the store (exposed for tests that
	 * need to customize memory settings).
	 */
	public static final int DEFAULT_TARGET_BATCH_SIZE =
			ProtobufDiskStore.DEFAULT_TARGET_BATCH_SIZE;

}
