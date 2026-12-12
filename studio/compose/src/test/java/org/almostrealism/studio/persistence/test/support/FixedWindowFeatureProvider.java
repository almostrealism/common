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

package org.almostrealism.studio.persistence.test.support;

import org.almostrealism.CodeFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.collect.PackedCollection;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A feature provider with a fixed analysis window, for tests exercising how short audio
 * is handled. It produces one feature frame per {@code window} audio frames, so a clip
 * shorter than a single window yields no feature frames and
 * {@link #computeFeatures(WaveData)} fails outright — the same way an encoder compiled
 * for a fixed clip length rejects a clip that is too short.
 *
 * <p>Its {@link #getMinimumAnalysisFrames()} reports the window, so
 * {@link org.almostrealism.audio.data.WaveDetailsFactory} pads a shorter clip with
 * trailing silence up to one window before calling this provider, which is what lets a
 * very short sound be analysed once and kept.</p>
 */
public class FixedWindowFeatureProvider implements WaveDataFeatureProvider, CodeFeatures {

	/** Audio frames per feature frame; the minimum clip length that yields one feature frame. */
	private final int window;

	/** Number of feature bins per feature frame. */
	private final int bins;

	/** Sample rate of the audio this provider is applied to. */
	private final int sampleRate;

	/** Identifier of the model these features are attributed to. */
	private final String modelIdentifier;

	/** Number of times {@link #computeFeatures(WaveData)} has been invoked. */
	private final AtomicInteger computeCount = new AtomicInteger();

	/**
	 * Creates a fixed-window feature provider.
	 *
	 * @param window          audio frames per feature frame, and the minimum analysable clip length
	 * @param bins            feature bins per feature frame
	 * @param sampleRate      sample rate of the audio
	 * @param modelIdentifier the identifier recorded as the features' provenance
	 */
	public FixedWindowFeatureProvider(int window, int bins, int sampleRate, String modelIdentifier) {
		this.window = window;
		this.bins = bins;
		this.sampleRate = sampleRate;
		this.modelIdentifier = modelIdentifier;
	}

	@Override
	public String getModelIdentifier() { return modelIdentifier; }

	@Override
	public int getAudioSampleRate() { return sampleRate; }

	@Override
	public double getFeatureSampleRate() { return sampleRate / (double) window; }

	@Override
	public int getMinimumAnalysisFrames() { return window; }

	/**
	 * Returns how many times {@link #computeFeatures(WaveData)} has been called on this
	 * provider, so a test can assert that already-analysed audio is not analysed again.
	 *
	 * @return the number of feature computations performed so far
	 */
	public int getComputeCount() { return computeCount.get(); }

	@Override
	public PackedCollection computeFeatures(WaveData waveData) {
		computeCount.incrementAndGet();
		int frames = waveData.getFrameCount() / window;

		// A clip shorter than one window has no feature frames; the zero-length range
		// then fails, exactly as a fixed-length encoder would on too-short audio.
		PackedCollection samples = waveData.getChannelData(0).range(shape(frames * bins), 0);
		// The magnitudes are computed into new memory, as the provider contract requires.
		return cp(samples).abs().reshape(frames, bins, 1).evaluate();
	}
}
