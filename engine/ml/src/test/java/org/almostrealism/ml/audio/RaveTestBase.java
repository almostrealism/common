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

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.SAMEResamplingTestBase;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.time.CosineModulatedFilterBank;
import org.junit.After;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Shared support of the {@link RaveAutoEncoder} tests: synthetic checkpoints with the names and
 * shapes of a published one, and a configuration small enough for quick tests.
 */
public abstract class RaveTestBase extends SAMEResamplingTestBase {

	/** The synthetic checkpoints of the running test, released when it ends. */
	private final List<StateDictionary> checkpoints = new ArrayList<>();

	/** The autoencoders of the running test, released when it ends. */
	private final List<RaveAutoEncoder> autoencoders = new ArrayList<>();

	/**
	 * Returns a configuration with every part of the published one, at a few channels: 32 samples per
	 * latent frame, from 4 sub-bands and stages of stride 4 and 2.
	 *
	 * @return the configuration
	 */
	protected RaveConfig smallConfig() {
		return new RaveConfig(4, 8, 4, new int[] {4, 2}, 3, 2, 5);
	}

	/**
	 * Creates random weights with the names and shapes of a published checkpoint. Magnitudes and
	 * variances are one, the filter bank is a real one, and the weights of the plain convolutions are
	 * scaled so that a signal keeps its level.
	 *
	 * @param config the configuration
	 * @param seed   the random seed
	 * @return the checkpoint, released when the test ends
	 */
	protected StateDictionary syntheticCheckpoint(RaveConfig config, long seed) {
		Random random = new Random(seed);
		Map<String, PackedCollection> weights = new HashMap<>();
		config.weightShapes().forEach((key, shape) -> {
			if (RaveConfig.FILTER_BANK.equals(key)) {
				weights.put(key, new CosineModulatedFilterBank(config.getBands(), config.getTapsPerBand())
						.getFilters().evaluate());
			} else if (key.endsWith(".weight_g") || key.endsWith(".running_var")) {
				weights.put(key, new PackedCollection(shape).fill(1.0));
			} else {
				double scale = shape.getDimensions() < 2 ? 0.1 :
						1.0 / Math.sqrt(shape.length(1) * shape.length(2));
				weights.put(key, randn(shape, random).multiply(scale).evaluate());
			}
		});

		StateDictionary checkpoint = new StateDictionary(weights);
		checkpoints.add(checkpoint);
		return checkpoint;
	}

	/**
	 * Creates an autoencoder that is released when the test ends.
	 *
	 * @param config     the configuration
	 * @param checkpoint the weights
	 * @return the autoencoder
	 */
	protected RaveAutoEncoder autoencoder(RaveConfig config, StateDictionary checkpoint) {
		RaveAutoEncoder autoencoder = new RaveAutoEncoder(config, checkpoint);
		autoencoders.add(autoencoder);
		return autoencoder;
	}

	/**
	 * Creates uniform noise in {@code [-1, 1]}.
	 *
	 * @param shape the shape
	 * @param seed  the random seed
	 * @return the noise
	 */
	protected PackedCollection noise(TraversalPolicy shape, long seed) {
		return rand(shape, new Random(seed)).multiply(2.0).subtract(1.0).evaluate();
	}

	/** Releases the autoencoders, then the checkpoints, the finished test created. */
	@After
	public void releaseCheckpoints() {
		autoencoders.forEach(RaveAutoEncoder::destroy);
		autoencoders.clear();
		checkpoints.forEach(StateDictionary::destroy);
		checkpoints.clear();
	}
}
