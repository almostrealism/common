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

import org.almostrealism.collect.PackedCollection;

import java.util.Set;

/**
 * Provider of feature vectors computed from audio data.
 *
 * <p>WaveDataFeatureProvider defines an interface for extracting feature representations
 * from audio data, typically used for audio similarity comparison, classification,
 * or machine learning applications. Features might include spectral characteristics,
 * MFCCs, or other audio descriptors.</p>
 *
 * @see WaveDetails
 * @see WaveDetailsFactory
 */
public interface WaveDataFeatureProvider {
	/**
	 * Computes feature vectors for the given wave data provider, resampling to the expected audio sample rate.
	 *
	 * @param provider the audio provider to extract features from
	 * @return feature vector as a PackedCollection
	 */
	default PackedCollection computeFeatures(WaveDataProvider provider) {
		return computeFeatures(provider.get(getAudioSampleRate()));
	}

	/**
	 * Computes feature vectors directly from the given WaveData.
	 *
	 * <p>The result must not share memory with {@code waveData}: a caller that padded the
	 * audio for this call releases the padded copy as soon as it returns.</p>
	 *
	 * @param waveData the audio data to extract features from
	 * @return feature vector as a PackedCollection
	 */
	PackedCollection computeFeatures(WaveData waveData);

	/**
	 * Returns the expected audio sample rate in Hz for input to this feature provider.
	 *
	 * @return required audio sample rate in Hz
	 */
	int getAudioSampleRate();

	/**
	 * Returns the sample rate of the output feature vectors in frames per second.
	 *
	 * @return feature sample rate in frames per second
	 */
	double getFeatureSampleRate();

	/**
	 * Returns the minimum number of audio frames, at this provider's
	 * {@link #getAudioSampleRate() sample rate}, that {@link #computeFeatures(WaveData)}
	 * needs in order to produce at least one feature frame.
	 *
	 * <p>A provider whose analysis window, hop or encoder downsampling ratio spans more than a
	 * single sample reports that span here: the smallest input that yields one valid feature
	 * frame, never a maximum or preferred clip length. A caller analysing a shorter clip pads
	 * it up to this length rather than asking the provider for features it cannot compute,
	 * and passes every clip at least this long unpadded. Feeding a clip shorter than this to
	 * {@link #computeFeatures(WaveData)} may yield no feature frames or fail outright, which
	 * is why {@link WaveDetailsFactory#forExisting(WaveDetails)} pads to this minimum.</p>
	 *
	 * <p>The default is {@code 1}: a provider with no minimum analyses any non-empty clip.</p>
	 *
	 * @return the minimum analysis length in audio frames, at least one
	 */
	default int getMinimumAnalysisFrames() {
		return 1;
	}

	/**
	 * Returns the identifier of the model that produces this provider's features.
	 *
	 * <p>This is the provenance recorded alongside every feature set a provider
	 * computes: the string the application supplies for the model it loaded (for
	 * example the model asset name). It is the key under which features and the
	 * similarities derived from them are stored on a {@link WaveDetails}, so that
	 * features produced by one model can sit beside features produced by another
	 * without being mistaken for each other.</p>
	 *
	 * <p>This is a required part of the contract rather than a default: a provider
	 * that cannot name its model has no provenance to record.</p>
	 *
	 * @return the model identifier; never {@code null}
	 * @see WaveFeatures
	 */
	String getModelIdentifier();

	/**
	 * Returns the identifiers of earlier analyses this provider's features replace
	 * because those features were wrong, such as features computed from audio at a
	 * sample rate the model does not expect.
	 *
	 * <p>Features of another model are otherwise kept, so a person can return to an
	 * application version that uses them. Features stored under one of these
	 * identifiers are of no use to any version, so they are dropped, with the
	 * similarities derived from them, when this provider's features are recorded.</p>
	 *
	 * @return the replaced identifiers; empty by default
	 */
	default Set<String> getReplacedModelIdentifiers() {
		return Set.of();
	}
}
