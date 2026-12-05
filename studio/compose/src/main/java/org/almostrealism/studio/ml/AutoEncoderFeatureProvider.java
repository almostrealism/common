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

	@Override
	public PackedCollection computeFeatures(WaveData waveData) {
		PackedCollection features = autoencoder.encode(cp(waveData.getData())).evaluate();
		int bins = features.getShape().length(1);
		int frames = features.getShape().length(2);
		return cp(features.reshape(bins, frames)).transpose().evaluate();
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
	 * Returns the fixed clip length, in audio frames, that the autoencoder's encoder was
	 * compiled for: {@code round(sampleRate * maximumDuration)}. The encoder consumes a
	 * fixed-size audio tensor, so a clip shorter than this cannot be encoded as it is; by
	 * reporting the full clip length here, {@link org.almostrealism.audio.data.WaveDetailsFactory}
	 * pads a short sound with trailing silence up to it before encoding, which is why a very
	 * short sample is analysed once and kept rather than failing and being re-analysed.
	 *
	 * @return the encoder's compiled clip length in audio frames
	 */
	@Override
	public int getMinimumAnalysisFrames() {
		return (int) Math.round(autoencoder.getSampleRate() * autoencoder.getMaximumDuration());
	}
}
