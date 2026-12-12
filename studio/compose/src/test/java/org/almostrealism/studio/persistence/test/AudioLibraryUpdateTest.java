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

import org.almostrealism.audio.AnalysisKind;
import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.analysis.KeyEstimator;
import org.almostrealism.audio.analysis.TempoEstimator;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.InstrumentClassification;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.studio.persistence.test.support.LogSpectrumFeatureProvider;
import org.almostrealism.studio.persistence.test.support.SineWaveFiles;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Proves that a correction a person makes while an analysis job holds a stale copy of the
 * record is never replaced by that job's write ({@link AudioLibrary#update}), that a removed
 * correction's cleared estimator version is not resurrected by the job, that record listeners
 * hear about every written record, and that {@link AudioLibrary#staleAnalysisKinds()} names
 * exactly the analysis kinds a pass is for.
 *
 * <p>The interleaving is deterministic: the job's tempo estimator blocks until the test has
 * made its correction, so the job is known to hold a copy read before the correction.</p>
 */
public class AudioLibraryUpdateTest extends TestSuiteBase {

	/** Sample rate of the library's audio, in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/** Duration of the sample, in seconds. */
	private static final double SAMPLE_DURATION = 0.25;

	/** Feature frames per sample. */
	private static final int FEATURE_FRAMES = 16;

	/** Feature width of the model. */
	private static final int BINS = 32;

	/** Identifier of the feature model. */
	private static final String MODEL = "feature-model";

	/** A key a person assigns. */
	private static final MusicalKey USER_KEY =
			MusicalKey.userSet(WesternChromaticSystem.INSTANCE, 9, WesternScales.minorShape());

	/** A tempo a person assigns. */
	private static final Tempo USER_TEMPO = Tempo.userSet(98.0);

	/** A type a person assigns. */
	private static final InstrumentClassification USER_TYPE = InstrumentClassification.userSet("bass");

	/** The key the key stub reports. */
	private static final MusicalKey COMPUTED_KEY =
			new MusicalKey(WesternChromaticSystem.INSTANCE, 0, WesternScales.majorShape(), 0.9);

	/** Temporary directory holding the samples and the store. */
	private Path tempDir;

	/** Directory of the library's sample files. */
	private Path samplesDir;

	/** The store under test. */
	private ProtobufWaveDetailsStore store;

	/** The library under test. */
	private AudioLibrary library;

	/** Errors reported by analysis jobs. */
	private final List<Exception> errors = Collections.synchronizedList(new ArrayList<>());

	/**
	 * Creates one sample and analyses it once with features only, so the record exists with
	 * no key or tempo.
	 *
	 * @throws Exception if the library fails
	 */
	@Before
	public void setUp() throws Exception {
		tempDir = Files.createTempDirectory("audio-library-update-test");
		samplesDir = Files.createDirectories(tempDir.resolve("samples"));
		SineWaveFiles.generate(samplesDir, 1, SAMPLE_RATE, SAMPLE_DURATION);

		store = new ProtobufWaveDetailsStore(Files.createDirectories(tempDir.resolve("store")).toFile());
		library = new AudioLibrary(new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, BINS, SAMPLE_RATE, SAMPLE_DURATION, MODEL));
		library.setErrorListener(errors::add);
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());
	}

	/**
	 * Stops the library and closes the store.
	 *
	 * @throws IOException if the store cannot be closed
	 */
	@After
	public void tearDown() throws IOException {
		if (library != null) library.stop();
		if (store != null) store.close();
	}

	/** Returns the identifier of the one record. */
	private String identifier() {
		List<String> ids = new ArrayList<>(store.allIdentifiers());
		Assert.assertEquals(1, ids.size());
		return ids.get(0);
	}

	/**
	 * A key, tempo, type and rank set while the job that estimates key and tempo holds a copy read
	 * before the correction all survive that job's write.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void correctionDuringAnalysisSurvivesTheJobsWrite() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.getWaveDetailsFactory().setTempoEstimator(tempo);

		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue("the analysis job did not start", tempo.started.await(60, TimeUnit.SECONDS));

		WaveDetails written = library.update(id, details -> {
			details.setKeyOverride(USER_KEY);
			details.setTempoOverride(USER_TEMPO);
			details.setInstrumentOverride(USER_TYPE);
			details.setRank(7.0);
		});
		Assert.assertNotNull(written);

		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());

		WaveDetails stored = store.get(id);
		Assert.assertEquals("the key correction was lost", USER_KEY, stored.getKey());
		Assert.assertEquals("the tempo correction was lost", USER_TEMPO, stored.getTempo());
		Assert.assertEquals("the type correction was lost", USER_TYPE, stored.getInstrument());
		Assert.assertEquals("the rank was lost", 7.0, stored.getRank(), 0.0);
		Assert.assertEquals("the job's estimate is kept under the correction",
				COMPUTED_KEY, stored.getComputedKey());
	}

	/**
	 * A user-none correction made while the job runs also survives: the stored record still says
	 * no key, and the estimate does not come back.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void userNoneDuringAnalysisSurvivesTheJobsWrite() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.getWaveDetailsFactory().setTempoEstimator(tempo);

		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));
		library.update(id, WaveDetails::setKeyOverrideNone);
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);

		WaveDetails stored = store.get(id);
		Assert.assertTrue("the user-none correction was lost", stored.isKeyOverrideNone());
		Assert.assertNull(stored.getKey());
	}

	/**
	 * Removing a correction while a job that started with it is running clears the key estimator
	 * version for good: the job skipped the user-set key and still holds the old version, which must
	 * not be written back, so the next pass estimates the key.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void removedCorrectionIsReEstimatedAfterAnInterleavedJob() throws Exception {
		String id = identifier();
		library.update(id, details -> {
			details.setKeyOverride(USER_KEY);
			details.setKeyEstimatorVersion("key-a");
		});

		StubKeyEstimator key = new StubKeyEstimator("key-a");
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setKeyEstimator(key);
		library.getWaveDetailsFactory().setTempoEstimator(tempo);

		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));
		Assert.assertEquals("a user-set key is not estimated", 0, key.calls.get());

		library.update(id, details -> details.setKeyOverride(null));
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);

		WaveDetails stored = store.get(id);
		Assert.assertFalse(stored.isKeyUserSet());
		Assert.assertEquals("the job wrote back the version of a removed correction",
				"", stored.getKeyEstimatorVersion());

		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("the key was not re-estimated", 1, key.calls.get());
		Assert.assertEquals(COMPUTED_KEY, store.get(id).getKey());
	}

	/**
	 * Record listeners hear about each record an analysis job writes and each update, and the
	 * update's change is visible in what they receive.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void recordListenersHearJobsAndUpdates() throws Exception {
		String id = identifier();
		List<WaveDetails> heard = Collections.synchronizedList(new ArrayList<>());
		library.addRecordListener(heard::add);

		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("the job's write was not reported", 1, heard.size());
		Assert.assertEquals(COMPUTED_KEY, heard.get(0).getComputedKey());

		library.update(id, details -> details.setTempoOverride(USER_TEMPO));
		Assert.assertEquals(2, heard.size());
		Assert.assertEquals(USER_TEMPO, heard.get(1).getTempo());

		Assert.assertNull("an unknown identifier is not written", library.update("missing", d -> { }));
		Assert.assertEquals(2, heard.size());
	}

	/**
	 * Configuring the key and tempo estimators over a store validated for features alone makes only
	 * key and tempo stale; once the pass drains nothing is.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void staleAnalysisKindsNamesOnlyKeyAndTempo() throws Exception {
		Assert.assertTrue(library.staleAnalysisKinds().isEmpty());
		Assert.assertFalse(library.isReanalysisNeeded());

		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.getWaveDetailsFactory().setTempoEstimator(new BlockingTempoEstimator("tempo-a", 0));
		Assert.assertEquals(EnumSet.of(AnalysisKind.KEY, AnalysisKind.TEMPO), library.staleAnalysisKinds());
		Assert.assertTrue(library.isReanalysisNeeded());

		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertTrue(library.staleAnalysisKinds().isEmpty());
	}

	/** A key estimator that reports a settable version and a fixed key, counting its calls. */
	private static final class StubKeyEstimator extends KeyEstimator {
		/** The version this estimator reports. */
		private final String version;

		/** Number of estimates made. */
		private final AtomicInteger calls = new AtomicInteger();

		/**
		 * Creates a stub reporting the given version.
		 *
		 * @param version the version to report
		 */
		StubKeyEstimator(String version) {
			super(SAMPLE_RATE);
			this.version = version;
		}

		@Override
		public String getVersion() { return version; }

		@Override
		public MusicalKey estimate(WaveData data) {
			calls.incrementAndGet();
			return COMPUTED_KEY;
		}
	}

	/**
	 * A tempo estimator that signals when it starts and then waits until released, so the test
	 * can act while the analysis job holds its copy of the record. It reports no tempo.
	 */
	private static final class BlockingTempoEstimator extends TempoEstimator {
		/** The version this estimator reports. */
		private final String version;

		/** Counted down when an estimate starts. */
		private final CountDownLatch started = new CountDownLatch(1);

		/** Counted down by the test to let the estimate finish. */
		private final CountDownLatch release;

		/**
		 * Creates an estimator that blocks until released.
		 *
		 * @param version the version to report
		 */
		BlockingTempoEstimator(String version) {
			this(version, 1);
		}

		/**
		 * Creates an estimator that blocks until released the given number of times.
		 *
		 * @param version  the version to report
		 * @param releases how many releases an estimate waits for; 0 never blocks
		 */
		BlockingTempoEstimator(String version, int releases) {
			super(SAMPLE_RATE);
			this.version = version;
			this.release = new CountDownLatch(releases);
		}

		@Override
		public String getVersion() { return version; }

		@Override
		public Tempo estimate(WaveData data) {
			started.countDown();
			try {
				release.await(60, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return null;
		}
	}
}
