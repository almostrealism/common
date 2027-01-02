/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.data;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.Ops;
import org.almostrealism.audio.AnalysisKind;
import org.almostrealism.audio.TagValidationKeys;
import org.almostrealism.audio.analysis.KeyEstimator;
import org.almostrealism.audio.analysis.TempoEstimator;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.DoubleStream;

/**
 * Factory for creating WaveDetails with FFT analysis and feature extraction.
 *
 * <p>WaveDetailsFactory computes detailed audio analysis including FFT-based
 * frequency data and optional feature extraction for similarity comparison.
 * It uses configurable parameters for FFT bin count and time window size.</p>
 *
 * <h2>Analysis Pipeline</h2>
 * <ol>
 *   <li>Load audio data at the factory's sample rate</li>
 *   <li>Compute FFT across time windows</li>
 *   <li>Pool and summarize frequency bins</li>
 *   <li>Optionally extract features via WaveDataFeatureProvider</li>
 * </ol>
 *
 * <h2>Similarity Computation</h2>
 * <p>The factory can compute similarity scores between samples using either
 * FFT-based difference metrics or feature vector products. Feature similarity
 * is the trimmed mean of per-frame cosine similarities over the frames in which
 * either sample is sounding, with frames in which only one of them is sounding
 * counting as zero.</p>
 *
 * @see WaveDetails
 * @see WaveDataFeatureProvider
 */
public class WaveDetailsFactory implements CodeFeatures {

	/** When true, uses FFT-based difference metrics for similarity when feature data is unavailable. */
	public static boolean enableFreqSimilarity = false;

	/** Default number of frequency bins in the scaled FFT output. */
	public static int defaultBins = 32; // 16;

	/** Default time window size in seconds used for FFT aggregation. */
	public static double defaultWindow = 0.25; // 0.125;

	/** Shared default factory instance, created lazily at the default output sample rate. */
	protected static WaveDetailsFactory defaultFactory;

	/**
	 * Version of the rule by which {@link #similarity(WaveDetails, WaveDetails)} and
	 * {@link #batchSimilarity(WaveDetails, List)} turn two feature analyses into a score.
	 *
	 * <p>A similarity map that is stored is stored with this version, and a map stored
	 * under any other version (including a map stored before versions were recorded,
	 * which reads as {@code 0}) is discarded when it is loaded, so that scores computed by
	 * an earlier rule are recomputed instead of being ranked beside scores of the current
	 * one. Increase this whenever the rule changes what score a pair of analyses gets.</p>
	 *
	 * <ul>
	 *   <li>{@code 0}: no version recorded; the rule compared a sound's silent padding
	 *       with the frames of a longer sound.</li>
	 *   <li>{@code 1}: frames in which only one of the two sounds is sounding count as
	 *       zero.</li>
	 *   <li>{@code 2}: a pair's score does not depend on the other targets of its batch. A
	 *       short target used to shorten the comparison of every pair in the batch.</li>
	 * </ul>
	 */
	public static final int SIMILARITY_VERSION = 2;

	/**
	 * Number of library items a similarity search reads and passes to
	 * {@link #batchSimilarity(WaveDetails, List)} at a time, which is also the number of
	 * targets that method compares with the query in one evaluation.
	 */
	public static final int SIMILARITY_BATCH_SIZE = 100;

	/** Audio sample rate in Hz used when loading and analyzing audio data. */
	private final int sampleRate;

	/** Effective sample rate (in Hz) of one FFT time slice after pooling. */
	private final double fftSampleRate;

	/** Number of frequency bins in each output time frame after scaling. */
	private final int freqBins;

	/** Scale factor: number of raw FFT pool bins compressed into one output bin. */
	private final int scaleBins;

	/** Number of raw FFT time slices per output time frame. */
	private final int scaleTime;

	/** Reusable scratch buffer for the last partial FFT window. */
	private final PackedCollection buffer;

	/** Compiled sum operation that pools FFT bins within each time window. */
	private final Evaluable<PackedCollection> sum;

	/** Optional provider for computing feature vectors used in similarity scoring. */
	private WaveDataFeatureProvider featureProvider;

	/** Optional provider for computing descriptive tags on the same pass as features. */
	private WaveTagProvider tagProvider;

	/** Optional estimator for the musical key, run on the same pass; null disables key estimation. */
	private KeyEstimator keyEstimator;

	/** Optional estimator for the tempo, run on the same pass; null disables tempo estimation. */
	private TempoEstimator tempoEstimator;

	/**
	 * Creates a WaveDetailsFactory at the default bin count and window size.
	 *
	 * @param sampleRate audio sample rate in Hz
	 */
	public WaveDetailsFactory(int sampleRate) {
		this(defaultBins, defaultWindow, sampleRate);
	}

	/**
	 * Creates a WaveDetailsFactory with the specified FFT parameters.
	 *
	 * @param freqBins     number of output frequency bins per time frame (must divide {@link WaveData#FFT_POOL_BINS})
	 * @param sampleWindow time window size in seconds for FFT aggregation
	 * @param sampleRate   audio sample rate in Hz
	 */
	public WaveDetailsFactory(int freqBins, double sampleWindow, int sampleRate) {
		if (WaveData.FFT_POOL_BINS % freqBins != 0) {
			throw new IllegalArgumentException("FFT bins must be a factor of " + WaveData.FFT_POOL_BINS);
		}

		this.sampleRate = sampleRate;
		this.freqBins = freqBins;
		this.scaleBins = WaveData.FFT_POOL_BINS / freqBins;

		this.fftSampleRate = sampleRate / (double) (WaveData.FFT_BINS * WaveData.FFT_POOL);
		this.scaleTime = (int) (sampleWindow * fftSampleRate);

		buffer = new PackedCollection(shape(scaleTime, WaveData.FFT_POOL_BINS));
		sum = cv(shape(scaleTime, WaveData.FFT_POOL_BINS, 1), 0)
				.enumerate(2, 1)
				.enumerate(2, scaleBins)
				.enumerate(2, scaleTime)
				.traverse(3)
				.sum()
				.get();
	}

	/** Returns the audio sample rate used by this factory in Hz. */
	public int getSampleRate() { return sampleRate; }

	/** Returns the feature provider used for computing feature vectors, or null if none is set. */
	public WaveDataFeatureProvider getFeatureProvider() {
		return featureProvider;
	}

	/**
	 * Sets the feature provider used to compute feature vectors for similarity scoring.
	 *
	 * @param featureProvider the feature provider, or null to disable feature extraction
	 */
	public void setFeatureProvider(WaveDataFeatureProvider featureProvider) {
		this.featureProvider = featureProvider;
	}

	/** Returns the tag provider used to compute descriptive tags, or null if none is set. */
	public WaveTagProvider getTagProvider() {
		return tagProvider;
	}

	/**
	 * Sets the provider used to compute descriptive tags for each sample on the same
	 * analysis pass that computes its features. When set, {@link #forExisting(WaveDetails)}
	 * tags a sample whose audio is available and that does not already carry tags under
	 * the provider's current {@link WaveTagProvider#getTagVersion() version}.
	 *
	 * @param tagProvider the tag provider, or null to disable descriptive tagging
	 */
	public void setTagProvider(WaveTagProvider tagProvider) {
		this.tagProvider = tagProvider;
	}

	/** Returns the key estimator used to estimate the musical key, or null if none is set. */
	public KeyEstimator getKeyEstimator() {
		return keyEstimator;
	}

	/**
	 * Sets the estimator used to estimate the musical key of each sample on the analysis pass. When
	 * set, {@link #forExisting(WaveDetails)} estimates the computed key of a sample whose stored key
	 * estimator version differs from the estimator's current {@link KeyEstimator#VERSION} and whose
	 * key is not user-set.
	 *
	 * <p>The estimator must be built for this factory's {@link #getSampleRate() analysis rate}: the
	 * factory loads every sample at that rate, while the estimator derives its chroma bin frequencies
	 * from the rate it was constructed with, so a mismatch maps the spectrum to the wrong pitch classes
	 * and persists a wrong key as current. A mismatched estimator is therefore rejected here rather
	 * than silently producing wrong results.</p>
	 *
	 * @param keyEstimator the key estimator, or null to disable key estimation
	 * @throws IllegalArgumentException if the estimator's sample rate differs from {@link #getSampleRate()}
	 */
	public void setKeyEstimator(KeyEstimator keyEstimator) {
		if (keyEstimator != null) {
			requireAnalysisRate("Key estimator", keyEstimator.getSampleRate());
		}
		this.keyEstimator = keyEstimator;
	}

	/** Returns the tempo estimator used to estimate the tempo, or null if none is set. */
	public TempoEstimator getTempoEstimator() {
		return tempoEstimator;
	}

	/**
	 * Sets the estimator used to estimate the tempo of each sample on the analysis pass. When set,
	 * {@link #forExisting(WaveDetails)} estimates the computed tempo of a sample whose stored tempo
	 * estimator version differs from the estimator's current {@link TempoEstimator#VERSION} and whose
	 * tempo is not user-set.
	 *
	 * <p>The estimator must be built for this factory's {@link #getSampleRate() analysis rate}: the
	 * factory loads every sample at that rate, while the estimator derives its onset frame rate (and so
	 * the lag-to-BPM mapping) from the rate it was constructed with, so a mismatch yields a
	 * systematically wrong tempo and persists it as current. A mismatched estimator is therefore
	 * rejected here rather than silently producing wrong results.</p>
	 *
	 * @param tempoEstimator the tempo estimator, or null to disable tempo estimation
	 * @throws IllegalArgumentException if the estimator's sample rate differs from {@link #getSampleRate()}
	 */
	public void setTempoEstimator(TempoEstimator tempoEstimator) {
		if (tempoEstimator != null) {
			requireAnalysisRate("Tempo estimator", tempoEstimator.getSampleRate());
		}
		this.tempoEstimator = tempoEstimator;
	}

	/**
	 * Requires that an estimator's sample rate match this factory's analysis rate, so that the samples
	 * the factory loads are interpreted at the rate the estimator was calibrated for.
	 *
	 * @param estimator     the estimator's role, for the error message
	 * @param estimatorRate the estimator's sample rate, in Hz
	 * @throws IllegalArgumentException if {@code estimatorRate} differs from {@link #getSampleRate()}
	 */
	private void requireAnalysisRate(String estimator, int estimatorRate) {
		if (estimatorRate != sampleRate) {
			throw new IllegalArgumentException(estimator + " sample rate " + estimatorRate
					+ " Hz does not match the factory analysis rate " + sampleRate + " Hz");
		}
	}

	/**
	 * Creates a WaveDetails for the audio file at the given path.
	 *
	 * @param file path to the audio file
	 * @return a populated WaveDetails, or null if the file cannot be loaded
	 */
	public WaveDetails forFile(String file) {
		return forProvider(new FileWaveDataProvider(file), null);
	}

	/**
	 * Creates a WaveDetails for the audio supplied by the given provider.
	 *
	 * @param provider the audio data provider
	 * @return a populated WaveDetails, or null if the provider is null
	 */
	public WaveDetails forProvider(WaveDataProvider provider) {
		return forProvider(provider, null);
	}

	/**
	 * Creates or updates a WaveDetails using the audio supplied by the given provider.
	 *
	 * <p>An unreadable provider (null, or one that reports itself not
	 * {@link WaveDataProvider#isReadable() readable}, such as a file already
	 * marked corrupt) is never asked for audio: when no existing details are
	 * supplied the method returns null, and when existing details are supplied
	 * they are completed from what they already hold rather than dividing by the
	 * provider's zero sample rate or dereferencing its absent audio.</p>
	 *
	 * @param provider the audio data provider
	 * @param existing an existing WaveDetails to update, or null to create a new one
	 * @return the populated WaveDetails, or null if the provider is unreadable and
	 *         no existing details were supplied
	 */
	public WaveDetails forProvider(WaveDataProvider provider, WaveDetails existing) {
		boolean readable = provider != null && provider.isReadable();

		if (existing == null) {
			if (!readable) return null;

			existing = new WaveDetails(provider.getIdentifier(), provider.getSampleRate());
		}

		if (readable) {
			WaveData data = provider.get(getSampleRate());
			if (data != null) {
				existing.setSampleRate(data.getSampleRate());
				existing.setChannelCount(data.getChannelCount());
				existing.setFrameCount(data.getFrameCount());
				existing.setData(data.getData());
			}
		}

		return forExisting(existing);
	}

	/**
	 * Computes missing analysis data (FFT and/or features) for existing
	 * {@link WaveDetails}.
	 *
	 * <p>This method transparently handles two input scenarios:</p>
	 * <ul>
	 *   <li><b>Audio waveform present</b> ({@code data} is non-null): FFT is
	 *       computed from the waveform, then features are extracted via the
	 *       autoencoder.</li>
	 *   <li><b>Only frequency data present</b> ({@code data} is null but
	 *       {@code freqData} is non-null): an audio waveform is first
	 *       synthesized from the frequency magnitudes via
	 *       {@link FrequencyToAudioConverter}, then features are extracted.
	 *       This path is used for spatial drawings, which produce frequency
	 *       data directly. The synthesized audio is not persisted — it is
	 *       only needed as an intermediate step for autoencoder encoding.</li>
	 * </ul>
	 *
	 * <p>Frequency data already present is kept, except that it is recomputed when it was
	 * written by an older {@link WaveDetails#FREQUENCY_LAYOUT_VERSION version} of the
	 * analysis ({@link WaveDetails#isFrequencyDataCurrent()}), whatever the channel count,
	 * and multi-channel audio also has it recomputed when it lacks features for the current
	 * feature model. A record whose features are current but whose frequency data is not
	 * (analysed by a build that had the features but not the newer analysis) is repaired
	 * by this without being re-encoded.
	 * Recomputing needs the real audio; frequency data that was itself synthesized
	 * into audio is accepted as it is. Either way the details are left marked with
	 * the current layout.</p>
	 *
	 * <p>A clip shorter than the feature provider's
	 * {@link WaveDataFeatureProvider#getMinimumAnalysisFrames() minimum} or the tag provider's
	 * {@link WaveTagProvider#getMinimumAnalysisFrames(int) minimum} is padded with trailing
	 * silence for that analysis alone, so a very short sound gets its features and tags once
	 * instead of being left incomplete and re-analysed at every launch. A clip at or above a
	 * minimum is analysed as it is, and a padded copy is released as soon as its analysis
	 * returns; neither is stored in the details. The release is safe because
	 * {@link WaveDataFeatureProvider#computeFeatures(WaveData)} contracts to return a result
	 * independent of its input, and a tagger that scores the padded clip reads it only within the
	 * {@link WaveTagProvider#tag(WaveDetails, WaveData)} call; a tagger that does not override that
	 * method never touches the padded copy at all, tagging from the sample's own audio.</p>
	 *
	 * @param existing the WaveDetails to complete (modified in place)
	 * @return the same WaveDetails instance with missing fields populated,
	 *         or null if the input is null
	 *
	 * @see FrequencyToAudioConverter
	 * @see AutoEncoderFeatureProvider
	 */
	public WaveDetails forExisting(WaveDetails existing) {
		if (existing == null) return null;

		// If no audio waveform is available but frequency data exists,
		// synthesize audio via IFFT so that feature extraction can proceed.
		// This is the normal path for spatial drawings.
		boolean synthesized = existing.getData() == null && existing.getFreqData() != null;
		if (synthesized) {
			new FrequencyToAudioConverter().convert(existing);
		}

		if (existing.getData() == null) return existing;

		WaveData data = existing.getWaveData();

		boolean predatesFeatureModel = featureProvider != null &&
				existing.getFeatures(featureProvider.getModelIdentifier()) == null;
		boolean staleData = !synthesized && !existing.isFrequencyDataCurrent();

		if (existing.getFreqFrameCount() <= 1 || staleData
				|| (data.getChannelCount() > 1 && predatesFeatureModel)) {
			PackedCollection fft = null;

			for (int c = 0; c < data.getChannelCount(); c++) {
				PackedCollection df = data.fft(c, true);

				int count = df.getShape().length(0) / scaleTime;
				if (df.getShape().length(0) % scaleTime != 0) count++;

				if (fft == null) {
					fft = new PackedCollection(data.getChannelCount(), count, freqBins, 1);
				}

				processFft(df, fft.range(shape(count, freqBins, 1), c * count * freqBins));
			}

			if (fft != null) {
				// The reanalysis path replaces a stale frequency buffer that
				// WaveDetails owns; release it so the superseded native memory
				// does not leak when the new buffer takes its place.
				existing.releaseFreqData();
				existing.setFreqSampleRate(fftSampleRate / scaleTime);
				existing.setFreqChannelCount(fft.getShape().length(0));
				existing.setFreqFrameCount(fft.getShape().length(1));
				existing.setFreqBinCount(freqBins);
				existing.setFreqData(fft);
			}
		}

		// Frequency data synthesized into audio cannot be recomputed from it, so it is
		// accepted as it is; anything computed above is in the current layout.
		existing.setFreqLayoutVersion(WaveDetails.FREQUENCY_LAYOUT_VERSION);

		estimateKeyAndTempo(existing, data);

		if (featureProvider != null) {
			putCurrentFeatures(existing, data);
		}

		// Tag in the same pass as features: a sample with audio but no tags under the
		// current (model, vocabulary version) is tagged once, so a changed version is
		// recomputed just as a changed feature model is.
		if (tagProvider != null && existing.getData() != null) {
			TagModelVersion tagVersion = tagProvider.getTagVersion();
			if (tagVersion != null && existing.getTags(tagVersion) == null) {
				int minimum = tagProvider.getMinimumAnalysisFrames(data.getSampleRate());
				data.withMinimumFrames(minimum, audio -> tagProvider.tag(existing, audio));
			}
		}

		return existing;
	}

	/**
	 * Computes the {@link #getFeatureProvider() feature provider}'s features of the given audio
	 * into the given details, when the details hold none for the provider's model yet, and makes
	 * that model the active one, dropping features of the models the provider
	 * {@link WaveDataFeatureProvider#getReplacedModelIdentifiers() replaces}. Audio shorter than the provider's
	 * {@link WaveDataFeatureProvider#getMinimumAnalysisFrames() minimum} is padded with trailing
	 * silence for the analysis alone. Requires a feature provider.
	 *
	 * @param details the details to complete (modified in place)
	 * @param data    the audio of the details
	 */
	private void putCurrentFeatures(WaveDetails details, WaveData data) {
		String modelId = featureProvider.getModelIdentifier();

		if (details.getFeatures(modelId) == null) {
			PackedCollection features = data.withMinimumFrames(
					featureProvider.getMinimumAnalysisFrames(), featureProvider::computeFeatures);
			details.putFeatures(new WaveFeatures(modelId,
					featureProvider.getFeatureSampleRate(), 1,
					features.getShape().length(1),
					features.getShape().length(0), features));
		}

		details.setActiveModelIdentifier(modelId);
		details.removeFeatures(featureProvider.getReplacedModelIdentifiers());
	}

	/**
	 * Describes the audio supplied by a provider for use as a similarity query, as
	 * {@link #forClip(WaveData)} does, reading it at this factory's
	 * {@link #getSampleRate() sample rate}. Audio the provider supplies at its own rate is not
	 * released here, since a provider may share it with other readers of the same source; a
	 * copy resampled for this call is owned by it alone and is destroyed once described.
	 *
	 * <p>Audio that cannot be read is an answer rather than a failure, whether that shows in
	 * the file's header or only once its samples are decoded: the result is {@code null} and the
	 * cause is logged. Any other failure is thrown, so {@code null} always means the clip itself
	 * could not be used.</p>
	 *
	 * <p>A factory with no feature provider cannot describe any clip, so that is checked before
	 * the audio is looked at: it is thrown for every input, including a {@code null} or
	 * unreadable provider, exactly as {@link #forClip(WaveData)} throws it.</p>
	 *
	 * @param provider the audio to describe
	 * @return the query details, or {@code null} if the provider is {@code null},
	 *         unreadable, or supplies no audio
	 * @throws IllegalStateException if this factory has no feature provider, whatever the provider
	 */
	public WaveDetails forClip(WaveDataProvider provider) {
		requireFeatureProvider();
		if (provider == null || !provider.isReadable()) return null;

		// By the contract of WaveDataProvider.get(int), only a resampled result belongs to the caller
		boolean resampled = provider.getSampleRate() != getSampleRate();
		WaveData data;
		try {
			data = provider.get(getSampleRate());
		} catch (UncheckedIOException e) {
			warn("Could not read " + provider.getKey(), e);
			return null;
		}

		if (data == null) return null;

		try {
			return forClip(data);
		} finally {
			if (resampled) data.destroy();
		}
	}

	/**
	 * Describes an arbitrary clip for use as a similarity query against items this factory has
	 * analysed: the clip's features are computed with the current
	 * {@link #getFeatureProvider() feature provider}, on the same path and with the same short-clip
	 * padding as {@link #forExisting(WaveDetails)}, so they compare with stored features exactly as
	 * two stored items compare.
	 *
	 * <p>Only the features are computed. The result has no identifier, keeps no reference to the
	 * clip's samples, and carries no frequency data, tags, key or tempo, so describing a clip costs
	 * one feature pass. It is meant to be passed to a similarity search and then dropped; nothing
	 * here records it anywhere, and a search that scores an item without an identifier does not
	 * store the score on the items it was compared with.</p>
	 *
	 * @param clip the clip, at this factory's {@link #getSampleRate() sample rate}; owned by the
	 *             caller, which may release it once this returns
	 * @return the query details, with the current model's features active
	 * @throws IllegalStateException    if this factory has no feature provider
	 * @throws IllegalArgumentException if the clip is not at this factory's sample rate
	 */
	public WaveDetails forClip(WaveData clip) {
		requireFeatureProvider();

		if (clip.getSampleRate() != getSampleRate()) {
			throw new IllegalArgumentException("The clip is at " + clip.getSampleRate()
					+ " Hz but this factory analyses audio at " + getSampleRate() + " Hz");
		}

		WaveDetails details = new WaveDetails(null, clip.getSampleRate());
		details.setChannelCount(clip.getChannelCount());
		details.setFrameCount(clip.getFrameCount());
		putCurrentFeatures(details, clip);
		return details;
	}

	/**
	 * Checks that this factory can describe a clip, which both {@code forClip} overloads do before
	 * looking at their input, so a missing feature provider is reported the same way for any clip.
	 *
	 * @throws IllegalStateException if this factory has no feature provider
	 */
	private void requireFeatureProvider() {
		if (featureProvider == null) {
			throw new IllegalStateException("A feature provider is required to describe a clip");
		}
	}

	/**
	 * Estimates the musical key and tempo of a sample on the analysis pass, when an estimator is set.
	 * Each attribute is estimated only when its stored estimator version differs from the estimator's
	 * current version and no user value is present; the computed slot and the stored version advance
	 * together. A {@code null} estimate&mdash;no key or no tempo found&mdash;is recorded as the absence
	 * of the value together with the current version, so "analysed, none found" is not re-estimated at
	 * every launch. The two versions are tracked per attribute so that a key override with a computed
	 * tempo, or the reverse, cannot mark the un-estimated attribute as current. An estimate is written
	 * only if the attribute's correction revision is unchanged since before the estimator ran
	 * ({@link WaveDetails#setEstimatedKey}); a library with no store shares this record with a
	 * person's corrections, and a correction set and removed meanwhile asked for a fresh estimate.
	 *
	 * @param existing the record to populate
	 * @param data     the audio the estimators analyse
	 */
	private void estimateKeyAndTempo(WaveDetails existing, WaveData data) {
		// Each revision is read before the check, so a correction changed while the estimator
		// runs (even set and removed again) discards the estimate instead of marking it current
		int keyRevision = existing.getKeyCorrectionRevision();
		if (!isKeyCurrent(existing)) {
			existing.setEstimatedKey(keyEstimator.estimate(data), keyEstimator.getVersion(), keyRevision);
		}

		int tempoRevision = existing.getTempoCorrectionRevision();
		if (!isTempoCurrent(existing)) {
			existing.setEstimatedTempo(tempoEstimator.estimate(data), tempoEstimator.getVersion(), tempoRevision);
		}
	}

	/**
	 * Returns whether a record's computed key is current for this factory: there is no key estimator,
	 * the key is a user correction (never estimated), or the record's stored
	 * {@link WaveDetails#getKeyEstimatorVersion() key estimator version} matches the configured
	 * estimator's {@link KeyEstimator#getVersion() version}. A record that is not current is
	 * (re-)estimated by {@link #estimateKeyAndTempo} and is not {@link #isComplete complete}, so a
	 * version change re-queues it for the cheap key estimation alone.
	 *
	 * @param details the record to test
	 * @return true if no key estimation is owed
	 */
	private boolean isKeyCurrent(WaveDetails details) {
		return keyEstimator == null || details.isKeyUserSet()
				|| keyEstimator.getVersion().equals(details.getKeyEstimatorVersion());
	}

	/**
	 * Returns whether a record's computed tempo is current for this factory: the tempo counterpart of
	 * {@link #isKeyCurrent(WaveDetails)}.
	 *
	 * @param details the record to test
	 * @return true if no tempo estimation is owed
	 */
	private boolean isTempoCurrent(WaveDetails details) {
		return tempoEstimator == null || details.isTempoUserSet()
				|| tempoEstimator.getVersion().equals(details.getTempoEstimatorVersion());
	}

	/**
	 * Returns the identifier of the model this factory's feature provider produces, or {@code null}
	 * if no feature provider is configured. This is the feature-model field of both the completeness
	 * decision and the validation key.
	 *
	 * @return the current feature model identifier, or {@code null}
	 */
	public String currentModelIdentifier() {
		return featureProvider == null ? null : featureProvider.getModelIdentifier();
	}

	/**
	 * Returns the {@code (tagging model, vocabulary version)} key this factory's tag provider writes,
	 * or {@code null} if no tag provider is configured. This is the tag field of the completeness
	 * decision and the validation key.
	 *
	 * @return the current tag version, or {@code null}
	 */
	public TagModelVersion currentTagVersion() {
		return tagProvider == null ? null : tagProvider.getTagVersion();
	}

	/**
	 * Returns {@link #currentTagVersion()} in its {@link TagValidationKeys#tagVersionString serialized}
	 * form, the value a library persists in its validated marker.
	 *
	 * @return the serialized current tag version, or {@code null} if no tag provider is configured
	 */
	public String currentTagVersionString() {
		return TagValidationKeys.tagVersionString(currentTagVersion());
	}

	/**
	 * Returns the version of the configured key estimator, or {@code null} when key estimation is off.
	 * This is the key-estimator field of the completeness decision and the validation key, and the
	 * value a library persists in its validated marker so a relaunch recognises an unchanged estimator.
	 *
	 * @return the current key-estimator version, or {@code null}
	 */
	public String currentKeyEstimatorVersion() {
		return keyEstimator == null ? null : keyEstimator.getVersion();
	}

	/**
	 * Returns the version of the configured tempo estimator, or {@code null} when tempo estimation is
	 * off; the tempo counterpart of {@link #currentKeyEstimatorVersion()}.
	 *
	 * @return the current tempo-estimator version, or {@code null}
	 */
	public String currentTempoEstimatorVersion() {
		return tempoEstimator == null ? null : tempoEstimator.getVersion();
	}

	/**
	 * Returns the configured version of one {@link AnalysisKind}: the feature model identifier, the
	 * serialized tag version, or the key or tempo estimator version.
	 *
	 * @param kind the analysis kind
	 * @return the current version of that kind, or {@code null} when it is not configured
	 */
	public String currentVersion(AnalysisKind kind) {
		return switch (kind) {
			case FEATURES -> currentModelIdentifier();
			case TAGS -> currentTagVersionString();
			case KEY -> currentKeyEstimatorVersion();
			case TEMPO -> currentTempoEstimatorVersion();
		};
	}

	/**
	 * Returns whether a record holds every analysis this factory would compute, all current: frequency
	 * data in the current {@link WaveDetails#isFrequencyLayoutCurrent() layout} (single-channel
	 * data from an older analysis version still counts as complete here, and is recomputed when
	 * {@link #forExisting(WaveDetails)} next analyses the record); feature data for the
	 * current feature model (or, with no feature provider, current-version tags or a configured
	 * estimator, falling back to any feature data only when no feature provider, tag provider or
	 * estimator is configured); current-version tags
	 * when a tag provider is configured; and a computed key and tempo at the configured estimators'
	 * versions (an un-estimated or older-version attribute that is not a user correction is not
	 * current). A record that is not complete is recomputed by {@link #forExisting(WaveDetails)} and is
	 * dropped from a library's complete set, so each analysis kind&mdash;including a newly configured or
	 * version-bumped estimator&mdash;re-queues the records that lack it without redoing the analysis
	 * they already hold.
	 *
	 * <p>This is the single completeness decision the library delegates to, so adding an analysis kind
	 * registers it here rather than in the library.</p>
	 *
	 * <p>Single-channel frequency data is judged by its layout, not by
	 * {@link WaveDetails#isFrequencyDataCurrent()}: making an older analysis version incomplete
	 * would re-queue every mono record of every library for a fresh transform on upgrade. Until
	 * that trade-off is decided, a version bump makes a store's validation marker stale without
	 * re-queuing such records, so they are repaired only when something else re-analyses them.</p>
	 *
	 * @param details the record to test, or {@code null}
	 * @return true if the record is complete and current for this factory's configuration
	 */
	public boolean isComplete(WaveDetails details) {
		if (details == null || details.getFreqData() == null || !details.isFrequencyLayoutCurrent()) {
			return false;
		}

		String modelId = currentModelIdentifier();
		TagModelVersion tagVersion = currentTagVersion();

		boolean analysisConfigured = tagVersion != null || keyEstimator != null || tempoEstimator != null;
		boolean featuresComplete = modelId != null ? details.getFeatures(modelId) != null
				: analysisConfigured || details.getFeatureData() != null;
		if (!featuresComplete) return false;

		if (tagVersion != null && details.getTags(tagVersion) == null) return false;

		return isKeyCurrent(details) && isTempoCurrent(details);
	}

	/**
	 * Composes the validation key for this factory's current configuration: the feature model, the
	 * serialized tag version and the key- and tempo-estimator versions. A library marks its complete
	 * set valid under this key; a relaunch whose key matches skips the completeness scan, and a change
	 * to any field (a new feature model, tag version, or estimator) re-opens it. Returns {@code null}
	 * only when the factory has no feature provider, tag provider or estimator, exactly as a
	 * {@code null} model left the set unchecked before tags and estimators participated.
	 *
	 * @return the validation key, or {@code null} when no analysis kind is configured
	 */
	public String validationKey() {
		return TagValidationKeys.validationKey(currentModelIdentifier(), currentTagVersionString(),
				currentKeyEstimatorVersion(), currentTempoEstimatorVersion());
	}

	/**
	 * Computes the similarity of two audio samples from their features, over the frames of
	 * the shorter of the two. Samples whose features have different numbers of bins cannot be
	 * compared, nor can a sample without features unless frequency data is used in their place
	 * ({@link #enableFreqSimilarity}).
	 *
	 * @param a the first sample
	 * @param b the second sample
	 * @return the similarity, or {@code -Double.MAX_VALUE} if the samples cannot be compared
	 */
	public double similarity(WaveDetails a, WaveDetails b) {
		PackedCollection dataA = a.getFeatureData();
		PackedCollection dataB = b.getFeatureData();

		if (dataA != null && dataB != null) {
			if (dataA.getShape().length(1) != dataB.getShape().length(1)) return -Double.MAX_VALUE;

			int frames = Math.min(dataA.getShape().length(0), dataB.getShape().length(0));
			return featureSimilarity(a, List.of(b), frames)[0];
		} else if (enableFreqSimilarity && a.getFreqData() != null && b.getFreqData() != null) {
			return -WaveDetails.differenceSimilarity(a.getFreqData(0), b.getFreqData(0));
		} else {
			return -Double.MAX_VALUE;
		}
	}

	/**
	 * Computes the similarity of a query and each of the given targets from the leading frames
	 * of their features, in one evaluation: the query, repeated for every target, is compared
	 * frame by frame with the concatenation of the targets. The query and every target have
	 * features of the same number of bins and at least the given number of frames.
	 *
	 * @param query   the query
	 * @param targets the targets
	 * @param frames  the number of frames of each pair to compare
	 * @return the similarity of each target, in order
	 */
	private double[] featureSimilarity(WaveDetails query, List<WaveDetails> targets, int frames) {
		int bins = query.getFeatureData().getShape().length(1);
		TraversalPolicy item = shape(frames, bins);

		Producer<PackedCollection>[] features = targets.stream()
				.map(target -> cp(target.getFeatureData().range(item)))
				.toArray(Producer[]::new);
		Producer<PackedCollection> queries = repeat(targets.size(), cp(query.getFeatureData().range(item)))
				.reshape(shape(targets.size() * frames, bins));
		double[] cosines = frameCosines(queries, concat(0, features));

		double[] scores = new double[targets.size()];
		for (int i = 0; i < scores.length; i++) {
			scores[i] = soundingSimilarity(cosines, i * frames, frames,
					query.getValidFeatureFrameCount(), targets.get(i).getValidFeatureFrameCount());
		}
		return scores;
	}

	/**
	 * Computes the cosine similarity of each pair of corresponding frames of two feature
	 * tensors: element {@code i} of the result is the cosine of row {@code i} of {@code a}
	 * and row {@code i} of {@code b}, as defined by
	 * {@link org.almostrealism.collect.ArithmeticFeatures#cosineSimilarity(int, Producer, Producer)}.
	 * A caller that stacks many pairs into one tensor pays for one evaluation.
	 *
	 * @param a      the first tensor, holding exactly {@code frames * bins} values laid out
	 *               as {@code [frames, bins]}; to compare the leading frames of a longer
	 *               tensor, pass a {@link PackedCollection#range range} view of them
	 * @param b      the second tensor, laid out like {@code a}
	 * @param frames the number of frames (rows) to compare
	 * @param bins   the number of values in each frame
	 * @return the {@code frames} per-frame cosines; a frame that is zero in either tensor
	 *         has no direction and yields 0
	 */
	public static double[] frameCosines(PackedCollection a, PackedCollection b, int frames, int bins) {
		TraversalPolicy shape = new TraversalPolicy(frames, bins);
		return frameCosines(Ops.o().cp(a.reshape(shape)), Ops.o().cp(b.reshape(shape)));
	}

	/**
	 * Evaluates the cosine similarity of each pair of corresponding frames of two feature
	 * tensors, for scoring by the host.
	 *
	 * @param a the first tensor, {@code [frames, bins]}
	 * @param b the second tensor, of the same shape
	 * @return the per-frame cosines
	 */
	private static double[] frameCosines(Producer<PackedCollection> a, Producer<PackedCollection> b) {
		try (PackedCollection result = Ops.o().cosineSimilarity(1, a, b).evaluate()) {
			return result.doubleStream().toArray();
		}
	}

	/**
	 * Computes the similarity between a query and each of multiple targets, as
	 * {@link #similarity(WaveDetails, WaveDetails)} defines it. {@link #SIMILARITY_BATCH_SIZE}
	 * targets at a time are compared with the query in one evaluation, which reduces the
	 * launch overhead of each comparison.
	 *
	 * <p>The targets compared together are those with the query's number of bins and at least its
	 * number of frames, so every evaluation has the same shape. The targets that do not
	 * fill a batch, and any that are shorter than the query, are compared one at a time.
	 * Whatever way a target is compared, its score does not depend on the other targets.</p>
	 *
	 * @param query   the query WaveDetails
	 * @param targets list of target WaveDetails to compare against
	 * @return array of similarity scores, one per target, in the same order, holding
	 *         {@code -Double.MAX_VALUE} for each target that cannot be compared with the query
	 */
	public double[] batchSimilarity(WaveDetails query, List<WaveDetails> targets) {
		double[] results = new double[targets.size()];
		List<Integer> batch = new ArrayList<>();

		for (int i = 0; i < results.length; i++) {
			if (coversFrames(targets.get(i), query)) {
				batch.add(i);
			} else {
				results[i] = similarity(query, targets.get(i));
			}

			if (batch.size() == SIMILARITY_BATCH_SIZE) {
				double[] scores = featureSimilarity(query, batch.stream().map(targets::get).toList(),
						query.getFeatureData().getShape().length(0));
				for (int b = 0; b < scores.length; b++) results[batch.get(b)] = scores[b];
				batch.clear();
			}
		}

		for (int i : batch) results[i] = similarity(query, targets.get(i));
		return results;
	}

	/**
	 * Returns whether an item has features to compare with every feature frame of a query.
	 *
	 * @param item  the item
	 * @param query the query
	 * @return {@code true} if both have features of the same number of bins and the item has at
	 *         least as many frames as the query
	 */
	private static boolean coversFrames(WaveDetails item, WaveDetails query) {
		PackedCollection queryData = query.getFeatureData();
		PackedCollection data = item.getFeatureData();
		return queryData != null && data != null
				&& data.getShape().length(1) == queryData.getShape().length(1)
				&& data.getShape().length(0) >= queryData.getShape().length(0);
	}

	/**
	 * Summarizes the per-frame cosine similarities of two items as the mean over
	 * the frames in which either item is sounding, where a frame in which only
	 * one of them is sounding counts as zero similarity. Outliers are removed
	 * with a {@link #trimmedMean trimmed mean} over the frames in which both are
	 * sounding; the one-sided frames are never trimmed, so each of them always
	 * lowers the result.
	 *
	 * <p>Features are computed over a fixed-length clip, so the frames after a
	 * sound ends hold the features of its silent padding rather than of the
	 * sound. Those padding features are not neutral: they are close to the
	 * features of any quiet or decaying frame, so comparing them with the frames
	 * of a longer sound measures nothing about either sound. A short hit and a
	 * drum loop share only the hit's few frames; counting the loop's remaining
	 * frames against the hit's padding made a hit score close to a loop (and a
	 * loop close to every hit). Counting those frames as zero instead makes two
	 * sounds similar only for as long as both are sounding.</p>
	 *
	 * @param cosines per-frame cosine similarities
	 * @param offset  index of the pair's first frame in {@code cosines}
	 * @param frames  number of frames compared for the pair
	 * @param validA  number of sounding frames of the first item
	 * @param validB  number of sounding frames of the second item
	 * @return the similarity of the pair
	 */
	private static double soundingSimilarity(double[] cosines, int offset, int frames, int validA, int validB) {
		int sounding = Math.min(Math.max(validA, validB), frames);
		int shared = Math.min(Math.min(validA, validB), sounding);
		if (sounding == 0) return -1.0;
		if (shared == 0) return 0.0;

		// Outlier trimming applies to the shared frames only, so that the
		// one-sided frames are never trimmed away and each one counts as zero
		double[] values = new double[shared];
		System.arraycopy(cosines, offset, values, 0, shared);
		return trimmedMean(values) * shared / sounding;
	}

	/**
	 * Computes trimmed mean of per-frame similarity values, removing
	 * the bottom 10% and top 2 values to reduce outlier effects.
	 *
	 * @param values the per-frame similarities
	 * @return the trimmed mean, or {@code -1} when there are no values
	 */
	public static double trimmedMean(double[] values) {
		if (values.length == 0) return -1.0;

		int skip = 0;
		int total = values.length;
		if (total > 10) {
			skip = (int) (values.length * 0.1);
			total = total - skip - 2;
		}

		return DoubleStream.of(values).sorted().skip(skip).limit(total).average().orElseThrow();
	}

	/**
	 * Aggregates a raw pooled FFT result into scaled frequency bins and stores them in the output.
	 *
	 * <p>A final window that the FFT does not fill is copied into a scratch buffer this
	 * factory reuses; the buffer is cleared first, so the unfilled part is silence and the
	 * result depends only on this sample, never on the sample analysed before it.</p>
	 *
	 * @param fft    raw FFT data from {@link WaveData#fft(int, boolean)}, shape (timeSlices, poolBins, 1)
	 * @param output destination collection with shape (count, freqBins, 1)
	 * @return the output collection
	 */
	protected PackedCollection processFft(PackedCollection fft, PackedCollection output) {
		if (fft.getShape().length(0) < 1) {
			throw new IllegalArgumentException();
		}

		int count = output.getShape().length(0);
		TraversalPolicy inShape = shape(scaleTime, WaveData.FFT_POOL_BINS);

		for (int i = 0; i < count; i++) {
			PackedCollection in;

			if (fft.getMemLength() < (i + 1) * inShape.getTotalSize()) {
				buffer.clear();
				buffer.setFrom(0, fft, i * inShape.getTotalSize(), fft.getMemLength() - i * inShape.getTotalSize());
				in = buffer;
			} else {
				in = fft.range(inShape, i * inShape.getTotalSize());
			}

			PackedCollection out = output.range(shape(freqBins, 1), i * freqBins);
			sum.into(out.traverseEach()).evaluate(in.traverseEach());
		}

		return output;
	}

	/**
	 * Returns the shared default factory, creating it at the default output sample rate if needed.
	 *
	 * @return the default WaveDetailsFactory instance
	 */
	public static WaveDetailsFactory getDefault() {
		if (defaultFactory == null) {
			defaultFactory = new WaveDetailsFactory(OutputLine.sampleRate);
		}

		return defaultFactory;
	}
}
