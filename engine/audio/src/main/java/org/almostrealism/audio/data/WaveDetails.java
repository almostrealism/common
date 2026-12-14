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
import io.almostrealism.relation.Node;
import org.almostrealism.CodeFeatures;
import org.almostrealism.Ops;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Comprehensive metadata and analysis results for an audio sample.
 *
 * <p>WaveDetails stores both basic audio metadata (sample rate, channels, frame count)
 * and computed analysis data including FFT frequency bins and extracted features.
 * It also maintains similarity scores to other audio samples in a library.</p>
 *
 * <h2>Stored Information</h2>
 * <ul>
 *   <li><b>Basic metadata</b>: Sample rate, channel count, frame count, duration</li>
 *   <li><b>Frequency data</b>: FFT results with configurable bin count and time resolution</li>
 *   <li><b>Feature data</b>: Extracted features for similarity comparison</li>
 *   <li><b>Similarities</b>: Computed similarity scores to other samples</li>
 *   <li><b>Tags</b>: Labels assigned by tagging models, keyed by
 *       {@link TagModelVersion} (see {@link WaveTags})</li>
 * </ul>
 *
 * <h2>Persistence</h2>
 * <p>WaveDetails can be marked as persistent to prevent cleanup when the associated
 * audio file is no longer present in the library's file tree.</p>
 *
 * @see WaveDetailsFactory
 * @see org.almostrealism.audio.AudioLibrary
 */
public class WaveDetails implements CodeFeatures, Node {
	/** When true, similarity scores are normalized to [0,1] range by the maximum possible difference. */
	public static boolean enableNormalizeSimilarity = false;

	/**
	 * The current version of {@link #getFreqData() frequency data}: how it is laid out and
	 * how it is computed from the audio. A change to either increments it, so stored data
	 * from an older version is recognised and recomputed.
	 *
	 * <ul>
	 *   <li>Version 1 analyses each channel into its own {@code [frames][bins]} block;
	 *       data written before it may have every channel after the first written over the
	 *       first channel's block.</li>
	 *   <li>Version 2 treats the unfilled part of a partial final analysis window, and of
	 *       a partial final pooling batch, as silence; data written before it could carry
	 *       the spectrum of the previously analysed sample, or of an earlier part of the
	 *       same clip, into its final frame.</li>
	 * </ul>
	 *
	 * <p>{@link #isFrequencyLayoutCurrent()} applies the version to multi-channel data only,
	 * and is what makes a record incomplete; {@link #isFrequencyDataCurrent()} applies it to
	 * every record, and is what makes the analysis recompute frequency data it is given.</p>
	 */
	public static final int FREQUENCY_LAYOUT_VERSION = 2;

	/** Cache of compiled difference-magnitude evaluables, keyed by bin count. */
	private static final Map<Integer, Evaluable<PackedCollection>> differenceCalc = new HashMap<>();

	/** Unique identifier for this audio sample, typically a file path or URI. */
	private final String identifier;

	/** Sample rate of the audio data in Hz. */
	private int sampleRate;
	/** Number of audio channels. */
	private int channelCount;
	/** Number of audio frames. */
	private int frameCount;
	/** Raw audio sample data. */
	private PackedCollection data;
	/** True if this sample contains only silence. */
	private boolean silent;
	/** True if this entry should persist even when the source file is absent. */
	private boolean persistent;

	/** Sample rate used during frequency analysis. */
	private double freqSampleRate;
	/** Number of channels in the frequency data. */
	private int freqChannelCount;
	/** Number of frequency bins per FFT frame. */
	private int freqBinCount;
	/** Number of FFT frames in the frequency data. */
	private int freqFrameCount;
	/** FFT frequency data, shaped [channels][frames][bins]. */
	private PackedCollection freqData;
	/**
	 * The layout the frequency data was written in; {@code 0} for data written before
	 * the layout was recorded. See {@link #FREQUENCY_LAYOUT_VERSION}.
	 */
	private int freqLayoutVersion;

	/**
	 * Sample rate used during feature extraction, for the legacy unkeyed slot.
	 * See {@link #getFeatureData()} for how the legacy slot relates to the
	 * model-keyed feature sets.
	 */
	private double featureSampleRate;
	/** Number of channels in the legacy unkeyed feature data. */
	private int featureChannelCount;
	/** Number of feature bins per feature frame in the legacy unkeyed slot. */
	private int featureBinCount;
	/** Number of feature frames in the legacy unkeyed slot. */
	private int featureFrameCount;
	/** Legacy unkeyed feature data, shaped [frames][bins], with no model provenance. */
	private PackedCollection featureData;

	/** Legacy unkeyed similarity scores to other samples, keyed by their identifiers. */
	private Map<String, Double> similarities;

	/**
	 * Feature analyses keyed by the identifier of the model that produced them.
	 * This is the provenance-aware storage: features from a new model sit here
	 * beside features from an old one, each carrying the similarities derived
	 * from it, so switching models neither corrupts nor is blocked by existing
	 * data. The {@link #featureData}/{@code feature*}/{@link #similarities}
	 * fields above remain as the <em>legacy unkeyed slot</em> — the data an
	 * older application wrote with no provenance.
	 */
	private final Map<String, WaveFeatures> featureSets = new HashMap<>();

	/**
	 * Tag sets keyed by the (tagging model, vocabulary version) that produced
	 * them, so tags from a new model or vocabulary revision sit beside older
	 * ones until they are deliberately cleaned up.
	 */
	private final Map<TagModelVersion, WaveTags> tagSets = new HashMap<>();

	/**
	 * Identifier of the model whose features the no-argument accessors read, set
	 * by the library when it resolves or computes this item for the configured
	 * provider. When {@code null}, the no-argument accessors read the single
	 * keyed feature set if exactly one is present, and otherwise fall back to the
	 * legacy unkeyed slot.
	 */
	private String activeModelIdentifier;

	/**
	 * Persistent sort rank for ordering this sample within the library tree.
	 * {@code null} when the sample has not yet been ranked. A {@link Double}
	 * (rather than a primitive) so a new item can be inserted between two
	 * existing ranks by averaging, without renumbering, and so that an
	 * unranked sample is distinguishable from one ranked at {@code 0.0}.
	 */
	private Double rank;

	/**
	 * Guards every change to the instrument, key and tempo slots, their estimator versions and
	 * correction revisions. A library without a store hands the same instance to an analysis job
	 * (which writes computed slots) and to a person's correction (which writes override slots);
	 * each change replaces an immutable {@link OverridableValue}, so without this lock one of two
	 * concurrent read-modify-writes of the same slot would be lost.
	 */
	private final Object slots = new Object();

	/** Instrument/type classification: computed and user-override slots. */
	private volatile OverridableValue<InstrumentClassification> instrument = OverridableValue.empty();

	/** Musical key: computed and user-override slots. */
	private volatile OverridableValue<MusicalKey> key = OverridableValue.empty();

	/** Tempo: computed and user-override slots. */
	private volatile OverridableValue<Tempo> tempo = OverridableValue.empty();

	/** The key estimator version the computed key was produced under; empty when never estimated. */
	private volatile String keyEstimatorVersion = "";

	/** The tempo estimator version the computed tempo was produced under; empty when never estimated. */
	private volatile String tempoEstimatorVersion = "";

	/** Counts changes to the key correction (set, explicit none or removed); see {@link #copyUserFieldsFrom}. */
	private volatile int keyCorrectionRevision;

	/** Counts changes to the tempo correction (set, explicit none or removed); see {@link #copyUserFieldsFrom}. */
	private volatile int tempoCorrectionRevision;

	/** Where this sample came from, as recorded by the importer; {@code null} when unknown. */
	private SampleOrigin origin;

	/** Creates a WaveDetails with no identifier and unknown sample rate. */
	public WaveDetails() {
		this(null);
	}

	/**
	 * Creates a WaveDetails with the given identifier and unknown sample rate.
	 *
	 * @param identifier the unique identifier for this audio sample
	 */
	public WaveDetails(String identifier) {
		this(identifier, -1);
	}

	/**
	 * Creates a WaveDetails with the given identifier and sample rate.
	 *
	 * @param identifier the unique identifier for this audio sample
	 * @param sampleRate the sample rate in Hz, or -1 if unknown
	 */
	public WaveDetails(String identifier, int sampleRate) {
		this.identifier = identifier;
		this.sampleRate = sampleRate;
		this.similarities = new HashMap<>();
	}

	/**
	 * Returns the unique identifier for this audio sample.
	 *
	 * @return the identifier, typically a file path or URI
	 */
	public String getIdentifier() {
		return identifier;
	}

	/**
	 * Returns the sample rate of the audio data.
	 *
	 * @return the sample rate in Hz, or -1 if unknown
	 */
	public int getSampleRate() {
		return sampleRate;
	}

	/**
	 * Sets the sample rate of the audio data.
	 *
	 * @param sampleRate the sample rate in Hz
	 */
	public void setSampleRate(int sampleRate) {
		this.sampleRate = sampleRate;
	}

	/**
	 * Returns the number of audio channels.
	 *
	 * @return the channel count
	 */
	public int getChannelCount() {
		return channelCount;
	}

	/**
	 * Sets the number of audio channels.
	 *
	 * @param channelCount the channel count
	 */
	public void setChannelCount(int channelCount) {
		this.channelCount = channelCount;
	}

	/**
	 * Returns the number of audio frames.
	 *
	 * @return the frame count
	 */
	public int getFrameCount() {
		return frameCount;
	}

	/**
	 * Sets the number of audio frames.
	 *
	 * @param frameCount the frame count
	 */
	public void setFrameCount(int frameCount) {
		this.frameCount = frameCount;
	}

	/**
	 * Returns the raw audio sample data.
	 *
	 * @return the audio data as a PackedCollection
	 */
	public PackedCollection getData() {
		return data;
	}

	/**
	 * Sets the raw audio sample data.
	 *
	 * @param data the audio data
	 */
	public void setData(PackedCollection data) {
		this.data = data;
	}

	/**
	 * Releases the raw audio sample data, leaving the derived frequency and
	 * feature data intact.
	 *
	 * <p>Raw samples are by far the largest thing a WaveDetails carries, and
	 * unlike the frequency and feature data they are not derived from anything:
	 * the audio file they were read from is an equivalent copy. A WaveDetails
	 * that was loaded to be <em>read</em> — for display, for its metadata, for
	 * its analysis — can therefore drop them immediately and recover them from
	 * that file if they are ever wanted again.</p>
	 *
	 * <p>The memory is destroyed rather than left for the collector. A
	 * collection deserialized from a message commonly refers directly into that
	 * message rather than copying out of it, so dropping the reference alone
	 * keeps the whole parsed message alive until finalization runs.</p>
	 *
	 * <p>Call this only on a WaveDetails that is not shared with anything else.
	 * Afterwards {@link #getData()} is {@code null}, and any collection it
	 * previously returned can no longer be read.</p>
	 */
	public void releaseData() {
		if (data == null) return;

		data.destroy();
		data = null;
	}

	/**
	 * Releases the native memory backing the frequency data, if any, and clears
	 * the reference.
	 *
	 * <p>The frequency {@link PackedCollection} is potentially GPU-resident, and
	 * dropping the Java reference alone leaves that memory held until the collector
	 * runs a finalizer — the same reason {@link #releaseData()} destroys the raw
	 * samples rather than nulling them. This is the deterministic release to use
	 * before replacing the frequency data with a freshly computed buffer, so the
	 * superseded one does not leak.</p>
	 *
	 * <p>Call this only on a WaveDetails whose frequency data is not shared with
	 * anything else. Afterwards {@link #getFreqData()} is {@code null}, and any
	 * collection it previously returned can no longer be read.</p>
	 */
	public void releaseFreqData() {
		if (freqData == null) return;

		freqData.destroy();
		freqData = null;
	}

	/**
	 * Releases the native memory backing every feature tensor this item holds —
	 * the legacy unkeyed slot and each model-keyed {@link WaveFeatures} — while
	 * leaving the feature metadata and the derived similarity maps intact.
	 *
	 * <p>Feature data decoded from a message is a potentially GPU-resident
	 * {@link PackedCollection} deferred over that message, so dropping the Java
	 * reference alone keeps the whole parsed message on the heap until a
	 * finalizer runs — the same reason {@link #releaseData()} and
	 * {@link #releaseFreqData()} destroy their collections rather than nulling
	 * them. A reader that has already consumed the feature data (for example by
	 * pooling it into an embedding) can call this to drop that weight
	 * immediately, keeping only the lightweight identifier and similarity map it
	 * still needs.</p>
	 *
	 * <p>Call this only on a WaveDetails whose feature data is not shared with
	 * anything else. Afterwards the feature tensors must not be read again:
	 * {@link #getFeatureData()} and {@link #meanPooledEmbedding()} are no longer
	 * valid, though {@link #getSimilarities()} and the feature metadata remain.</p>
	 */
	public void releaseFeatureData() {
		if (featureData != null) {
			featureData.destroy();
			featureData = null;
		}

		for (WaveFeatures features : featureSets.values()) {
			features.destroy();
		}
	}

	/**
	 * Releases every large tensor this item holds — the raw samples, the
	 * frequency data, and all feature data — keeping only the lightweight
	 * identifier, metadata, and similarity maps. This is the composite of
	 * {@link #releaseData()}, {@link #releaseFreqData()} and
	 * {@link #releaseFeatureData()} for a reader that has finished with the
	 * numeric data of an item but still needs it as a graph node.
	 *
	 * <p>Call this only on a WaveDetails that is not shared with anything else.
	 * Afterwards the raw, frequency, and feature tensors must not be read again;
	 * {@link #getSimilarities()} and the metadata accessors remain valid.</p>
	 */
	public void releaseAllData() {
		releaseData();
		releaseFreqData();
		releaseFeatureData();
	}

	/**
	 * Returns whether this sample contains only silence.
	 *
	 * @return true if silent
	 */
	public boolean isSilent() { return silent; }

	/**
	 * Sets whether this sample contains only silence.
	 *
	 * @param silent true to mark as silent
	 */
	public void setSilent(boolean silent) { this.silent = silent; }

	/**
	 * Returns whether this entry should persist even when the source file is absent.
	 *
	 * @return true if persistent
	 */
	public boolean isPersistent() { return persistent; }

	/**
	 * Sets whether this entry should persist even when the source file is absent.
	 *
	 * @param persistent true to mark as persistent
	 */
	public void setPersistent(boolean persistent) {
		this.persistent = persistent;
	}

	/**
	 * Returns the sample rate used during frequency analysis.
	 *
	 * @return the frequency analysis sample rate
	 */
	public double getFreqSampleRate() {
		return freqSampleRate;
	}

	/**
	 * Sets the sample rate used during frequency analysis.
	 *
	 * @param freqSampleRate the frequency analysis sample rate
	 */
	public void setFreqSampleRate(double freqSampleRate) {
		this.freqSampleRate = freqSampleRate;
	}

	/**
	 * Returns the number of channels in the frequency data.
	 *
	 * @return the frequency channel count
	 */
	public int getFreqChannelCount() {
		return freqChannelCount;
	}

	/**
	 * Sets the number of channels in the frequency data.
	 *
	 * @param freqChannelCount the frequency channel count
	 */
	public void setFreqChannelCount(int freqChannelCount) {
		this.freqChannelCount = freqChannelCount;
	}

	/**
	 * Returns the number of frequency bins per FFT frame.
	 *
	 * @return the frequency bin count
	 */
	public int getFreqBinCount() {
		return freqBinCount;
	}

	/**
	 * Sets the number of frequency bins per FFT frame.
	 *
	 * @param freqBinCount the frequency bin count
	 */
	public void setFreqBinCount(int freqBinCount) {
		this.freqBinCount = freqBinCount;
	}

	/**
	 * Returns the number of FFT frames in the frequency data.
	 *
	 * @return the frequency frame count
	 */
	public int getFreqFrameCount() {
		return freqFrameCount;
	}

	/**
	 * Sets the number of FFT frames in the frequency data.
	 *
	 * @param freqFrameCount the frequency frame count
	 */
	public void setFreqFrameCount(int freqFrameCount) {
		this.freqFrameCount = freqFrameCount;
	}

	/**
	 * Returns the layout the frequency data was written in: {@code 0} when it was written
	 * before the layout was recorded, otherwise the {@link #FREQUENCY_LAYOUT_VERSION} that
	 * was current when it was computed.
	 *
	 * @return the frequency layout version
	 */
	public int getFreqLayoutVersion() {
		return freqLayoutVersion;
	}

	/**
	 * Sets the layout the frequency data was written in.
	 *
	 * @param freqLayoutVersion the frequency layout version
	 */
	public void setFreqLayoutVersion(int freqLayoutVersion) {
		this.freqLayoutVersion = freqLayoutVersion;
	}

	/**
	 * Returns whether the frequency data is in the current layout, so it can be trusted.
	 * Data with a single channel has only ever had one layout. Multi-channel data is
	 * current only when its layout version equals the {@link #FREQUENCY_LAYOUT_VERSION}
	 * this build understands: data in an older layout may have every channel after the
	 * first written over the first channel's block, and data in an unknown newer layout
	 * cannot be read by this build either, so both are recomputed rather than trusted.
	 *
	 * @return {@code true} when the frequency data can be trusted as laid out
	 */
	public boolean isFrequencyLayoutCurrent() {
		return freqChannelCount <= 1 || freqLayoutVersion == FREQUENCY_LAYOUT_VERSION;
	}

	/**
	 * Returns whether the frequency data was computed by the current analysis, so it can be
	 * trusted whatever its channel count: its recorded version equals the
	 * {@link #FREQUENCY_LAYOUT_VERSION} this build writes. Unlike
	 * {@link #isFrequencyLayoutCurrent()}, single-channel data from an older version is not
	 * current, because a change to how frequency data is computed affects every record.
	 *
	 * @return {@code true} when the frequency data matches the current analysis
	 */
	public boolean isFrequencyDataCurrent() {
		return freqLayoutVersion == FREQUENCY_LAYOUT_VERSION;
	}

	/**
	 * Returns the full FFT frequency data for all channels.
	 *
	 * @return the frequency data as a PackedCollection
	 */
	public PackedCollection getFreqData() {
		return freqData;
	}

	/**
	 * Returns the FFT frequency data for a single channel.
	 *
	 * @param channel the channel index
	 * @return the frequency data slice for the given channel, shaped [frames][bins]
	 */
	public PackedCollection getFreqData(int channel) {
		return getFreqData().get(channel, shape(getFreqFrameCount(), getFreqBinCount(), 1));
	}

	/**
	 * Sets the FFT frequency data for all channels.
	 *
	 * @param freqData the frequency data
	 */
	public void setFreqData(PackedCollection freqData) {
		this.freqData = freqData;
	}

	/**
	 * Returns the feature set the no-argument feature accessors read, or
	 * {@code null} to indicate they should read the legacy unkeyed slot.
	 *
	 * <p>Resolution: the active model's feature set when an active model
	 * identifier is set; otherwise the single keyed set when exactly one is
	 * present; otherwise {@code null} (legacy slot). An active identifier is only
	 * ever set to a model whose feature set is present, so this never mixes one
	 * model's feature data with another's.</p>
	 *
	 * @return the resolved feature set, or {@code null} for the legacy slot
	 */
	private WaveFeatures view() {
		if (activeModelIdentifier != null) {
			return featureSets.get(activeModelIdentifier);
		}
		if (featureSets.size() == 1) {
			return featureSets.values().iterator().next();
		}
		return null;
	}

	/**
	 * Returns the sample rate used during feature extraction, for the active
	 * model's features (falling back to the legacy unkeyed slot).
	 *
	 * @return the feature extraction sample rate
	 */
	public double getFeatureSampleRate() {
		WaveFeatures f = view();
		return f != null ? f.getFeatureSampleRate() : featureSampleRate;
	}

	/**
	 * Sets the sample rate used during feature extraction.
	 *
	 * @param featureSampleRate the feature extraction sample rate
	 */
	public void setFeatureSampleRate(double featureSampleRate) {
		this.featureSampleRate = featureSampleRate;
	}

	/**
	 * Returns the number of channels in the active model's feature data
	 * (falling back to the legacy unkeyed slot).
	 *
	 * @return the feature channel count
	 */
	public int getFeatureChannelCount() {
		WaveFeatures f = view();
		return f != null ? f.getFeatureChannelCount() : featureChannelCount;
	}

	/**
	 * Sets the number of channels in the feature data.
	 *
	 * @param featureChannelCount the feature channel count
	 */
	public void setFeatureChannelCount(int featureChannelCount) {
		this.featureChannelCount = featureChannelCount;
	}

	/**
	 * Returns the number of feature bins per feature frame for the active
	 * model's features (falling back to the legacy unkeyed slot).
	 *
	 * @return the feature bin count
	 */
	public int getFeatureBinCount() {
		WaveFeatures f = view();
		return f != null ? f.getFeatureBinCount() : featureBinCount;
	}

	/**
	 * Sets the number of feature bins per feature frame.
	 *
	 * @param featureBinCount the feature bin count
	 */
	public void setFeatureBinCount(int featureBinCount) {
		this.featureBinCount = featureBinCount;
	}

	/**
	 * Returns the number of feature frames for the active model's features
	 * (falling back to the legacy unkeyed slot).
	 *
	 * @return the feature frame count
	 */
	public int getFeatureFrameCount() {
		WaveFeatures f = view();
		return f != null ? f.getFeatureFrameCount() : featureFrameCount;
	}

	/**
	 * Sets the number of feature frames.
	 *
	 * @param featureFrameCount the feature frame count
	 */
	public void setFeatureFrameCount(int featureFrameCount) {
		this.featureFrameCount = featureFrameCount;
	}

	/**
	 * Returns the autoencoder latent features for this audio.
	 *
	 * <p>This is the output of {@code AutoEncoder.encode()} applied to the
	 * audio waveform. It serves dual purposes: similarity comparison between
	 * library samples (cosine similarity in latent space) and as conditioning
	 * input for the {@code AudioComposer} during diffusion-based generation.</p>
	 *
	 * <p>Computed by {@code AutoEncoderFeatureProvider} via the AudioLibrary
	 * job system. For entries with only frequency data (e.g., drawings),
	 * {@code WaveDetailsFactory} first synthesizes audio via IFFT before
	 * encoding.</p>
	 *
	 * <h2>Model provenance</h2>
	 * <p>Feature data is stored keyed by the identifier of the model that
	 * produced it (see {@link WaveFeatures}), so features from several models can
	 * coexist. This no-argument accessor returns the <em>active</em> model's
	 * feature data — the model the library last resolved or computed this item
	 * for. When no active model is set it returns the single keyed set if exactly
	 * one is present, and otherwise the legacy unkeyed slot. The legacy slot is
	 * reachable directly through {@link #getLegacyFeatureData()}.</p>
	 *
	 * @return the latent feature tensor, or null if not yet computed
	 * @see #getFeatureData(boolean)
	 * @see #getFeatures(String)
	 */
	public PackedCollection getFeatureData() {
		WaveFeatures f = view();
		return f != null ? f.getFeatureData() : featureData;
	}

	/**
	 * Sets the latent features in the legacy unkeyed slot.
	 *
	 * <p>This writes the unkeyed slot with no model provenance. Provenance-aware
	 * callers store a {@link WaveFeatures} via {@link #putFeatures(WaveFeatures)}
	 * instead; this setter is retained for the persistence layer (which decodes
	 * the legacy proto fields) and for callers that predate provenance.</p>
	 *
	 * @param featureData the latent features
	 */
	public void setFeatureData(PackedCollection featureData) {
		this.featureData = featureData;
	}

	/**
	 * Returns the autoencoder latent features, optionally transposed.
	 *
	 * <p>The transposed form is used when passing features to
	 * {@code AudioGenerator.addFeatures()} for composer interpolation.</p>
	 *
	 * @param transpose if true, returns the transposed feature tensor
	 * @return the feature tensor, or null if not yet computed
	 */
	public PackedCollection getFeatureData(boolean transpose) {
		PackedCollection data = getFeatureData();
		if (transpose) {
			return data.transpose();
		} else {
			return data;
		}
	}

	/**
	 * Returns the number of feature frames that correspond to actual audio content,
	 * clamped by the audio duration.
	 *
	 * @return the valid feature frame count (at most getFeatureFrameCount())
	 */
	public int getValidFeatureFrameCount() {
		double duration = (double) getFrameCount() / (double) getSampleRate();
		int limit = (int) Math.ceil(duration * getFeatureSampleRate());
		return Math.min(getFeatureFrameCount(), limit);
	}

	/**
	 * Returns the audio data as a WaveData instance.
	 *
	 * @return a WaveData wrapping this sample's data and sample rate
	 */
	public WaveData getWaveData() {
		return new WaveData(data, getSampleRate());
	}

	/**
	 * Returns the similarity scores to other samples for the active model's
	 * features, keyed by their identifiers.
	 *
	 * <p>Resolves the same way as {@link #getFeatureData()}: the active model's
	 * similarity map, else the single keyed set's map, else the legacy unkeyed
	 * map. Because the map returned is the one derived from a single model's
	 * features, a similarity is never computed or stored across models.</p>
	 *
	 * @return a map from sample identifier to similarity score
	 */
	public Map<String, Double> getSimilarities() {
		WaveFeatures f = view();
		return f != null ? f.getSimilarities() : similarities;
	}

	/**
	 * Sets the similarity scores in the legacy unkeyed slot.
	 *
	 * @param similarities a map from sample identifier to similarity score
	 */
	public void setSimilarities(Map<String, Double> similarities) {
		this.similarities = similarities;
	}

	/**
	 * Returns the feature analysis produced by the given model, or {@code null}
	 * if this item has no features for that model.
	 *
	 * @param modelIdentifier the identifier of the producing model
	 * @return the model's feature set, or {@code null}
	 */
	public WaveFeatures getFeatures(String modelIdentifier) {
		return featureSets.get(modelIdentifier);
	}

	/**
	 * Stores a model's feature analysis, keyed by its model identifier. Any
	 * existing feature set for the same model is replaced.
	 *
	 * @param features the feature set to store
	 */
	public void putFeatures(WaveFeatures features) {
		featureSets.put(features.getModelIdentifier(), features);
	}

	/**
	 * Returns the identifiers of every model that has produced feature data for
	 * this item. The legacy unkeyed slot is not included.
	 *
	 * @return the set of model identifiers present
	 */
	public Set<String> getFeatureModelIdentifiers() {
		return new HashSet<>(featureSets.keySet());
	}

	/**
	 * Returns the identifier of the active model — the one the no-argument
	 * feature accessors read — or {@code null} if none has been set.
	 *
	 * @return the active model identifier, or {@code null}
	 */
	public String getActiveModelIdentifier() {
		return activeModelIdentifier;
	}

	/**
	 * Sets the active model identifier. The no-argument feature accessors then
	 * read that model's features. It should only be set to a model whose features
	 * are present (see {@link #getFeatures(String)}); when set to a model whose
	 * features are absent, {@link #view()} resolves to {@code null} and the
	 * no-argument accessors fall back to the legacy unkeyed slot — never to
	 * another keyed model's data — so one model's features are never mistaken for
	 * another's.
	 *
	 * @param activeModelIdentifier the model identifier to activate, or {@code null}
	 */
	public void setActiveModelIdentifier(String activeModelIdentifier) {
		this.activeModelIdentifier = activeModelIdentifier;
	}

	/**
	 * Returns the legacy unkeyed feature data exactly as stored, bypassing the
	 * active-model resolution of {@link #getFeatureData()}. Used by the
	 * persistence layer, which preserves the legacy proto fields verbatim, and
	 * by the other-model cleanup accounting.
	 *
	 * @return the legacy unkeyed feature data, or {@code null}
	 */
	public PackedCollection getLegacyFeatureData() { return featureData; }

	/**
	 * Returns the legacy unkeyed feature sample rate, bypassing active-model
	 * resolution.
	 *
	 * @return the legacy feature sample rate
	 */
	public double getLegacyFeatureSampleRate() { return featureSampleRate; }

	/**
	 * Returns the legacy unkeyed feature channel count, bypassing active-model
	 * resolution.
	 *
	 * @return the legacy feature channel count
	 */
	public int getLegacyFeatureChannelCount() { return featureChannelCount; }

	/**
	 * Returns the legacy unkeyed feature bin count, bypassing active-model
	 * resolution.
	 *
	 * @return the legacy feature bin count
	 */
	public int getLegacyFeatureBinCount() { return featureBinCount; }

	/**
	 * Returns the legacy unkeyed feature frame count, bypassing active-model
	 * resolution.
	 *
	 * @return the legacy feature frame count
	 */
	public int getLegacyFeatureFrameCount() { return featureFrameCount; }

	/**
	 * Returns the legacy unkeyed similarity map exactly as stored, bypassing
	 * active-model resolution.
	 *
	 * @return the legacy unkeyed similarity map
	 */
	public Map<String, Double> getLegacySimilarities() { return similarities; }

	/**
	 * Returns whether this item holds any feature data belonging to a model
	 * other than the given one — that is, a keyed feature set for a different
	 * model, or non-empty legacy unkeyed data.
	 *
	 * @param keepModelIdentifier the identifier of the model to keep
	 * @return true if other-model data is present
	 */
	public boolean hasOtherModelFeatures(String keepModelIdentifier) {
		if (featureData != null) return true;
		for (String id : featureSets.keySet()) {
			if (!id.equals(keepModelIdentifier)) return true;
		}
		return false;
	}

	/**
	 * Returns the number of bytes of feature data this item holds for models
	 * other than the given one, including the legacy unkeyed slot.
	 *
	 * @param keepModelIdentifier the identifier of the model to keep
	 * @return the total other-model feature data size in bytes
	 */
	public long otherModelByteLength(String keepModelIdentifier) {
		long total = featureData == null ? 0L
				: (long) featureData.getMemLength() * Double.BYTES;
		for (Map.Entry<String, WaveFeatures> e : featureSets.entrySet()) {
			if (!e.getKey().equals(keepModelIdentifier)) {
				total += e.getValue().byteLength();
			}
		}
		return total;
	}

	/**
	 * Removes every feature set belonging to a model other than the given one
	 * and clears the legacy unkeyed slot, leaving only the kept model's data.
	 *
	 * <p>The discarded feature tensors are potentially GPU-resident, so their
	 * native memory is {@linkplain WaveFeatures#destroy() released} immediately
	 * rather than left for the garbage collector — the same deterministic release
	 * {@link #releaseData()} performs for the raw samples. This is what makes the
	 * bytes {@link org.almostrealism.audio.WaveFeatureCleanup} reports as reclaimed
	 * actually free rather than merely unreferenced. Because this permanently
	 * deletes the discarded data, do not call it while anything still reads the
	 * other-model or legacy feature tensors.</p>
	 *
	 * @param keepModelIdentifier the identifier of the model to keep
	 */
	public void removeOtherModelFeatures(String keepModelIdentifier) {
		featureSets.values().removeIf(features -> {
			if (features.getModelIdentifier().equals(keepModelIdentifier)) return false;
			features.destroy();
			return true;
		});

		if (featureData != null) featureData.destroy();
		featureData = null;
		featureSampleRate = 0;
		featureChannelCount = 0;
		featureBinCount = 0;
		featureFrameCount = 0;
		similarities = new HashMap<>();

		if (activeModelIdentifier != null && !featureSets.containsKey(activeModelIdentifier)) {
			activeModelIdentifier = null;
		}
	}

	/**
	 * Stores a tag set under its (model, vocabulary-version) key. Any existing
	 * tag set for the same key is replaced.
	 *
	 * @param tags the tag set to store
	 */
	public void putTags(WaveTags tags) {
		tagSets.put(tags.getKey(), tags);
	}

	/**
	 * Returns the tag set stored under the given (model, vocabulary-version)
	 * key, or {@code null} if this item has none for that key.
	 *
	 * @param key the tagging model and vocabulary version
	 * @return the tag set, or {@code null}
	 */
	public WaveTags getTags(TagModelVersion key) {
		return tagSets.get(key);
	}

	/**
	 * Returns the (model, vocabulary-version) keys of every tag set present on
	 * this item.
	 *
	 * @return a copy of the set of keys present
	 */
	public Set<TagModelVersion> getTagModelVersions() {
		return new HashSet<>(tagSets.keySet());
	}

	/**
	 * Returns whether this item holds any tag set whose key differs from the
	 * given one, whether by model, by vocabulary version, or both.
	 *
	 * @param keep the tagging model and vocabulary version to keep
	 * @return true if a stale tag set is present
	 */
	public boolean hasOtherModelTags(TagModelVersion keep) {
		return otherModelTagCount(keep) > 0;
	}

	/**
	 * Returns the number of tag sets on this item whose key differs from the
	 * given one.
	 *
	 * @param keep the tagging model and vocabulary version to keep
	 * @return the number of stale tag sets
	 */
	public int otherModelTagCount(TagModelVersion keep) {
		return tagSets.containsKey(keep) ? tagSets.size() - 1 : tagSets.size();
	}

	/**
	 * Removes every tag set whose key differs from the given one, leaving only
	 * the kept (model, vocabulary-version) tags.
	 *
	 * @param keep the tagging model and vocabulary version to keep
	 */
	public void removeOtherModelTags(TagModelVersion keep) {
		tagSets.keySet().retainAll(Set.of(keep));
	}

	/**
	 * Computes a mean-pooled embedding vector from the active model's feature
	 * data, averaging across feature frames. Returns {@code null} when there is
	 * no feature data to pool.
	 *
	 * <p>This reads this item's own feature data, so it is a method of
	 * {@link WaveDetails} rather than of a caller that would otherwise reach in
	 * for the feature tensor. The embedding uses only the active model's
	 * features, so an index built from these embeddings never mixes models.</p>
	 *
	 * @return the mean-pooled embedding vector, or {@code null}
	 */
	public PackedCollection meanPooledEmbedding() {
		WaveFeatures f = view();
		if (f != null) return f.meanPooledEmbedding();
		if (featureData == null) return null;

		return new WaveFeatures(null, featureSampleRate, featureChannelCount,
				featureBinCount, featureFrameCount, featureData, similarities).meanPooledEmbedding();
	}

	/**
	 * Computes a mean-pooled embedding vector from the features the given model
	 * produced for this item, ignoring any other model's features and the legacy
	 * unkeyed slot. Returns {@code null} when this item holds no features for
	 * that model, so an item that has not yet been analysed by the model never
	 * contributes another model's embedding (possibly of another width) to that
	 * model's index. With a {@code null} model this is
	 * {@link #meanPooledEmbedding()}.
	 *
	 * @param modelIdentifier the model whose features to pool, or {@code null}
	 * @return the mean-pooled embedding vector, or {@code null}
	 * @see WaveFeatures#meanPooledEmbedding()
	 */
	public PackedCollection meanPooledEmbedding(String modelIdentifier) {
		if (modelIdentifier == null) return meanPooledEmbedding();

		WaveFeatures features = getFeatures(modelIdentifier);
		return features == null ? null : features.meanPooledEmbedding();
	}

	/**
	 * Returns whether this sample has a persistent sort rank assigned.
	 *
	 * @return true if a rank has been set
	 */
	public boolean hasRank() {
		return rank != null;
	}

	/**
	 * Returns the persistent sort rank for this sample, or {@code null} if it
	 * has not yet been ranked. Unranked samples sort to the end of the library
	 * tree.
	 *
	 * @return the rank, or null if unranked
	 */
	public Double getRank() {
		return rank;
	}

	/**
	 * Sets the persistent sort rank for this sample. Pass {@code null} to mark
	 * the sample as unranked.
	 *
	 * @param rank the rank, or null to clear it
	 */
	public void setRank(Double rank) {
		this.rank = rank;
	}

	/**
	 * Returns both slots of the instrument/type classification. Instrument, key
	 * and tempo share one contract, described on {@link OverridableValue}: analysis
	 * writes only the computed slot ({@code setComputed...}), only a user correction
	 * writes the override slot ({@code set...Override}), and the resolved accessor
	 * ({@link #getInstrument()}, {@link #getKey()}, {@link #getTempo()}) prefers the
	 * override. The per-attribute accessors below follow that contract.
	 *
	 * @return the instrument slots, never {@code null}
	 */
	public OverridableValue<InstrumentClassification> getInstrumentValue() { return instrument; }

	/**
	 * Returns the resolved instrument/type; see {@link #getInstrumentValue()}.
	 *
	 * @return the override when present, otherwise the computed value, or {@code null}
	 */
	public InstrumentClassification getInstrument() { return instrument.resolved(); }

	/**
	 * Returns the instrument/type produced by analysis.
	 *
	 * @return the computed classification, or {@code null}
	 */
	public InstrumentClassification getComputedInstrument() { return instrument.computed(); }

	/**
	 * Replaces the computed instrument/type, leaving any user override untouched.
	 *
	 * @param value the classification produced by analysis, or {@code null} to clear it
	 */
	public void setComputedInstrument(InstrumentClassification value) {
		synchronized (slots) { instrument = instrument.withComputed(value); }
	}

	/**
	 * Returns the user correction of the instrument/type.
	 *
	 * @return the user-set classification, or {@code null}
	 */
	public InstrumentClassification getInstrumentOverride() { return instrument.override(); }

	/**
	 * Sets or clears the user correction of the instrument/type.
	 *
	 * @param value the label a person assigned, or {@code null} to remove the correction
	 */
	public void setInstrumentOverride(InstrumentClassification value) {
		synchronized (slots) { instrument = instrument.withOverride(value); }
	}

	/**
	 * Returns whether the resolved instrument/type is a user correction.
	 *
	 * @return true if the override slot is populated
	 */
	public boolean isInstrumentUserSet() { return instrument.isUserSet(); }

	/**
	 * Records that a person stated this sample has no instrument/type. This is a
	 * user correction: {@link #isInstrumentUserSet()} is true and
	 * {@link #getInstrument()} is {@code null}. The computed slot is kept.
	 */
	public void setInstrumentOverrideNone() {
		synchronized (slots) { instrument = instrument.withOverrideNone(); }
	}

	/**
	 * Returns whether a person stated this sample has no instrument/type.
	 *
	 * @return true if the instrument carries an explicit-none correction
	 */
	public boolean isInstrumentOverrideNone() { return instrument.isOverrideNone(); }

	/**
	 * Returns both slots of the musical key; see {@link #getInstrumentValue()}
	 * for the computed/override contract.
	 *
	 * @return the key slots, never {@code null}
	 */
	public OverridableValue<MusicalKey> getKeyValue() { return key; }

	/**
	 * Returns the resolved musical key; see {@link #getInstrumentValue()}.
	 *
	 * @return the override when present, otherwise the computed key, or {@code null}
	 *         when no key is known
	 */
	public MusicalKey getKey() { return key.resolved(); }

	/**
	 * Returns the key produced by analysis.
	 *
	 * @return the computed key, or {@code null}
	 */
	public MusicalKey getComputedKey() { return key.computed(); }

	/**
	 * Replaces the computed key, leaving any user override untouched.
	 *
	 * @param value the key produced by analysis, or {@code null} to clear it
	 */
	public void setComputedKey(MusicalKey value) {
		synchronized (slots) { key = key.withComputed(value); }
	}

	/**
	 * Returns the user correction of the key.
	 *
	 * @return the user-set key, or {@code null}
	 */
	public MusicalKey getKeyOverride() { return key.override(); }

	/**
	 * Sets or clears the user correction of the key. Removing an existing correction
	 * clears the stored {@link #getKeyEstimatorVersion() key estimator version}, so the
	 * next analysis pass re-estimates the computed key rather than treating a possibly
	 * stale or absent value as current.
	 *
	 * @param value the key a person assigned, or {@code null} to remove the correction
	 */
	public void setKeyOverride(MusicalKey value) {
		synchronized (slots) {
			if (value == null && key.isUserSet()) keyEstimatorVersion = "";
			key = key.withOverride(value);
			keyCorrectionRevision++;
		}
	}

	/**
	 * Returns whether the resolved key is a user correction.
	 *
	 * @return true if the override slot is populated
	 */
	public boolean isKeyUserSet() { return key.isUserSet(); }

	/**
	 * Records that a person stated this sample has no key. This is a user correction:
	 * {@link #isKeyUserSet()} is true, {@link #getKey()} is {@code null}, and analysis
	 * does not estimate the key while it is present. Removing it with
	 * {@link #setKeyOverride(MusicalKey) setKeyOverride(null)} clears the stored key
	 * estimator version, as for any other correction.
	 */
	public void setKeyOverrideNone() {
		synchronized (slots) {
			key = key.withOverrideNone();
			keyCorrectionRevision++;
		}
	}

	/**
	 * Returns whether a person stated this sample has no key.
	 *
	 * @return true if the key carries an explicit-none correction
	 */
	public boolean isKeyOverrideNone() { return key.isOverrideNone(); }

	/**
	 * Returns both slots of the tempo; see {@link #getInstrumentValue()} for the
	 * computed/override contract.
	 *
	 * @return the tempo slots, never {@code null}
	 */
	public OverridableValue<Tempo> getTempoValue() { return tempo; }

	/**
	 * Returns the resolved tempo; see {@link #getInstrumentValue()}.
	 *
	 * @return the override when present, otherwise the computed tempo, or {@code null}
	 *         when no tempo is known
	 */
	public Tempo getTempo() { return tempo.resolved(); }

	/**
	 * Returns the tempo produced by analysis.
	 *
	 * @return the computed tempo, or {@code null}
	 */
	public Tempo getComputedTempo() { return tempo.computed(); }

	/**
	 * Replaces the computed tempo, leaving any user override untouched.
	 *
	 * @param value the tempo produced by analysis, or {@code null} to clear it
	 */
	public void setComputedTempo(Tempo value) {
		synchronized (slots) { tempo = tempo.withComputed(value); }
	}

	/**
	 * Returns the user correction of the tempo.
	 *
	 * @return the user-set tempo, or {@code null}
	 */
	public Tempo getTempoOverride() { return tempo.override(); }

	/**
	 * Sets or clears the user correction of the tempo. Removing an existing correction
	 * clears the stored {@link #getTempoEstimatorVersion() tempo estimator version}, so the
	 * next analysis pass re-estimates the computed tempo rather than treating a possibly
	 * stale or absent value as current.
	 *
	 * @param value the tempo a person assigned, or {@code null} to remove the correction
	 */
	public void setTempoOverride(Tempo value) {
		synchronized (slots) {
			if (value == null && tempo.isUserSet()) tempoEstimatorVersion = "";
			tempo = tempo.withOverride(value);
			tempoCorrectionRevision++;
		}
	}

	/**
	 * Returns whether the resolved tempo is a user correction.
	 *
	 * @return true if the override slot is populated
	 */
	public boolean isTempoUserSet() { return tempo.isUserSet(); }

	/**
	 * Records that a person stated this sample has no tempo. This is a user correction:
	 * {@link #isTempoUserSet()} is true, {@link #getTempo()} is {@code null}, and analysis
	 * does not estimate the tempo while it is present. Removing it with
	 * {@link #setTempoOverride(Tempo) setTempoOverride(null)} clears the stored tempo
	 * estimator version, as for any other correction.
	 */
	public void setTempoOverrideNone() {
		synchronized (slots) {
			tempo = tempo.withOverrideNone();
			tempoCorrectionRevision++;
		}
	}

	/**
	 * Returns whether a person stated this sample has no tempo.
	 *
	 * @return true if the tempo carries an explicit-none correction
	 */
	public boolean isTempoOverrideNone() { return tempo.isOverrideNone(); }

	/**
	 * Carries the person-owned fields of {@code stored} onto this record, so a record
	 * that was read earlier and has since been changed by analysis can be written back
	 * without discarding a correction made in the meantime. This is the one place the
	 * set of person-owned fields is declared: the {@link #getRank() rank} and the
	 * user corrections (values and explicit-none states) of the instrument, key and
	 * tempo. Computed slots stay as they are on this record.
	 *
	 * <p>The key and tempo estimator versions travel with their corrections. Removing
	 * a correction clears its attribute's version so the next pass re-estimates it; an
	 * analysis that started before the correction changed may hold an older version. Every
	 * change to a correction advances that attribute's
	 * {@linkplain #getKeyCorrectionRevision() correction revision}, so when the revision of the
	 * key (or tempo) differs between the two records — even if the correction was set and
	 * removed again, ending in the same user-set state — the stored record's correction,
	 * estimator version <em>and</em> revision are kept.</p>
	 *
	 * @param stored the record currently held by the store; ignored when {@code null}
	 *               or this same instance
	 */
	public void copyUserFieldsFrom(WaveDetails stored) {
		if (stored == null || stored == this) return;

		synchronized (slots) {
			rank = stored.rank;
			instrument = instrument.withUserCorrectionOf(stored.instrument);

			if (keyCorrectionRevision != stored.keyCorrectionRevision || key.isUserSet() != stored.key.isUserSet()) {
				keyEstimatorVersion = stored.keyEstimatorVersion;
				keyCorrectionRevision = stored.keyCorrectionRevision;
			}
			key = key.withUserCorrectionOf(stored.key);

			if (tempoCorrectionRevision != stored.tempoCorrectionRevision || tempo.isUserSet() != stored.tempo.isUserSet()) {
				tempoEstimatorVersion = stored.tempoEstimatorVersion;
				tempoCorrectionRevision = stored.tempoCorrectionRevision;
			}
			tempo = tempo.withUserCorrectionOf(stored.tempo);
		}
	}

	/**
	 * Returns how many times the key correction has changed (set, explicit none or removed).
	 * Persisted with the record so an analysis job can tell, from two copies of it, whether the
	 * correction changed in between ({@link #copyUserFieldsFrom(WaveDetails)}).
	 *
	 * @return the key correction revision
	 */
	public int getKeyCorrectionRevision() { return keyCorrectionRevision; }

	/**
	 * Restores the key correction revision of a stored record; called after its corrections.
	 *
	 * @param revision the persisted revision
	 */
	public void setKeyCorrectionRevision(int revision) {
		synchronized (slots) { keyCorrectionRevision = revision; }
	}

	/**
	 * Returns how many times the tempo correction has changed; the tempo counterpart of
	 * {@link #getKeyCorrectionRevision()}.
	 *
	 * @return the tempo correction revision
	 */
	public int getTempoCorrectionRevision() { return tempoCorrectionRevision; }

	/**
	 * Restores the tempo correction revision of a stored record; called after its corrections.
	 *
	 * @param revision the persisted revision
	 */
	public void setTempoCorrectionRevision(int revision) {
		synchronized (slots) { tempoCorrectionRevision = revision; }
	}

	/**
	 * Returns the key estimator version the computed key was produced under.
	 *
	 * @return the key estimator version, or an empty string when the key was never estimated
	 */
	public String getKeyEstimatorVersion() { return keyEstimatorVersion; }

	/**
	 * Sets the key estimator version the computed key was produced under.
	 *
	 * @param version the key estimator version ({@code null} is stored as an empty string)
	 */
	public void setKeyEstimatorVersion(String version) {
		synchronized (slots) { this.keyEstimatorVersion = version == null ? "" : version; }
	}

	/**
	 * Returns the tempo estimator version the computed tempo was produced under.
	 *
	 * @return the tempo estimator version, or an empty string when the tempo was never estimated
	 */
	public String getTempoEstimatorVersion() { return tempoEstimatorVersion; }

	/**
	 * Sets the tempo estimator version the computed tempo was produced under.
	 *
	 * @param version the tempo estimator version ({@code null} is stored as an empty string)
	 */
	public void setTempoEstimatorVersion(String version) {
		synchronized (slots) { this.tempoEstimatorVersion = version == null ? "" : version; }
	}

	/**
	 * Returns whether an origin has been recorded for this sample.
	 *
	 * @return true if an origin is present
	 */
	public boolean hasOrigin() { return origin != null; }

	/**
	 * Returns where this sample came from, as recorded by the importer.
	 *
	 * @return the origin, or {@code null} when none was recorded
	 */
	public SampleOrigin getOrigin() { return origin; }

	/**
	 * Records where this sample came from, exactly as provided.
	 *
	 * @param origin the origin, or {@code null} to clear it
	 */
	public void setOrigin(SampleOrigin origin) { this.origin = origin; }

	/**
	 * Returns the number of frames in the given PackedCollection (first dimension).
	 *
	 * @param data the collection to inspect
	 * @return the frame count
	 */
	private static int frameCount(PackedCollection data) {
		return data.getShape().length(0);
	}

	/**
	 * Returns the number of bins in the given PackedCollection (second dimension).
	 *
	 * @param data the collection to inspect
	 * @return the bin count
	 */
	private static int binCount(PackedCollection data) {
		return data.getShape().length(1);
	}

	/**
	 * Returns a compiled evaluable that computes the magnitude of the difference between
	 * two frequency data slices with the given bin count.
	 *
	 * @param bins the number of frequency bins
	 * @return an Evaluable that computes difference magnitude
	 */
	private static Evaluable<PackedCollection> differenceMagnitude(int bins) {
		return differenceCalc.computeIfAbsent(bins, key -> Ops.op(o ->
						o.cv(new TraversalPolicy(bins, 1), 0)
				.subtract(o.cv(new TraversalPolicy(bins, 1), 1))
				.traverseEach()
				.magnitude()).get());
	}

	/**
	 * Computes a similarity distance between two frequency or feature data collections.
	 *
	 * <p>The returned value is the sum of absolute differences across all aligned frames
	 * and bins, plus contributions from any unmatched frames. Lower values indicate
	 * greater similarity. If {@link #enableNormalizeSimilarity} is true, the result
	 * is normalized by the maximum possible difference magnitude.</p>
	 *
	 * @param a the first collection (2D or 3D: frames x bins x 1)
	 * @param b the second collection (2D or 3D: frames x bins x 1)
	 * @return the similarity distance (lower = more similar)
	 * @throws IllegalArgumentException if the dimensions do not match the expected shape
	 */
	public static double differenceSimilarity(PackedCollection a, PackedCollection b) {
		if (a.getShape().getDimensions() != 2 && a.getShape().getDimensions() != 3) {
			throw new IllegalArgumentException();
		} else if (a.getShape().getDimensions() != b.getShape().getDimensions()) {
			throw new IllegalArgumentException();
		}

		int bins = 0;
		int n;

		if (binCount(a) == binCount(b)) {
			n = Math.min(frameCount(a), frameCount(b));
			bins = binCount(a);
		} else {
			// Feature data with different shapes are not easily comparable
			n = 0;
		}

		TraversalPolicy overlap = new TraversalPolicy(true, n, bins, 1);

		double d = 0.0;

		if (n > 0) {
			PackedCollection featuresA = a.range(overlap).traverse(1);
			PackedCollection featuresB = b.range(overlap).traverse(1);
			PackedCollection diff = differenceMagnitude(bins)
					.evaluate(featuresA, featuresB);
			d += diff.doubleStream().sum();
		}

		if (frameCount(a) > n) {
			d += a.range(new TraversalPolicy(frameCount(a) - n, binCount(a), 1), overlap.getTotalSize())
					.doubleStream().map(Math::abs).sum();
		}

		if (frameCount(b) > n) {
			d += b.range(new TraversalPolicy(frameCount(b) - n, binCount(b), 1), overlap.getTotalSize())
					.doubleStream().map(Math::abs).sum();
		}

		if (enableNormalizeSimilarity) {
			double max = Math.max(
					frameCount(a) <= 0 ? 0.0 : a.doubleStream().map(Math::abs).max().orElse(0.0),
					frameCount(b) <= 0 ? 0.0 : b.doubleStream().map(Math::abs).max().orElse(0.0));
			max = max * bins * Math.max(frameCount(a), frameCount(b));
			double r = max == 0 ? Double.MAX_VALUE : (d / max);

			if (r > 1.0 && max != 0) {
				Console.root().features(WaveDetails.class).warn("Similarity = " + r);
			}

			return r;
		} else {
			return d;
		}
	}
}
