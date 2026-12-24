/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.ml.rave;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Shared configuration and synthetic weights for the RAVE tests. The synthetic weights carry the
 * published names and shapes of {@link RaveConfig#checkpointShapes}, with values scaled so that
 * activations stay of order one through the network, and a multiband filter bank designed by
 * {@link org.almostrealism.layers.SignalLayerFeatures#pseudoQmfBank}.
 */
public abstract class RaveTestBase extends TestSuiteBase implements LayerFeatures, ModelTestFeatures {

	/**
	 * A small configuration with the structure of the published one: 4 bands, capacity 4,
	 * 4 latent channels, ratios 2 and 2 (16 samples per latent frame), residual dilations
	 * 1, 3, 5 and a noise generator of ratios 2, 2 with 3 bins per band.
	 *
	 * @return the configuration
	 */
	protected RaveConfig smallConfig() {
		return smallConfig(true);
	}

	/**
	 * The small configuration, with or without the noise branch.
	 *
	 * @param noise whether the decoder adds filtered noise
	 * @return the configuration
	 */
	protected RaveConfig smallConfig(boolean noise) {
		return new RaveConfig(44100, 4, 4, 4, new int[] { 2, 2 }, 3, new int[] { 1, 3, 5 },
				new int[] { 2, 2 }, 3, noise);
	}

	/**
	 * Designs the multiband filter bank of a configuration: 63 taps at 80 dB for 4 bands, and
	 * 511 taps at 100 dB (the published attenuation) for more.
	 *
	 * @param config the configuration
	 * @return the {@code [bands, taps]} bank
	 */
	protected PackedCollection bank(RaveConfig config) {
		return config.getBands() <= 4 ? pseudoQmfBank(config.getBands(), 63, 80)
				: pseudoQmfBank(config.getBands(), 511, 100);
	}

	/**
	 * Returns synthetic weights for a configuration under the published names: every parameter
	 * of {@link RaveConfig#checkpointShapes} with uniformly random values, convolution weights
	 * scaled by the inverse square root of their fan-in, weight-norm magnitudes in
	 * {@code [0.5, 1)}, batch-norm scales and variances in {@code [0.5, 1.5)} and its shifts and
	 * means in {@code [-0.1, 0.1)}.
	 *
	 * @param config the configuration
	 * @param bank   the multiband filter bank
	 * @param seed   the seed of the values
	 * @return the weights
	 */
	protected StateDictionary syntheticWeights(RaveConfig config, PackedCollection bank, long seed) {
		Random random = new Random(seed);
		Map<String, PackedCollection> tensors = new HashMap<>();
		config.checkpointShapes(bank.getShape().length(1)).forEach((key, dims) -> {
			if (key.equals("pqmf.hk")) {
				tensors.put(key, bank);
			} else if (key.endsWith(".weight_g")) {
				tensors.put(key, uniform(random, 0.5, 1.0, dims));
			} else if (key.endsWith("running_var") || (dims.length == 1 && key.endsWith(".weight"))) {
				tensors.put(key, uniform(random, 0.5, 1.5, dims));
			} else if (dims.length == 1) {
				tensors.put(key, uniform(random, -0.1, 0.1, dims));
			} else {
				double scale = 1.0 / Math.sqrt((double) dims[1] * dims[2]);
				tensors.put(key, uniform(random, -scale, scale, dims));
			}
		});
		return new StateDictionary(tensors);
	}

	/**
	 * Returns a collection of uniformly random values in {@code [low, high)}.
	 *
	 * @param random the source of the values
	 * @param low    the lower bound
	 * @param high   the upper bound
	 * @param dims   the shape
	 * @return the collection
	 */
	protected PackedCollection uniform(Random random, double low, double high, int... dims) {
		PackedCollection unit = new PackedCollection(shape(dims)).randFill(random);
		return cp(unit).multiply(c(high - low)).add(c(low)).reshape(shape(dims)).evaluate();
	}
}
