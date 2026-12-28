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

import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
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
	 * at the wrong pitch and speed. The conversion is given to the autoencoder as part of its
	 * input computation, so the converted audio is never held apart from it.</p>
	 *
	 * <p>The autoencoder's output is evaluated before it is transposed because an autoencoder's
	 * encoding is opaque: its shape is known only once it has been computed.</p>
	 */
	@Override
	public PackedCollection computeFeatures(WaveData waveData) {
		return encodeFeatures(autoencoder, waveData.atRate(getAudioSampleRate(), Integer.MAX_VALUE)).evaluate();
	}

	/**
	 * Returns the computation of the features of the given audio under the given autoencoder:
	 * its encoding, transposed to {@code [frames, bins]}. The audio is given to the autoencoder
	 * as a computation, so whatever produces it (a rate conversion, a conforming to a fixed
	 * input shape) is computed as the autoencoder's input. The encoding itself is computed here,
	 * because an autoencoder's encoding is opaque and its shape is known only once it has been
	 * computed; the transposition is left to the caller to evaluate.
	 *
	 * <p>A subclass that encodes through another autoencoder of the same model (for example one
	 * compiled for a shorter clip) computes its features with this, so every provider turns an
	 * encoding into features the same way. The returned computation reads the encoding, which an
	 * autoencoder may write into a buffer it reuses, so it is evaluated before the autoencoder
	 * encodes again.</p>
	 *
	 * @param encoder the autoencoder to encode the audio with
	 * @param audio   the audio, in the shape {@code encoder} takes
	 * @return the computation of the features, {@code [frames, bins]}
	 */
	protected CollectionProducer encodeFeatures(AutoEncoder encoder, Producer<PackedCollection> audio) {
		PackedCollection latent = encoder.encode(audio).evaluate();
		int bins = latent.getShape().length(1);
		int frames = latent.getShape().length(2);
		return cp(latent.reshape(bins, frames)).transpose();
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
