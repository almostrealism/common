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

package org.almostrealism.studio.ml;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.ml.AudioModelStubs.StubAutoEncoder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that {@link AutoEncoderFeatureProvider} reports the provenance and rates of its
 * autoencoder and computes features by encoding wave data and transposing the latent from
 * {@code (bins, frames)} to {@code (frames, bins)}.
 */
public class AutoEncoderFeatureProviderTest extends TestSuiteBase {
	/**
	 * The provider echoes the autoencoder's sample rate (truncated to an int) and latent
	 * sample rate, and the model identifier and autoencoder it was constructed with.
	 */
	@Test(timeout = 60000)
	public void reportsIdentityAndRates() {
		StubAutoEncoder autoencoder = new StubAutoEncoder(44100.5, 21.5, 11.0);
		AutoEncoderFeatureProvider provider = new AutoEncoderFeatureProvider(autoencoder, "model-x");

		Assert.assertSame(autoencoder, provider.getAutoEncoder());
		Assert.assertEquals("model-x", provider.getModelIdentifier());
		Assert.assertEquals(44100, provider.getAudioSampleRate());
		Assert.assertEquals(21.5, provider.getFeatureSampleRate(), 0.0);
	}

	/**
	 * The minimum analysis length is the autoencoder's downsampling ratio (one latent frame of
	 * audio), not its maximum duration: a clip of that many frames already yields a feature
	 * frame, so only a shorter clip needs padding. A ratio that floating point represents
	 * inexactly is still reported as the exact frame count, and a fractional ratio rounds up.
	 */
	@Test(timeout = 60000)
	public void minimumAnalysisFramesIsTheDownsamplingRatio() {
		AutoEncoderFeatureProvider exact = new AutoEncoderFeatureProvider(
				new StubAutoEncoder(44100, 44100 / 2048.0, 11.0), "model-x");
		Assert.assertEquals(2048, exact.getMinimumAnalysisFrames());

		AutoEncoderFeatureProvider fractional = new AutoEncoderFeatureProvider(
				new StubAutoEncoder(44100, 21.5, 11.0), "model-x");
		Assert.assertEquals(2052, fractional.getMinimumAnalysisFrames());
		Assert.assertTrue("minimum must not be the maximum clip length",
				fractional.getMinimumAnalysisFrames() < 44100 * 11);
	}

	/**
	 * The computed features are the encoded latent reshaped to {@code (bins, frames)} and
	 * transposed to {@code (frames, bins)}.
	 */
	@Test(timeout = 60000)
	public void computesTransposedFeatures() {
		PackedCollection latent = pack(1, 2, 3, 4, 5, 6).reshape(shape(1, 3, 2));
		StubAutoEncoder autoencoder = new StubAutoEncoder(44100, 21.5, 11.0,
				input -> cp(latent), input -> input);
		AutoEncoderFeatureProvider provider = new AutoEncoderFeatureProvider(autoencoder, "model-x");

		PackedCollection features = provider.computeFeatures(new WaveData(pack(0, 0, 0, 0), 44100));

		Assert.assertArrayEquals(new int[] { 2, 3 }, features.getShape().extent());
		Assert.assertArrayEquals(new double[] { 1, 3, 5, 2, 4, 6 }, features.toArray(), 1e-5);
	}
}
