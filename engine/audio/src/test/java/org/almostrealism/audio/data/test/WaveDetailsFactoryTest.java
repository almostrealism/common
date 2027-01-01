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

import org.almostrealism.audio.AnalysisKind;
import org.almostrealism.audio.analysis.KeyEstimator;
import org.almostrealism.audio.analysis.KeyProfile;
import org.almostrealism.audio.analysis.TempoEstimator;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.data.WaveTagProvider;
import org.almostrealism.audio.data.WaveTags;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;

import java.util.Map;
import java.util.Set;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;

/**
 * Verifies the frequency analysis {@link WaveDetailsFactory} computes for audio
 * with more than one channel.
 */
public class WaveDetailsFactoryTest extends TestSuiteBase {

	/** Sample rate of the analyzed audio. */
	private static final int SAMPLE_RATE = 44100;

	/** Length of the analyzed audio, in seconds. */
	private static final int SECONDS = 2;

	/** Model identifier reported by {@link FixedFeatureProvider}. */
	private static final String MODEL = "fixed-model";

	/** Tag version written by {@link CountingTagProvider}. */
	private static final TagModelVersion TAG_VERSION = new TagModelVersion("tag-model", "v1");

	/** Frame count given to stale frequency data stored before reanalysis. */
	private static final int STALE_FRAMES = 10;

	/**
	 * Each channel's analysis must occupy its own block of the frequency data, laid
	 * out as (channels, frames, bins, 1). A tone in the left channel and silence in
	 * the right must yield energy in every complete frame of channel 0 and none at
	 * all in channel 1; writing a later channel over an earlier one would erase the
	 * tone from channel 0 after its first frame.
	 */
	@Test(timeout = 120000)
	public void stereoChannelsAreAnalyzedSeparately() {
		WaveDetails details = stereoDetails();
		new WaveDetailsFactory(SAMPLE_RATE).forExisting(details);

		Assert.assertEquals(2, details.getFreqChannelCount());
		Assert.assertTrue("Expected several analysis frames, found " + details.getFreqFrameCount(),
				details.getFreqFrameCount() > 2);
		assertLeftToneRightSilence(details);
	}

	/**
	 * Stereo frequency data stored before the current feature model analyzed the
	 * record cannot be trusted, so it must be recomputed from the audio along with
	 * the features. The stale data here is silent in both channels; after
	 * reanalysis the left channel must carry the tone.
	 */
	@Test(timeout = 120000)
	public void staleStereoFrequencyDataIsReanalyzedForANewModel() {
		WaveDetails details = stereoDetails();
		storeStaleFrequencyData(details);

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new FixedFeatureProvider());
		factory.forExisting(details);

		Assert.assertNotNull("Features for the current model were not computed",
				details.getFeatures(MODEL));
		Assert.assertNotEquals("Stale frequency data was kept",
				STALE_FRAMES, details.getFreqFrameCount());
		assertLeftToneRightSilence(details);
	}

	/**
	 * A record that already has features for the current model and records that its
	 * frequency data was analyzed in the current channel layout keeps its frequency
	 * data as it is.
	 */
	@Test(timeout = 120000)
	public void frequencyDataIsKeptWhenTheCurrentModelHasFeatures() {
		WaveDetails details = stereoDetails();
		storeStaleFrequencyData(details);
		details.setFreqLayoutVersion(WaveDetails.FREQUENCY_LAYOUT_VERSION);
		details.putFeatures(new WaveFeatures(MODEL, 1.0, 1, 8, 4, new PackedCollection(4, 8)));
		PackedCollection stored = details.getFreqData();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new FixedFeatureProvider());
		factory.forExisting(details);

		Assert.assertSame("Frequency data was recomputed", stored, details.getFreqData());
		Assert.assertEquals(STALE_FRAMES, details.getFreqFrameCount());
	}

	/**
	 * Features stored under an identifier the provider replaces are dropped when its own
	 * features are recorded, while those of any other model are kept.
	 */
	@Test(timeout = 120000)
	public void replacedFeaturesAreDropped() {
		WaveDetails details = stereoDetails();
		details.putFeatures(new WaveFeatures("wrong", 1.0, 1, 8, 4, new PackedCollection(4, 8)));
		details.putFeatures(new WaveFeatures("other", 1.0, 1, 8, 4, new PackedCollection(4, 8)));

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new FixedFeatureProvider() {
			@Override
			public Set<String> getReplacedModelIdentifiers() { return Set.of("wrong"); }
		});
		factory.forExisting(details);

		Assert.assertNotNull(details.getFeatures(MODEL));
		Assert.assertNull("replaced features were kept", details.getFeatures("wrong"));
		Assert.assertNotNull("another model's features were dropped", details.getFeatures("other"));
	}

	/**
	 * A record that has features for the current model but frequency data in the old
	 * layout (analysed by a build that had the features but not the layout fix) has its
	 * frequency data recomputed from the audio, without its features being recomputed,
	 * and is then marked with the current layout.
	 */
	@Test(timeout = 120000)
	public void currentFeaturesWithAnOldLayoutAreRepairedWithoutReencoding() {
		WaveDetails details = stereoDetails();
		storeStaleFrequencyData(details);
		WaveFeatures features = new WaveFeatures(MODEL, 1.0, 1, 8, 4, new PackedCollection(4, 8));
		details.putFeatures(features);
		Assert.assertFalse(details.isFrequencyLayoutCurrent());

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new FixedFeatureProvider());
		factory.forExisting(details);

		Assert.assertSame("Features were recomputed", features, details.getFeatures(MODEL));
		Assert.assertNotEquals("Stale frequency data was kept", STALE_FRAMES, details.getFreqFrameCount());
		assertLeftToneRightSilence(details);
		Assert.assertEquals(WaveDetails.FREQUENCY_LAYOUT_VERSION, details.getFreqLayoutVersion());
		Assert.assertTrue(details.isFrequencyLayoutCurrent());
	}

	/**
	 * Only multi-channel frequency data has had more than one layout: single-channel
	 * data is current whatever version it records, and multi-channel data is current
	 * only when its version equals the {@link WaveDetails#FREQUENCY_LAYOUT_VERSION} this
	 * build understands. An older version is stale, and an unknown newer one, which this
	 * build cannot read, is treated as stale too rather than trusted.
	 */
	@Test(timeout = 30000)
	public void onlyMultiChannelDataCanBeInAnOldLayout() {
		WaveDetails mono = new WaveDetails("mono", SAMPLE_RATE);
		mono.setFreqChannelCount(1);
		Assert.assertTrue(mono.isFrequencyLayoutCurrent());
		mono.setFreqLayoutVersion(WaveDetails.FREQUENCY_LAYOUT_VERSION + 1);
		Assert.assertTrue("Single-channel data is current at any version", mono.isFrequencyLayoutCurrent());

		WaveDetails stereo = new WaveDetails("stereo", SAMPLE_RATE);
		stereo.setFreqChannelCount(2);
		Assert.assertFalse(stereo.isFrequencyLayoutCurrent());
		stereo.setFreqLayoutVersion(WaveDetails.FREQUENCY_LAYOUT_VERSION);
		Assert.assertTrue(stereo.isFrequencyLayoutCurrent());
		stereo.setFreqLayoutVersion(WaveDetails.FREQUENCY_LAYOUT_VERSION + 1);
		Assert.assertFalse("An unknown newer layout is not trusted", stereo.isFrequencyLayoutCurrent());
	}

	/**
	 * Reanalyzing stale multi-channel frequency data replaces the stored buffer,
	 * so the superseded one must be released rather than leaked. Its native memory
	 * is potentially GPU-resident and finalization is disabled by default, so
	 * dropping the Java reference alone would hold it until the collector runs.
	 */
	@Test(timeout = 120000)
	public void staleFrequencyBufferIsReleasedWhenReanalyzed() {
		WaveDetails details = stereoDetails();
		storeStaleFrequencyData(details);
		PackedCollection stale = details.getFreqData();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new FixedFeatureProvider());
		factory.forExisting(details);

		Assert.assertNotSame("Stale frequency buffer was kept", stale, details.getFreqData());
		Assert.assertTrue("Superseded frequency buffer was not released", stale.isDestroyed());
	}

	/**
	 * An unreadable provider is never asked for audio. When existing details are
	 * supplied for a provider that has since been marked corrupt, the factory
	 * completes them from what they already hold and returns them unchanged,
	 * rather than calling {@code provider.get(...)} — which, on a corrupt source,
	 * would divide by its zero sample rate or dereference its absent audio. With
	 * no existing details and an unreadable (or null) provider it returns null.
	 */
	@Test(timeout = 60000)
	public void unreadableProviderIsNotAskedForAudio() {
		File missing = new File(System.getProperty("java.io.tmpdir"),
				"ar-wavedetailsfactory-missing-" + System.nanoTime() + ".wav");
		FileWaveDataProvider corrupt = new FileWaveDataProvider(missing);
		try {
			corrupt.getSampleRate();
			Assert.fail("Expected a RuntimeException for an unreadable file");
		} catch (RuntimeException expected) {
			Assert.assertFalse("the provider is now marked corrupt", corrupt.isReadable());
		}

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);

		WaveDetails existing = new WaveDetails("corrupt", SAMPLE_RATE);
		Assert.assertSame("existing details are returned, the corrupt provider never read",
				existing, factory.forProvider(corrupt, existing));

		Assert.assertNull("an unreadable provider with no existing details yields null",
				factory.forProvider(corrupt, null));
		Assert.assertNull("a null provider with no existing details yields null",
				factory.forProvider(null, null));

		WaveDetails preserved = new WaveDetails("null-provider", SAMPLE_RATE);
		Assert.assertSame("a null provider leaves supplied details intact",
				preserved, factory.forProvider(null, preserved));
	}

	/**
	 * A registered tag provider tags each sample on the same pass that computes its
	 * features, once: the first analysis of a sample with audio writes tags under the
	 * current version, and a second analysis of the same sample does not score it
	 * again because it already carries those tags.
	 */
	@Test(timeout = 120000)
	public void tagsRideTheAnalysisPassAndAreWrittenOnceWhenAbsent() {
		WaveDetails details = stereoDetails();
		CountingTagProvider tagger = new CountingTagProvider();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setTagProvider(tagger);
		factory.forExisting(details);

		WaveTags tags = details.getTags(TAG_VERSION);
		Assert.assertNotNull("The sample was not tagged on the analysis pass", tags);
		Assert.assertEquals(1, tagger.calls);

		// A second pass finds the current-version tags already present and does not score again.
		factory.forExisting(details);
		Assert.assertEquals("The sample was scored again despite already being tagged", 1, tagger.calls);
	}

	/**
	 * A sample with no audio to score (and no frequency data to synthesize audio from)
	 * is not tagged: the factory returns before the tag hook, so the tagger is never
	 * asked for a sample it could not score.
	 */
	@Test(timeout = 30000)
	public void aSampleWithoutAudioIsNotTagged() {
		WaveDetails details = new WaveDetails("silent", SAMPLE_RATE);
		CountingTagProvider tagger = new CountingTagProvider();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setTagProvider(tagger);
		factory.forExisting(details);

		Assert.assertNull("A sample with no audio was tagged", details.getTags(TAG_VERSION));
		Assert.assertEquals(0, tagger.calls);
	}

	/**
	 * A clip at or above the feature provider's minimum analysis length is passed to the
	 * provider as it is — the details' own samples, with the same frame count — so ordinary
	 * clips are never padded with silence. Only a clip below the minimum is padded, to exactly
	 * the minimum, and that padded copy is released once its features are computed while the
	 * details keep their own unpadded samples.
	 */
	@Test(timeout = 120000)
	public void onlyClipsBelowTheFeatureMinimumArePadded() {
		int minimum = 1000;

		for (int frames : new int[] { minimum, 1500 }) {
			WaveDetails details = monoDetails(frames);
			RecordingFeatureProvider provider = new RecordingFeatureProvider(minimum);
			WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
			factory.setFeatureProvider(provider);
			factory.forExisting(details);

			Assert.assertSame("A clip of " + frames + " frames was copied", details.getData(), provider.received);
			Assert.assertEquals("A clip of " + frames + " frames was padded", frames, provider.receivedFrames);
			Assert.assertFalse(details.getData().isDestroyed());
		}

		WaveDetails details = monoDetails(364);
		PackedCollection own = details.getData();
		RecordingFeatureProvider provider = new RecordingFeatureProvider(minimum);
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(provider);
		factory.forExisting(details);

		Assert.assertEquals("A short clip was not padded to the minimum", minimum, provider.receivedFrames);
		Assert.assertNotSame(own, provider.received);
		Assert.assertTrue("The padded copy was not released", provider.received.isDestroyed());
		Assert.assertSame("The details lost their own samples", own, details.getData());
		Assert.assertFalse(own.isDestroyed());
		Assert.assertEquals(364, details.getFrameCount());
		Assert.assertNotNull(details.getFeatures(MODEL));
	}

	/**
	 * A clip shorter than the tag provider's minimum analysis length is tagged on a copy
	 * padded to that minimum, so it carries tags after one analysis pass. The details hold
	 * the padded audio only while the provider scores them: afterwards they hold their own
	 * samples and frame count again, and the padded copy has been released.
	 */
	@Test(timeout = 120000)
	public void shortClipIsTaggedOnPaddedAudio() {
		WaveDetails details = monoDetails(364);
		PackedCollection own = details.getData();
		MinimumLengthTagProvider tagger = new MinimumLengthTagProvider(1412);

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setTagProvider(tagger);
		factory.forExisting(details);

		Assert.assertNotNull("A short clip was not tagged", details.getTags(TAG_VERSION));
		Assert.assertEquals(1412, tagger.receivedFrames);
		Assert.assertTrue("The padded copy was not released", tagger.received.isDestroyed());
		Assert.assertSame("The details lost their own samples", own, details.getData());
		Assert.assertEquals(364, details.getFrameCount());
		Assert.assertFalse(own.isDestroyed());
	}

	/**
	 * With both estimators set, the analysis pass estimates the key and tempo of a sample and records
	 * the estimator versions it used, marking each attribute as analysed under the current estimator.
	 * (Estimator accuracy itself is covered by the estimator tests.)
	 */
	@Test(timeout = 120000)
	public void keyAndTempoRideTheAnalysisPass() {
		WaveDetails details = triadDetails();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		factory.setTempoEstimator(new TempoEstimator(SAMPLE_RATE));
		factory.forExisting(details);

		Assert.assertEquals(KeyEstimator.VERSION, details.getKeyEstimatorVersion());
		Assert.assertEquals(TempoEstimator.VERSION, details.getTempoEstimatorVersion());
	}

	/**
	 * A library configured with only the estimators (no feature or tag provider) becomes complete once
	 * the estimators have run: the completeness decision treats a configured estimator as the analysis
	 * kind in that case rather than requiring feature data that nothing produces, so such a record is
	 * not re-queued at every refresh.
	 */
	@Test(timeout = 120000)
	public void estimatorOnlyRecordBecomesComplete() {
		WaveDetails details = triadDetails();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		factory.setTempoEstimator(new TempoEstimator(SAMPLE_RATE));

		Assert.assertFalse("An unanalysed record was reported complete", factory.isComplete(details));

		factory.forExisting(details);

		Assert.assertTrue("An estimator-only record stayed incomplete after estimation",
				factory.isComplete(details));
	}

	/**
	 * A field with a user value is never estimated: the override survives the analysis pass untouched
	 * and no estimator version is recorded for it, so no work was spent on it.
	 */
	@Test(timeout = 120000)
	public void estimationIsSkippedForUserSetFields() {
		WaveDetails details = triadDetails();
		MusicalKey userKey = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, 6, WesternScales.minorShape());
		Tempo userTempo = Tempo.userSet(123.0);
		details.setKeyOverride(userKey);
		details.setTempoOverride(userTempo);

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		factory.setTempoEstimator(new TempoEstimator(SAMPLE_RATE));
		factory.forExisting(details);

		Assert.assertEquals("A user key was overwritten", userKey, details.getKey());
		Assert.assertEquals("A user tempo was overwritten", userTempo, details.getTempo());
		Assert.assertEquals("A user-set field was estimated", "", details.getKeyEstimatorVersion());
		Assert.assertEquals("A user-set field was estimated", "", details.getTempoEstimatorVersion());
	}

	/**
	 * {@link WaveDetailsFactory#currentVersion} reports each analysis kind's configured version, and
	 * {@code null} for every kind that is not configured.
	 */
	@Test(timeout = 120000)
	public void currentVersionPerAnalysisKind() {
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		for (AnalysisKind kind : AnalysisKind.values()) {
			Assert.assertNull(kind + " reported a version while unconfigured", factory.currentVersion(kind));
		}

		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		Assert.assertEquals(KeyEstimator.VERSION, factory.currentVersion(AnalysisKind.KEY));
		Assert.assertNull(factory.currentVersion(AnalysisKind.TEMPO));

		factory.setTempoEstimator(new TempoEstimator(SAMPLE_RATE));
		Assert.assertEquals(TempoEstimator.VERSION, factory.currentVersion(AnalysisKind.TEMPO));
		Assert.assertEquals(factory.currentModelIdentifier(), factory.currentVersion(AnalysisKind.FEATURES));
		Assert.assertEquals(factory.currentTagVersionString(), factory.currentVersion(AnalysisKind.TAGS));
	}

	/**
	 * A person saying a sample has no key and no tempo is a user value too: the analysis pass leaves
	 * both unestimated, so the "none" stays and no estimator version is recorded.
	 */
	@Test(timeout = 120000)
	public void userNoneSuppressesEstimation() {
		WaveDetails details = triadDetails();
		details.setKeyOverrideNone();
		details.setTempoOverrideNone();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		factory.setTempoEstimator(new TempoEstimator(SAMPLE_RATE));
		factory.forExisting(details);

		Assert.assertNull("A user-none key was replaced by an estimate", details.getKey());
		Assert.assertNull("A user-none tempo was replaced by an estimate", details.getTempo());
		Assert.assertNull("A user-none key was estimated", details.getComputedKey());
		Assert.assertTrue(details.isKeyOverrideNone());
		Assert.assertTrue(details.isTempoOverrideNone());
		Assert.assertEquals("A user-none field was estimated", "", details.getKeyEstimatorVersion());
		Assert.assertEquals("A user-none field was estimated", "", details.getTempoEstimatorVersion());

		details.setKeyOverride(null);
		Assert.assertFalse("Removing the correction left the key user-set", details.isKeyUserSet());
		factory.forExisting(details);
		Assert.assertEquals("Removing a user-none key did not re-enable estimation",
				KeyEstimator.VERSION, details.getKeyEstimatorVersion());
	}

	/**
	 * An attribute whose stored estimator version already matches the current one is not re-estimated:
	 * a second analysis pass leaves its computed value as it is.
	 */
	@Test(timeout = 120000)
	public void currentVersionIsNotReEstimated() {
		WaveDetails details = triadDetails();
		MusicalKey sentinel = new MusicalKey(WesternChromaticSystem.INSTANCE, 9, WesternScales.majorShape(), 0.75);
		details.setComputedKey(sentinel);
		details.setKeyEstimatorVersion(KeyEstimator.VERSION);

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		factory.forExisting(details);

		Assert.assertSame("A current computed key was re-estimated", sentinel, details.getComputedKey());
	}

	/**
	 * "Analysed, none found" is recorded, not left absent: a single-pitch clip resolves to no key, and
	 * the estimator version is still stored so it is not re-estimated at the next launch.
	 */
	@Test(timeout = 120000)
	public void noKeyFoundIsRecordedAndNotReQueued() {
		WaveDetails details = monoDetails(SAMPLE_RATE * 2);

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		factory.forExisting(details);

		Assert.assertNull("A single pitch should resolve to no key", details.getComputedKey());
		Assert.assertEquals("The analysed-none result was not marked current",
				KeyEstimator.VERSION, details.getKeyEstimatorVersion());
	}

	/**
	 * Clearing a user override re-enables estimation of that attribute: removing the override drops
	 * the stored estimator version, so the next analysis pass re-estimates the computed value rather
	 * than treating the override-era version as current and skipping it forever.
	 */
	@Test(timeout = 120000)
	public void clearingAnOverrideReEstimates() {
		WaveDetails details = triadDetails();

		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE));
		factory.setTempoEstimator(new TempoEstimator(SAMPLE_RATE));
		factory.forExisting(details);

		Assert.assertEquals(KeyEstimator.VERSION, details.getKeyEstimatorVersion());
		Assert.assertEquals(TempoEstimator.VERSION, details.getTempoEstimatorVersion());

		details.setKeyOverride(MusicalKey.userSet(WesternChromaticSystem.INSTANCE, 6, WesternScales.minorShape()));
		details.setTempoOverride(Tempo.userSet(123.0));
		details.setKeyOverride(null);
		details.setTempoOverride(null);

		Assert.assertEquals("Clearing a key override left the estimator version current",
				"", details.getKeyEstimatorVersion());
		Assert.assertEquals("Clearing a tempo override left the estimator version current",
				"", details.getTempoEstimatorVersion());

		factory.forExisting(details);

		Assert.assertEquals("A cleared key override was not re-estimated",
				KeyEstimator.VERSION, details.getKeyEstimatorVersion());
		Assert.assertEquals("A cleared tempo override was not re-estimated",
				TempoEstimator.VERSION, details.getTempoEstimatorVersion());
	}

	/**
	 * The key estimator's version identifies its profile: the default Krumhansl&ndash;Kessler estimator
	 * keeps the class-wide {@link KeyEstimator#VERSION}, so libraries already analysed with it are not
	 * re-estimated, while an estimator built with another profile reports a different version. A
	 * record estimated under one profile is therefore not current under the other, and switching the
	 * factory's estimator to the other profile re-estimates its key under the new version.
	 */
	@Test(timeout = 120000)
	public void switchingTheKeyProfileReEstimates() {
		KeyEstimator standard = new KeyEstimator(SAMPLE_RATE);
		KeyEstimator temperley = new KeyEstimator(SAMPLE_RATE, KeyProfile.TEMPERLEY);
		Assert.assertEquals(KeyEstimator.VERSION, standard.getVersion());
		Assert.assertNotEquals("Two key profiles reported one version", standard.getVersion(), temperley.getVersion());

		WaveDetails details = triadDetails();
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setKeyEstimator(standard);
		factory.forExisting(details);
		Assert.assertEquals(standard.getVersion(), details.getKeyEstimatorVersion());
		Assert.assertTrue(factory.isComplete(details));

		factory.setKeyEstimator(temperley);
		Assert.assertFalse("A key estimated under another profile was treated as current",
				factory.isComplete(details));

		factory.forExisting(details);
		Assert.assertEquals("Switching the profile did not re-estimate the key",
				temperley.getVersion(), details.getKeyEstimatorVersion());
		Assert.assertTrue(factory.isComplete(details));
	}

	/**
	 * Clearing an override when no override was present leaves the stored estimator version alone, so
	 * a current computed value is not needlessly re-estimated.
	 */
	@Test(timeout = 120000)
	public void clearingAnAbsentOverrideKeepsTheVersion() {
		WaveDetails details = triadDetails();
		details.setComputedKey(new MusicalKey(WesternChromaticSystem.INSTANCE, 9, WesternScales.majorShape(), 0.75));
		details.setKeyEstimatorVersion(KeyEstimator.VERSION);

		details.setKeyOverride(null);

		Assert.assertEquals("Clearing an absent override dropped the estimator version",
				KeyEstimator.VERSION, details.getKeyEstimatorVersion());
	}

	/**
	 * An estimator built for a different sample rate than the factory's analysis rate is rejected at
	 * configuration time: the factory loads audio at its own rate while the estimator maps frequencies
	 * using the rate it was constructed with, so a mismatch would persist wrong analysis as current.
	 * An estimator at the factory's rate is accepted, and null (disabling estimation) is always allowed.
	 */
	@Test(timeout = 30000)
	public void estimatorsMustMatchTheFactorySampleRate() {
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);

		try {
			factory.setKeyEstimator(new KeyEstimator(SAMPLE_RATE / 2));
			Assert.fail("A key estimator at a mismatched sample rate was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertNull("A rejected key estimator was still stored", factory.getKeyEstimator());
		}

		try {
			factory.setTempoEstimator(new TempoEstimator(SAMPLE_RATE / 2));
			Assert.fail("A tempo estimator at a mismatched sample rate was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertNull("A rejected tempo estimator was still stored", factory.getTempoEstimator());
		}

		KeyEstimator key = new KeyEstimator(SAMPLE_RATE);
		TempoEstimator tempo = new TempoEstimator(SAMPLE_RATE);
		factory.setKeyEstimator(key);
		factory.setTempoEstimator(tempo);
		Assert.assertSame(key, factory.getKeyEstimator());
		Assert.assertSame(tempo, factory.getTempoEstimator());

		factory.setKeyEstimator(null);
		factory.setTempoEstimator(null);
		Assert.assertNull(factory.getKeyEstimator());
		Assert.assertNull(factory.getTempoEstimator());
	}

	/**
	 * Creates details for a two-second mono clip carrying a C-major triad, which resolves to a key.
	 *
	 * @return the details
	 */
	private WaveDetails triadDetails() {
		int frames = SAMPLE_RATE * 2;
		int[] midi = { 48, 52, 55, 60 };
		PackedCollection audio = null;
		for (int note : midi) {
			double frequency = 440.0 * Math.pow(2.0, (note - 69) / 12.0);
			PackedCollection tone = sin(integers(0, frames)
					.multiply(2 * Math.PI * frequency / SAMPLE_RATE)).evaluate();
			audio = audio == null ? tone : cp(audio).add(cp(tone)).evaluate();
		}

		WaveDetails details = new WaveDetails("triad", SAMPLE_RATE);
		details.setChannelCount(1);
		details.setFrameCount(frames);
		details.setData(audio);
		return details;
	}

	/**
	 * Creates details for a mono clip of the given length carrying a 440 Hz tone.
	 *
	 * @param frames the clip length in frames
	 * @return the details
	 */
	private WaveDetails monoDetails(int frames) {
		PackedCollection audio = sin(integers(0, frames).multiply(2 * Math.PI * 440.0 / SAMPLE_RATE)).evaluate();

		WaveDetails details = new WaveDetails("mono-" + frames, SAMPLE_RATE);
		details.setChannelCount(1);
		details.setFrameCount(frames);
		details.setData(audio);
		return details;
	}

	/**
	 * Creates details for two seconds of stereo audio carrying a 440 Hz tone in
	 * the left channel and silence in the right, with no frequency analysis.
	 *
	 * @return the details
	 */
	private WaveDetails stereoDetails() {
		int frames = SAMPLE_RATE * SECONDS;
		PackedCollection audio = concat(0,
				sin(integers(0, frames).multiply(2 * Math.PI * 440.0 / SAMPLE_RATE)).reshape(shape(1, frames)),
				constant(shape(1, frames), 0.0)).evaluate();

		WaveDetails details = new WaveDetails("stereo", SAMPLE_RATE);
		details.setChannelCount(2);
		details.setFrameCount(frames);
		details.setData(audio);
		return details;
	}

	/**
	 * Gives the details silent stereo frequency data, standing in for an analysis
	 * stored before each channel was given its own block.
	 *
	 * @param details the details to update
	 */
	private void storeStaleFrequencyData(WaveDetails details) {
		int bins = WaveDetailsFactory.defaultBins;
		details.setFreqChannelCount(2);
		details.setFreqFrameCount(STALE_FRAMES);
		details.setFreqBinCount(bins);
		details.setFreqSampleRate(1.0);
		details.setFreqData(new PackedCollection(2, STALE_FRAMES, bins, 1));
	}

	/**
	 * Asserts that every complete frame of channel 0 carries energy and that
	 * channel 1 carries none.
	 *
	 * @param details the analyzed details
	 */
	private void assertLeftToneRightSilence(WaveDetails details) {
		int freqFrames = details.getFreqFrameCount();
		int bins = details.getFreqBinCount();
		double[] left = details.getFreqData(0).toArray(0, freqFrames * bins);
		double[] right = details.getFreqData(1).toArray(0, freqFrames * bins);

		for (int f = 0; f < freqFrames - 1; f++) {
			Assert.assertTrue("Left channel frame " + f + " lost its tone",
					frameEnergy(left, f, bins) > 1e-6);
		}

		for (int f = 0; f < freqFrames; f++) {
			Assert.assertEquals("Silent right channel frame " + f + " carries energy",
					0.0, frameEnergy(right, f, bins), 1e-9);
		}
	}

	/**
	 * Sums the magnitudes of one analysis frame.
	 *
	 * @param data  the analysis of one channel, frame after frame
	 * @param frame the frame to measure
	 * @param bins  the number of bins in each frame
	 * @return the total magnitude in the frame
	 */
	private static double frameEnergy(double[] data, int frame, int bins) {
		double energy = 0.0;
		for (int b = 0; b < bins; b++) {
			energy += Math.abs(data[frame * bins + b]);
		}
		return energy;
	}

	/**
	 * A feature provider that reports a fixed model and returns empty features,
	 * so tests can exercise the factory's handling of feature provenance without
	 * running a real model.
	 */
	private static class FixedFeatureProvider implements WaveDataFeatureProvider {
		@Override
		public PackedCollection computeFeatures(WaveData waveData) {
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
	 * A feature provider with a declared minimum analysis length that records the audio it
	 * was given, so tests can check whether the factory padded a clip.
	 */
	private static class RecordingFeatureProvider extends FixedFeatureProvider {
		/** The minimum analysis length this provider declares. */
		private final int minimum;

		/** The samples of the last audio passed to {@link #computeFeatures(WaveData)}. */
		private PackedCollection received;

		/** The frame count of the last audio passed to {@link #computeFeatures(WaveData)}. */
		private int receivedFrames;

		/**
		 * Creates a provider declaring the given minimum.
		 *
		 * @param minimum the minimum analysis length in frames
		 */
		RecordingFeatureProvider(int minimum) {
			this.minimum = minimum;
		}

		@Override
		public int getMinimumAnalysisFrames() { return minimum; }

		@Override
		public PackedCollection computeFeatures(WaveData waveData) {
			received = waveData.getData();
			receivedFrames = waveData.getFrameCount();
			return super.computeFeatures(waveData);
		}
	}

	/**
	 * A tag provider that, like a tagging model with an STFT front end, cannot score a clip
	 * shorter than its minimum and writes no tags for one; it records the audio it was given.
	 */
	private static class MinimumLengthTagProvider implements WaveTagProvider {
		/** The minimum analysis length, in frames at {@link #SAMPLE_RATE}. */
		private final int minimum;

		/** The samples of the audio the provider was handed when it was last scored. */
		private PackedCollection received;

		/** The frame count of the audio the provider was handed when it was last scored. */
		private int receivedFrames;

		/**
		 * Creates a tagger with the given minimum.
		 *
		 * @param minimum the minimum analysis length in frames at {@link #SAMPLE_RATE}
		 */
		MinimumLengthTagProvider(int minimum) {
			this.minimum = minimum;
		}

		@Override
		public TagModelVersion getTagVersion() { return TAG_VERSION; }

		@Override
		public int getMinimumAnalysisFrames(int sampleRate) {
			return (int) ((long) minimum * sampleRate / SAMPLE_RATE);
		}

		@Override
		public boolean tag(WaveDetails details) {
			return tag(details, details.getWaveData());
		}

		@Override
		public boolean tag(WaveDetails details, WaveData audio) {
			received = audio.getData();
			receivedFrames = audio.getFrameCount();
			if (receivedFrames < minimum) return false;

			details.putTags(new WaveTags(TAG_VERSION, Map.of("tone", 1.0)));
			return true;
		}
	}

	/**
	 * A tag provider that records how many times it is asked to score a sample and
	 * writes a single fixed tag under {@link #TAG_VERSION}, so tests can verify the
	 * factory tags each sample once without running a real tagging model.
	 */
	private static class CountingTagProvider implements WaveTagProvider {
		/** Number of times {@link #tag(WaveDetails)} has been invoked. */
		private int calls;

		@Override
		public TagModelVersion getTagVersion() { return TAG_VERSION; }

		@Override
		public boolean tag(WaveDetails details) {
			calls++;
			details.putTags(new WaveTags(TAG_VERSION, Map.of("tone", 1.0)));
			return true;
		}
	}
}
