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

import org.almostrealism.audio.analysis.KeyEstimator;
import org.almostrealism.audio.analysis.TempoEstimator;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

/**
 * Verifies that bumping a key or tempo estimator version re-queues records a library already
 * considers complete, through the completeness decision and validation key the library delegates to
 * {@link org.almostrealism.audio.data.WaveDetailsFactory}. A record analysed before the estimators
 * were configured (an "old" record with no estimator versions) gains a computed key and tempo on the
 * next refresh; a version bump re-estimates only the attribute whose version changed, leaving the
 * other analysis the record already holds untouched; and a user override is never overwritten and
 * suppresses re-estimation of its attribute.
 *
 * <p>The estimators are stubs that return a fixed result and report a settable version, so the test
 * drives the versioning and re-queue logic without running the real spectral analysis (covered by
 * {@link org.almostrealism.audio.analysis.KeyEstimatorTest} and
 * {@link org.almostrealism.audio.analysis.TempoEstimatorTest}).</p>
 */
public class KeyTempoReanalysisTest extends TestSuiteBase {

	/** Analysis sample rate used throughout the test. */
	private static final int SAMPLE_RATE = 44100;

	/** The feature model identifier the counting feature provider reports. */
	private static final String MODEL = "test-model";

	/** A fixed computed key the key stub returns. */
	private static final MusicalKey COMPUTED_KEY =
			new MusicalKey(WesternChromaticSystem.INSTANCE, 0, WesternScales.majorShape(), 0.9);

	/** A fixed computed tempo the tempo stub returns. */
	private static final Tempo COMPUTED_TEMPO = new Tempo(120.0, 0.9);

	/**
	 * A complete record with no estimator versions is estimated on the next refresh, a version bump
	 * re-estimates only the changed attribute without redoing the record's other analysis, and a user
	 * override survives every refresh and is never re-estimated.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void versionBumpReQueuesCompleteRecords() throws Exception {
		File root = Files.createTempDirectory("key-tempo-reanalysis-test").toFile();
		root.deleteOnExit();

		File file = new File(root, "tone.wav");
		int frames = 4410;
		try (WaveData data = new WaveData(1, frames, SAMPLE_RATE)) {
			Assert.assertTrue("Fixture file could not be written", data.save(file));
		}

		CountingFeatureProvider features = new CountingFeatureProvider();
		StubKeyEstimator key = new StubKeyEstimator("key-a", COMPUTED_KEY);
		StubTempoEstimator tempo = new StubTempoEstimator("tempo-a", COMPUTED_TEMPO);

		AudioLibrary library = new AudioLibrary(root, SAMPLE_RATE);
		try {
			// An "old" record: analysed with features only, so it is complete but carries no
			// estimator versions, exactly as a library analysed before key/tempo estimation existed.
			library.getWaveDetailsFactory().setFeatureProvider(features);
			library.refresh().get(60, TimeUnit.SECONDS);

			WaveDetails details = library.getDetailsForFile(file.getAbsolutePath(), true)
					.get(60, TimeUnit.SECONDS);
			Assert.assertNotNull(details);
			String identifier = details.getIdentifier();
			Assert.assertEquals("The old record carries no key version", "",
					details.getKeyEstimatorVersion());
			Assert.assertNull("The old record has no computed key", details.getComputedKey());
			Assert.assertEquals("Features were computed once for the old record", 1, features.calls);

			// Configuring the estimators changes the validation key, so the already-complete record is
			// re-queued and gains a computed key and tempo without recomputing its features.
			library.getWaveDetailsFactory().setKeyEstimator(key);
			library.getWaveDetailsFactory().setTempoEstimator(tempo);
			library.refresh().get(60, TimeUnit.SECONDS);

			details = resolve(library, identifier);
			Assert.assertEquals("The key was estimated once", 1, key.calls);
			Assert.assertEquals("The tempo was estimated once", 1, tempo.calls);
			Assert.assertEquals(COMPUTED_KEY, details.getComputedKey());
			Assert.assertEquals(COMPUTED_TEMPO, details.getComputedTempo());
			Assert.assertEquals("key-a", details.getKeyEstimatorVersion());
			Assert.assertEquals("tempo-a", details.getTempoEstimatorVersion());
			Assert.assertEquals("Features were not recomputed by the estimation pass",
					1, features.calls);

			// Bumping only the key estimator version re-estimates the key alone; the tempo, whose
			// version is unchanged, is left as it was.
			StubKeyEstimator bumpedKey = new StubKeyEstimator("key-b", COMPUTED_KEY);
			library.getWaveDetailsFactory().setKeyEstimator(bumpedKey);
			library.refresh().get(60, TimeUnit.SECONDS);

			details = resolve(library, identifier);
			Assert.assertEquals("The bumped key was re-estimated once", 1, bumpedKey.calls);
			Assert.assertEquals("The unchanged tempo was not re-estimated", 1, tempo.calls);
			Assert.assertEquals("key-b", details.getKeyEstimatorVersion());
			Assert.assertEquals("tempo-a", details.getTempoEstimatorVersion());

			// A user override is never overwritten and suppresses re-estimation of its attribute,
			// even across a further version bump.
			MusicalKey userKey = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, 9, WesternScales.minorShape());
			details.setKeyOverride(userKey);

			StubKeyEstimator thirdKey = new StubKeyEstimator("key-c", COMPUTED_KEY);
			library.getWaveDetailsFactory().setKeyEstimator(thirdKey);
			library.refresh().get(60, TimeUnit.SECONDS);

			details = resolve(library, identifier);
			Assert.assertEquals("A user-set key must not be re-estimated", 0, thirdKey.calls);
			Assert.assertEquals("The user override survives the refresh", userKey, details.getKey());
			Assert.assertEquals("The computed key under the override is untouched",
					COMPUTED_KEY, details.getComputedKey());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Resolves the current details for an identifier the library considers complete.
	 *
	 * @param library    the library
	 * @param identifier the content identifier
	 * @return the resolved details
	 */
	private static WaveDetails resolve(AudioLibrary library, String identifier) {
		WaveDetails details = library.getDetailsNow(identifier).orElse(null);
		Assert.assertNotNull("The record was not resolved for " + identifier, details);
		return details;
	}

	/**
	 * A feature provider that counts how many times it is asked to compute features and returns a
	 * fixed collection, so the test can verify that a re-queue for estimation does not recompute
	 * features the record already holds.
	 */
	private static final class CountingFeatureProvider implements WaveDataFeatureProvider {
		/** Number of times {@link #computeFeatures(WaveData)} has been invoked. */
		private int calls;

		@Override
		public PackedCollection computeFeatures(WaveData waveData) {
			calls++;
			return new PackedCollection(4, 8);
		}

		@Override
		public int getAudioSampleRate() { return SAMPLE_RATE; }

		@Override
		public double getFeatureSampleRate() { return 1.0; }

		@Override
		public String getModelIdentifier() { return MODEL; }
	}

	/**
	 * A key estimator that reports a settable version and a fixed result, counting its estimate calls
	 * so the test can tell when a record was re-estimated.
	 */
	private static final class StubKeyEstimator extends KeyEstimator {
		/** The version this estimator reports. */
		private final String version;

		/** The key returned by every estimate. */
		private final MusicalKey result;

		/** Number of times {@link #estimate(WaveData)} has been invoked. */
		private int calls;

		/**
		 * Creates a stub reporting the given version and result.
		 *
		 * @param version the version to report
		 * @param result  the key to return from every estimate
		 */
		StubKeyEstimator(String version, MusicalKey result) {
			super(SAMPLE_RATE);
			this.version = version;
			this.result = result;
		}

		@Override
		public String getVersion() { return version; }

		@Override
		public MusicalKey estimate(WaveData data) {
			calls++;
			return result;
		}
	}

	/**
	 * A tempo estimator that reports a settable version and a fixed result, counting its estimate
	 * calls so the test can tell when a record was re-estimated.
	 */
	private static final class StubTempoEstimator extends TempoEstimator {
		/** The version this estimator reports. */
		private final String version;

		/** The tempo returned by every estimate. */
		private final Tempo result;

		/** Number of times {@link #estimate(WaveData)} has been invoked. */
		private int calls;

		/**
		 * Creates a stub reporting the given version and result.
		 *
		 * @param version the version to report
		 * @param result  the tempo to return from every estimate
		 */
		StubTempoEstimator(String version, Tempo result) {
			super(SAMPLE_RATE);
			this.version = version;
			this.result = result;
		}

		@Override
		public String getVersion() { return version; }

		@Override
		public Tempo estimate(WaveData data) {
			calls++;
			return result;
		}
	}
}
