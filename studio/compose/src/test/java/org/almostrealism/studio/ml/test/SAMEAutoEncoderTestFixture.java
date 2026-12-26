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

package org.almostrealism.studio.ml.test;

import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.ResamplingConfig;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.audio.PatchedPretransform;
import org.almostrealism.ml.audio.SAMEAutoEncoder;
import org.almostrealism.ml.audio.SoftNormBottleneck;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Builds small {@link SAMEAutoEncoder}s over synthetic weights for the tests of this module: a
 * two-sample patch, stride-two resampling blocks with two layers each, and a latent of the
 * requested width, so that every sample of the decoded audio spans four latent-frame samples.
 */
public class SAMEAutoEncoderTestFixture implements CodeFeatures {

	/** Audio channels of the small autoencoder. */
	public static final int CHANNELS = 2;

	/** Samples folded per frame by the pretransform. */
	public static final int PATCH = 2;

	/**
	 * Scale of the decoder's residual writes in a {@link #quietAutoEncoder quiet} autoencoder,
	 * keeping the decoded audio well inside {@code [-1, 1]}.
	 */
	private static final double QUIET_GAIN = 0.03;

	/**
	 * A small autoencoder over unseeded standard normal weights.
	 *
	 * @param latent the number of latent channels
	 * @return the autoencoder
	 */
	public SAMEAutoEncoder autoencoder(int latent) {
		return autoencoder(latent, null, 1.0);
	}

	/**
	 * A small autoencoder over weights drawn from {@code random}, whose decoder's residual writes
	 * are scaled down so that decoded audio stays well inside {@code [-1, 1]}. A test comparing
	 * generated audio needs that headroom: a decoder that saturates a generator's clamp would make
	 * unequal latents decode to equal audio.
	 *
	 * @param latent the number of latent channels
	 * @param random the source of every weight
	 * @return the autoencoder
	 */
	public SAMEAutoEncoder quietAutoEncoder(int latent, Random random) {
		return autoencoder(latent, random, QUIET_GAIN);
	}

	/**
	 * Builds the autoencoder.
	 *
	 * @param latent       the number of latent channels
	 * @param random       the source of every weight, or {@code null} for unseeded draws
	 * @param residualGain the scale of the decoder's residual writes
	 * @return the autoencoder
	 */
	protected SAMEAutoEncoder autoencoder(int latent, Random random, double residualGain) {
		ResamplingConfig encoder = new ResamplingConfig(4, 8, 2, 4, 2, 4, 2,
				true, true, true, 2.0, 1, ResamplingConfig.AttentionWindow.CHUNKED);
		ResamplingConfig decoder = new ResamplingConfig(8, 4, 2, 4, 2, 4, 2,
				false, true, true, 2.0, 3, ResamplingConfig.AttentionWindow.CHUNKED);

		Map<String, PackedCollection> w = new HashMap<>();
		encoder.weightShapes("encoder.layers.0").forEach((key, dims) -> w.put(key, randn(random, dims.extent())));
		decoder.weightShapes("decoder.layers.3").forEach((key, dims) -> {
			PackedCollection weight = randn(random, dims.extent());
			w.put(key, residualGain != 1.0 && writesResidual(key)
					? cp(weight).multiply(residualGain).evaluate() : weight);
		});

		int dim = encoder.getOutChannels();
		w.put("encoder.layers.2.weight", randn(random, latent, dim));
		w.put("encoder.layers.2.bias", randn(random, latent));
		w.put("decoder.layers.1.weight", randn(random, dim, latent));
		w.put("decoder.layers.1.bias", randn(random, dim));
		w.put("bottleneck.scaling_factor", randn(random, 1, latent, 1));
		w.put("bottleneck.bias", randn(random, 1, latent, 1));
		w.put("bottleneck.running_std", new PackedCollection(shape(1)).fill(1.5));

		StateDictionary weights = new StateDictionary(w);
		return new SAMEAutoEncoder(weights, new PatchedPretransform(CHANNELS, PATCH),
				encoder, decoder, latent, new SoftNormBottleneck(weights, latent));
	}

	/**
	 * A standard normal weight of the given shape.
	 *
	 * @param random the source of the draws, or {@code null} for unseeded draws
	 * @param dims   the weight dimensions
	 * @return the weight
	 */
	protected PackedCollection randn(Random random, int... dims) {
		PackedCollection weight = new PackedCollection(shape(dims));
		return random == null ? weight.randnFill() : weight.randnFill(random);
	}

	/**
	 * Whether a decoder weight writes into the residual stream, which is the path whose scale sets
	 * the magnitude of the decoded audio.
	 *
	 * @param key the weight key
	 * @return whether the weight writes into the residual stream
	 */
	protected boolean writesResidual(String key) {
		return key.contains(".mapping.") || key.endsWith(".new_tokens") ||
				key.contains(".self_attn.to_out.") || key.contains(".ff.ff.2.");
	}
}
