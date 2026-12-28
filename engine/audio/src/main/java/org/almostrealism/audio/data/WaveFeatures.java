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

package org.almostrealism.audio.data;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.Ops;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.HashMap;
import java.util.Map;

/**
 * One model's feature analysis of an audio sample, together with the model
 * identifier that produced it.
 *
 * <p>A {@link WaveDetails} can hold several of these, keyed by model identifier,
 * so that features produced by different feature models sit beside each other
 * rather than overwriting a single slot. Each instance bundles the four pieces
 * of feature metadata ({@linkplain #getFeatureSampleRate() sample rate},
 * {@linkplain #getFeatureChannelCount() channel count},
 * {@linkplain #getFeatureBinCount() bin count} and
 * {@linkplain #getFeatureFrameCount() frame count}), the feature
 * {@link PackedCollection} itself, and the similarity map derived from these
 * features — similarities computed from one model's features are therefore never
 * mixed with those from another.</p>
 *
 * <p>The similarity map is mutable and is populated incrementally as pairwise
 * similarities are computed; the remaining state is immutable for the lifetime of
 * the instance.</p>
 *
 * <p>The feature {@link PackedCollection} is potentially GPU-resident native
 * memory, so {@code WaveFeatures} is {@link Destroyable}: a holder that is
 * discarding a feature set permanently — the other-model cleanup, for one —
 * calls {@link #destroy()} to release that memory immediately rather than
 * leaving it for the garbage collector.</p>
 *
 * @see WaveDetails
 * @see WaveDataFeatureProvider#getModelIdentifier()
 */
public class WaveFeatures implements Destroyable {
	/** Identifier of the model that produced these features. */
	private final String modelIdentifier;

	/** Sample rate used during feature extraction. */
	private final double featureSampleRate;
	/** Number of channels in the feature data. */
	private final int featureChannelCount;
	/** Number of feature bins per feature frame. */
	private final int featureBinCount;
	/** Number of feature frames. */
	private final int featureFrameCount;

	/** Extracted feature data for similarity comparison, shaped [frames][bins]. */
	private final PackedCollection featureData;

	/** Similarity scores to other samples derived from these features, keyed by identifier. */
	private final Map<String, Double> similarities;

	/**
	 * Creates a feature set with an empty similarity map.
	 *
	 * @param modelIdentifier     the identifier of the producing model
	 * @param featureSampleRate   the feature extraction sample rate
	 * @param featureChannelCount the number of feature channels
	 * @param featureBinCount     the number of feature bins
	 * @param featureFrameCount   the number of feature frames
	 * @param featureData         the extracted feature data
	 */
	public WaveFeatures(String modelIdentifier, double featureSampleRate,
						int featureChannelCount, int featureBinCount,
						int featureFrameCount, PackedCollection featureData) {
		this(modelIdentifier, featureSampleRate, featureChannelCount, featureBinCount,
				featureFrameCount, featureData, new HashMap<>());
	}

	/**
	 * Creates a feature set with the given similarity map.
	 *
	 * @param modelIdentifier     the identifier of the producing model
	 * @param featureSampleRate   the feature extraction sample rate
	 * @param featureChannelCount the number of feature channels
	 * @param featureBinCount     the number of feature bins
	 * @param featureFrameCount   the number of feature frames
	 * @param featureData         the extracted feature data
	 * @param similarities        the similarity map to adopt (used directly, not copied)
	 */
	public WaveFeatures(String modelIdentifier, double featureSampleRate,
						int featureChannelCount, int featureBinCount,
						int featureFrameCount, PackedCollection featureData,
						Map<String, Double> similarities) {
		this.modelIdentifier = modelIdentifier;
		this.featureSampleRate = featureSampleRate;
		this.featureChannelCount = featureChannelCount;
		this.featureBinCount = featureBinCount;
		this.featureFrameCount = featureFrameCount;
		this.featureData = featureData;
		this.similarities = similarities;
	}

	/**
	 * Returns the features of a sample that were produced by a model, or for a
	 * {@code null} model those of its active model, falling back to its features
	 * with no recorded model.
	 *
	 * @param details         the sample
	 * @param modelIdentifier the model, or {@code null}
	 * @return the features, or {@code null} when the sample has none
	 */
	public static WaveFeatures of(WaveDetails details, String modelIdentifier) {
		if (modelIdentifier != null) return details.getFeatures(modelIdentifier);
		if (details.view() != null) return details.view();
		if (details.getFeatureData() == null) return null;

		return new WaveFeatures(null, details.getFeatureSampleRate(), details.getFeatureChannelCount(),
				details.getFeatureBinCount(), details.getFeatureFrameCount(),
				details.getFeatureData(), details.getSimilarities());
	}

	/**
	 * Returns the number of feature frames a sample sounds for, leaving out the
	 * padding that follows a sample shorter than the clip its features were
	 * computed over. When the sample's length is not known, every feature frame
	 * is counted.
	 *
	 * @param details         the sample
	 * @param modelIdentifier the model whose feature frames are counted, or
	 *                        {@code null} for the active model
	 * @return the number of sounding frames, or {@code 0} when the sample has no
	 *         features for the model
	 */
	public static int soundingFrames(WaveDetails details, String modelIdentifier) {
		WaveFeatures features = of(details, modelIdentifier);
		if (features == null) return 0;

		double duration = details.getDuration();
		if (duration <= 0.0 || features.featureSampleRate <= 0) return features.featureFrameCount;
		return Math.min(features.featureFrameCount, (int) Math.ceil(duration * features.featureSampleRate));
	}

	/**
	 * Returns the identifier of the model that produced these features.
	 *
	 * @return the model identifier
	 */
	public String getModelIdentifier() { return modelIdentifier; }

	/**
	 * Returns the sample rate used during feature extraction.
	 *
	 * @return the feature extraction sample rate
	 */
	public double getFeatureSampleRate() { return featureSampleRate; }

	/**
	 * Returns the number of channels in the feature data.
	 *
	 * @return the feature channel count
	 */
	public int getFeatureChannelCount() { return featureChannelCount; }

	/**
	 * Returns the number of feature bins per feature frame.
	 *
	 * @return the feature bin count
	 */
	public int getFeatureBinCount() { return featureBinCount; }

	/**
	 * Returns the number of feature frames.
	 *
	 * @return the feature frame count
	 */
	public int getFeatureFrameCount() { return featureFrameCount; }

	/**
	 * Returns the extracted feature data.
	 *
	 * @return the feature tensor, or {@code null} if none was recorded
	 */
	public PackedCollection getFeatureData() { return featureData; }

	/**
	 * Returns the mutable similarity map derived from these features, keyed by
	 * the identifiers of other samples.
	 *
	 * @return the similarity map
	 */
	public Map<String, Double> getSimilarities() { return similarities; }

	/**
	 * Reports the size in bytes of the feature data this set carries. The
	 * accounting of how much memory a model's features occupy belongs here, on
	 * the type that owns the data, rather than in a helper that reaches into it.
	 *
	 * @return the number of bytes occupied by the feature data, or {@code 0} if
	 *         there is no feature data
	 */
	public long byteLength() {
		return featureData == null ? 0L : (long) featureData.getMemLength() * Double.BYTES;
	}

	/**
	 * Computes a mean-pooled embedding vector from this feature set by averaging
	 * its {@code [frames, bins]} feature data across frames.
	 *
	 * <p>The frames are summed by a single reduction over the frame axis of the
	 * {@code [frames, bins]} data, so the size of the computation does not grow
	 * with the clip length. Only the whole frames the feature memory holds are
	 * summed; the sum is divided by the declared frame count.</p>
	 *
	 * <p>Data laid out as {@code [frames, bins, 1, ...]}, with every dimension
	 * after the bins of size one, holds the same values as {@code [frames, bins]}
	 * and is pooled the same way. Data whose later dimensions hold more than one
	 * value per bin is not {@code [frames, bins]} data and is not pooled.</p>
	 *
	 * @return the {@code [bins]} mean, or {@code null} when there is no
	 *         {@code [frames, bins]} feature data to pool
	 */
	public PackedCollection meanPooledEmbedding() {
		return meanPooledEmbedding(0);
	}

	/**
	 * Computes a mean-pooled embedding vector from the leading frames of this
	 * feature set, leaving out the frames after them.
	 *
	 * <p>Features computed over a fixed-length clip hold the same rows for every
	 * sample shorter than the clip, from the end of the sample onward: the features
	 * of silence. A mean over all of them mostly describes that silence, so vectors
	 * of short samples barely differ. Passing the number of frames the sample
	 * sounds for leaves the padding out of the mean.</p>
	 *
	 * <p>The number of frames is an argument of the computation rather than part of
	 * it, so samples of every length are pooled by the same compiled program.</p>
	 *
	 * @param sounding the number of leading frames to pool; every frame is pooled
	 *                 when this is not positive or is at least the frame count
	 * @return the {@code [bins]} mean, or {@code null} when there is no
	 *         {@code [frames, bins]} feature data to pool
	 * @see WaveDetails#meanPooledEmbedding(String)
	 */
	public PackedCollection meanPooledEmbedding(int sounding) {
		PackedCollection rows = getPoolableRows();
		if (rows == null) return null;

		int available = rows.getShape().length(0);
		int bins = rows.getShape().length(1);

		if (sounding <= 0 || sounding >= available) {
			return Ops.o().cp(rows).transpose().sum(1)
					.multiply(1.0 / featureData.getShape().length(0))
					.reshape(Ops.o().shape(bins))
					.evaluate();
		}

		try (PackedCollection count = Ops.o().pack((double) sounding)) {
			return meanOfLeadingRows(Ops.o().cp(rows), Ops.o().cp(count)).evaluate();
		}
	}

	/**
	 * Returns the whole {@code [frames, bins]} rows of feature data that this feature set's
	 * memory holds, the rows {@link #meanPooledEmbedding(int)} pools.
	 *
	 * <p>Data laid out as {@code [frames, bins, 1, ...]}, with every dimension after the bins
	 * of size one, holds the same values as {@code [frames, bins]} and is viewed the same way.
	 * Data whose later dimensions hold more than one value per bin is not {@code [frames, bins]}
	 * data and has no rows.</p>
	 *
	 * @return a {@code [frames, bins]} view of the feature data, or {@code null} when there is
	 *         no {@code [frames, bins]} feature data
	 */
	public PackedCollection getPoolableRows() {
		if (featureData == null || featureData.getShape().getDimensions() < 2) return null;

		int frames = featureData.getShape().length(0);
		int bins = featureData.getShape().length(1);
		if (frames == 0 || bins == 0) return null;
		if (featureData.getShape().getTotalSizeLong() != (long) frames * bins) return null;

		int available = Math.min(frames, featureData.getMemLength() / bins);
		if (available == 0) return null;

		return featureData.range(Ops.o().shape(available, bins));
	}

	/**
	 * Returns the computation of the mean of the leading rows of {@code [frames, bins]} feature
	 * rows. The number of rows is an argument of the computation rather than part of it, so rows
	 * of every count are pooled by the same compiled program; a count of at least the number of
	 * rows pools them all.
	 *
	 * @param rows  the {@code [frames, bins]} rows
	 * @param count the number of leading rows to pool, a single value of at least one
	 * @return the {@code [bins]} mean
	 */
	public static CollectionProducer meanOfLeadingRows(CollectionProducer rows, CollectionProducer count) {
		Ops o = Ops.o();
		int frames = o.shape(rows).length(0);
		int bins = o.shape(rows).length(1);

		CollectionProducer limit = o.min(count, o.c((double) frames)).repeat(frames).reshape(o.shape(frames));
		CollectionProducer included = o.bound(limit.subtract(o.integers(0, frames)), 0.0, 1.0).divide(limit);
		return o.matmul(included.reshape(o.shape(1, frames)), rows).reshape(o.shape(bins));
	}

	/**
	 * Releases the native memory backing this feature set's feature data. The
	 * feature {@link PackedCollection} is potentially GPU-resident, and dropping
	 * the Java reference alone leaves that memory held until the collector runs a
	 * finalizer — the same reason {@link WaveDetails#releaseData()} destroys the
	 * raw samples rather than nulling them. Call this only when the feature set is
	 * being discarded permanently and is not shared with anything else; afterwards
	 * {@link #getFeatureData()} must not be read.
	 */
	@Override
	public void destroy() {
		if (featureData != null) featureData.destroy();
	}
}
