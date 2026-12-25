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

package org.almostrealism.studio.ml;
import org.almostrealism.ml.audio.AutoEncoder;

import org.almostrealism.CodeFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.collect.PackedCollection;

/**
 * Computes audio features by encoding wave data through an {@link AutoEncoder},
 * producing a transposed latent representation for use in similarity analysis.
 */
public class AutoEncoderFeatureProvider implements WaveDataFeatureProvider, CodeFeatures {
	/** The autoencoder used to encode audio into latent feature vectors. */
	private final AutoEncoder autoencoder;

	/** Identifier of the model this provider's features are attributed to. */
	private final String modelIdentifier;

	/**
	 * Creates a feature provider backed by the given autoencoder.
	 *
	 * @param autoencoder     the autoencoder to use for feature extraction
	 * @param modelIdentifier the identifier of the model that produced the
	 *                        autoencoder (for example the model asset name the
	 *                        application loaded); recorded as the provenance of
	 *                        every feature set this provider computes
	 */
	public AutoEncoderFeatureProvider(AutoEncoder autoencoder, String modelIdentifier) {
		this.autoencoder = autoencoder;
		this.modelIdentifier = modelIdentifier;
	}

	public AutoEncoder getAutoEncoder() { return autoencoder; }

	@Override
	public String getModelIdentifier() { return modelIdentifier; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Audio at another sample rate than the autoencoder's is resampled to it first. The
	 * autoencoder is given samples and not a rate, so it would otherwise hear such audio
	 * at the wrong pitch and speed.</p>
	 */
	@Override
	public PackedCollection computeFeatures(WaveData waveData) {
		WaveData audio = waveData.atRate(getAudioSampleRate(), Integer.MAX_VALUE);

		try {
			PackedCollection features = autoencoder.encode(cp(audio.getData())).evaluate();
			int bins = features.getShape().length(1);
			int frames = features.getShape().length(2);
			return cp(features.reshape(bins, frames)).transpose().evaluate();
		} finally {
			if (audio != waveData) audio.destroy();
		}
	}

	@Override
	public int getAudioSampleRate() {
		return (int) autoencoder.getSampleRate();
	}

	@Override
	public double getFeatureSampleRate() {
		return autoencoder.getLatentSampleRate();
	}

	/**
	 * Returns the autoencoder's downsampling ratio, the number of audio frames that make up
	 * one latent frame: {@code sampleRate / latentSampleRate}, rounded up. This is the
	 * shortest clip that yields at least one valid feature frame, so
	 * {@link org.almostrealism.audio.data.WaveDetailsFactory} pads only a clip shorter than a
	 * single latent frame and passes every other clip to the encoder as it is.
	 *
	 * <p>The maximum duration is deliberately not used: padding every clip up to it would
	 * analyse a drum hit as a full-length clip of mostly silence, costing far more compute and
	 * memory and leaving an embedding dominated by the silence.</p>
	 *
	 * @return the encoder's downsampling ratio in audio frames, at least one
	 */
	@Override
	public int getMinimumAnalysisFrames() {
		double ratio = autoencoder.getSampleRate() / autoencoder.getLatentSampleRate();
		// The tolerance keeps an exact ratio that floating point overshoots from rounding up a frame.
		return Math.max(1, (int) Math.ceil(ratio - 1e-9));
	}
}
