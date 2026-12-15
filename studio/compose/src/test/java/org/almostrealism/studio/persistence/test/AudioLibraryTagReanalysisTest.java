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
import org.almostrealism.audio.analysis.KeyEstimator;
import org.almostrealism.audio.analysis.TempoEstimator;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveTagProvider;
import org.almostrealism.audio.data.WaveTags;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.studio.persistence.test.support.LogSpectrumFeatureProvider;
import org.almostrealism.studio.persistence.test.support.SineWaveFiles;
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
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Exercises the combined feature-model-plus-tag-version gate at the
 * {@link AudioLibrary} level, the integration this branch adds on top of the
 * {@link WaveDetailsFactory} tag-provider hook and the marker store's tag version.
 *
 * <p>The store-backed unit tests in {@code ProtobufWaveDetailsStoreTest} cover the
 * marker in isolation; this verifies the path a library actually takes: enabling
 * tagging over a store that predates it re-tags every record exactly once and
 * publishes the tag version, a same-version relaunch neither re-tags nor reads any
 * record back, and a changed tag version re-tags every record again. Without this a
 * regression in the gate could silently re-tag the whole library on every launch.</p>
 */
public class AudioLibraryTagReanalysisTest extends TestSuiteBase {

	/** Sample rate of the library's audio, in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/** Duration of each sample, in seconds. */
	private static final double SAMPLE_DURATION = 0.25;

	/** Feature frames per sample. */
	private static final int FEATURE_FRAMES = 16;

	/** Feature width of the model. */
	private static final int BINS = 32;

	/** Identifier of the feature model. */
	private static final String MODEL = "feature-model";

	/** Temporary directory holding the samples and the store. */
	private Path tempDir;

	/** Directory of the library's sample files. */
	private Path samplesDir;

	/** Directory of the library store. */
	private Path storeDir;

	/** A tag provider at a fixed version that counts how many samples it tags. */
	private static class CountingTagProvider implements WaveTagProvider {
		/** The version this provider writes. */
		private final TagModelVersion version;

		/** Number of samples tagged. */
		private final AtomicInteger tagged = new AtomicInteger();

		/** Creates a provider at the given tagging model and vocabulary version. */
		CountingTagProvider(String model, String vocabulary) {
			this.version = new TagModelVersion(model, vocabulary);
		}

		@Override
		public TagModelVersion getTagVersion() {
			return version;
		}

		@Override
		public boolean tag(WaveDetails details) {
			tagged.incrementAndGet();
			details.putTags(new WaveTags(version));
			return true;
		}
	}

	/** A store that counts how many records are read back from it. */
	private static class CountingStore extends ProtobufWaveDetailsStore {
		/** Number of {@link #get(String)} calls. */
		private final AtomicInteger reads = new AtomicInteger();

		/** Opens a counting store at the given directory. */
		CountingStore(File rootDir) {
			super(rootDir);
		}

		@Override
		public WaveDetails get(String identifier) {
			reads.incrementAndGet();
			return super.get(identifier);
		}
	}

	/**
	 * Creates the temporary directories.
	 *
	 * @throws IOException if a directory cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("audio-library-tag-reanalysis-test");
		samplesDir = tempDir.resolve("samples");
		storeDir = tempDir.resolve("store");
		Files.createDirectories(samplesDir);
	}

	/**
	 * Deletes the temporary directories.
	 *
	 * @throws IOException if the directories cannot be walked
	 */
	@After
	public void tearDown() throws IOException {
		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
			}
		}
	}

	/** Generates the library's sample files. */
	private List<File> generateSineWaves(int count) throws IOException {
		return SineWaveFiles.generate(samplesDir, count, SAMPLE_RATE, SAMPLE_DURATION);
	}

	/** Opens the store with a library analysing through the model and the given tag provider. */
	private AudioLibrary openLibrary(ProtobufWaveDetailsStore store, WaveTagProvider tagProvider,
									 List<Exception> errors) {
		AudioLibrary library = new AudioLibrary(
				new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, BINS, SAMPLE_RATE, SAMPLE_DURATION, MODEL));
		if (tagProvider != null) library.getWaveDetailsFactory().setTagProvider(tagProvider);
		library.setErrorListener(errors::add);
		return library;
	}

	/**
	 * Enabling tagging over an existing store re-tags each record exactly once and
	 * publishes the tag version; a same-version relaunch re-tags nothing and reads no
	 * record back; a changed tag version re-tags every record once more.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 300000)
	public void enablingTaggingRetagsEachRecordOnceThenSkipsAtTheSameVersion() throws Exception {
		int count = 6;
		generateSineWaves(count);
		List<Exception> errors = Collections.synchronizedList(new ArrayList<>());

		// First launch with features only: records analysed, no tags, model validated.
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary library = openLibrary(store, null, errors);
		library.refresh().get();
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());
		Assert.assertEquals(count, library.allDetails().count());
		Assert.assertEquals("features validate the store", MODEL, store.getValidatedModel());
		Assert.assertNull("no tag version is recorded before tagging is enabled",
				store.getValidatedTagVersion());
		library.stop();
		store.close();

		// Enable tagging over the existing store: each record is re-tagged exactly once.
		CountingTagProvider v1 = new CountingTagProvider("clap", "v1");
		ProtobufWaveDetailsStore tagged = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary withTags = openLibrary(tagged, v1, errors);
		Assert.assertTrue("enabling tagging over the existing store needs re-analysis",
				withTags.isReanalysisNeeded());
		withTags.refresh().get();
		Assert.assertEquals("re-tagging must not fail: " + errors, 0, errors.size());
		Assert.assertEquals("each stored record is tagged exactly once", count, v1.tagged.get());
		Assert.assertEquals("the feature model marker is kept", MODEL, tagged.getValidatedModel());
		Assert.assertNotNull("the tag version is published once tagging has drained",
				tagged.getValidatedTagVersion());
		Assert.assertFalse("a same-version library no longer needs re-analysis",
				withTags.isReanalysisNeeded());
		withTags.stop();
		tagged.close();

		// Relaunch at the same version: no record is re-tagged, and the per-record scan
		// is skipped, so no record is read back from the store.
		CountingTagProvider v1Again = new CountingTagProvider("clap", "v1");
		CountingStore reopened = new CountingStore(storeDir.toFile());
		AudioLibrary relaunched = openLibrary(reopened, v1Again, errors);
		Assert.assertFalse("a same-version relaunch needs no re-analysis",
				relaunched.isReanalysisNeeded());
		int readsBeforeRefresh = reopened.reads.get();
		relaunched.refresh().get();
		Assert.assertEquals("a same-version relaunch re-tags nothing", 0, v1Again.tagged.get());
		Assert.assertEquals("a same-version relaunch reads no records back from the store",
				readsBeforeRefresh, reopened.reads.get());
		Assert.assertEquals("the relaunch must not fail: " + errors, 0, errors.size());
		relaunched.stop();
		reopened.close();

		// A changed vocabulary version re-tags every record once more.
		CountingTagProvider v2 = new CountingTagProvider("clap", "v2");
		ProtobufWaveDetailsStore upgraded = new ProtobufWaveDetailsStore(storeDir.toFile());
		AudioLibrary rel2 = openLibrary(upgraded, v2, errors);
		Assert.assertTrue("a changed tag version needs re-analysis", rel2.isReanalysisNeeded());
		rel2.refresh().get();
		Assert.assertEquals("a changed tag version re-tags each record once", count, v2.tagged.get());
		Assert.assertEquals("the re-tag must not fail: " + errors, 0, errors.size());
		rel2.stop();
		upgraded.close();
	}

	/**
	 * {@link AudioLibrary#isReanalysisNeeded()} reads the validated feature model and tag
	 * version from a single marker snapshot, not through the per-value
	 * {@link org.almostrealism.audio.data.WaveDetailsStore#needsReanalysis(String)} and
	 * {@link org.almostrealism.audio.data.WaveDetailsStore#needsTagReanalysis(String)}
	 * queries, so the two can never describe different written states. A store whose
	 * per-value getters disagree with the atomic pair would, on the separate-read path,
	 * report re-analysis for a pair the marker never validated together; reading the pair
	 * once reports no re-analysis. The store here throws from the per-value getters, so a
	 * regression back to the separate reads fails rather than silently returning a mixed
	 * answer.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 300000)
	public void isReanalysisNeededReadsTheModelAndTagVersionFromOneSnapshot() throws Exception {
		// The serialized tag version joins the tagging model and vocabulary with the U+001F
		// field separator, the form TagValidationKeys writes and the library compares against.
		String serialized = "clapv1";

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile()) {
			@Override
			public String getValidatedModel() {
				throw new AssertionError("isReanalysisNeeded must read the atomic model/tag pair");
			}

			@Override
			public String getValidatedTagVersion() {
				throw new AssertionError("isReanalysisNeeded must read the atomic model/tag pair");
			}
		};

		try {
			store.put("item", new WaveDetails("item", SAMPLE_RATE));
			store.setValidatedModel(MODEL, serialized, ids -> true);

			Assert.assertEquals("the stored pair matches the current model and tag version", serialized,
					store.getValidatedModelAndTagVersion()[1]);

			AudioLibrary library = openLibrary(store, new CountingTagProvider("clap", "v1"),
					Collections.synchronizedList(new ArrayList<>()));
			try {
				Assert.assertFalse("a matching model and tag pair needs no re-analysis",
						library.isReanalysisNeeded());
			} finally {
				library.stop();
			}
		} finally {
			store.close();
		}
	}

	/**
	 * {@link AudioLibrary#isReanalysisNeeded()} compares the configured key and tempo estimator
	 * versions against the ones the store was validated with, not only the feature model and tag
	 * version: a library whose store matches all four needs no re-analysis, while configuring an
	 * estimator over a store validated without one, or upgrading either estimator's version, does.
	 * An estimator that is not configured never requires re-analysis.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 300000)
	public void isReanalysisNeededComparesTheEstimatorVersions() throws Exception {
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir.toFile());
		List<Exception> errors = Collections.synchronizedList(new ArrayList<>());

		try {
			store.put("item", new WaveDetails("item", SAMPLE_RATE));
			store.setValidatedModel(MODEL, null, ids -> true);
			Assert.assertFalse("no estimator configured over a model-only marker needs no re-analysis",
					isReanalysisNeeded(store, null, null, errors));
			Assert.assertTrue("a key estimator first configured over the store needs re-analysis",
					isReanalysisNeeded(store, versionedKeyEstimator("key1"), null, errors));
			Assert.assertTrue("a tempo estimator first configured over the store needs re-analysis",
					isReanalysisNeeded(store, null, versionedTempoEstimator("tempo1"), errors));

			store.setValidatedModel(MODEL, null, "key1", "tempo1", ids -> true);
			Assert.assertFalse("matching estimator versions need no re-analysis", isReanalysisNeeded(store,
					versionedKeyEstimator("key1"), versionedTempoEstimator("tempo1"), errors));
			Assert.assertFalse("an unconfigured estimator never needs re-analysis",
					isReanalysisNeeded(store, versionedKeyEstimator("key1"), null, errors));
			Assert.assertTrue("an upgraded key estimator needs re-analysis", isReanalysisNeeded(store,
					versionedKeyEstimator("key2"), versionedTempoEstimator("tempo1"), errors));
			Assert.assertTrue("an upgraded tempo estimator needs re-analysis", isReanalysisNeeded(store,
					versionedKeyEstimator("key1"), versionedTempoEstimator("tempo2"), errors));
			Assert.assertEquals("no library may fail: " + errors, 0, errors.size());
		} finally {
			store.close();
		}
	}

	/**
	 * Opens a library over the store with the given estimators configured and returns whether it
	 * reports re-analysis as needed, stopping the library afterwards.
	 */
	private boolean isReanalysisNeeded(ProtobufWaveDetailsStore store, KeyEstimator key,
									   TempoEstimator tempo, List<Exception> errors) {
		AudioLibrary library = openLibrary(store, null, errors);
		try {
			library.getWaveDetailsFactory().setKeyEstimator(key);
			library.getWaveDetailsFactory().setTempoEstimator(tempo);
			return library.isReanalysisNeeded();
		} finally {
			library.stop();
		}
	}

	/** Returns a key estimator at the library's sample rate that reports the given version. */
	private static KeyEstimator versionedKeyEstimator(String version) {
		return new KeyEstimator(SAMPLE_RATE) {
			@Override
			public String getVersion() { return version; }
		};
	}

	/** Returns a tempo estimator at the library's sample rate that reports the given version. */
	private static TempoEstimator versionedTempoEstimator(String version) {
		return new TempoEstimator(SAMPLE_RATE) {
			@Override
			public String getVersion() { return version; }
		};
	}
}
