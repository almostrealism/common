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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.ml.StateDictionary;

import java.util.HashMap;
import java.util.Map;

/**
 * The encoder of a RAVE autoencoder: {@code [batch, 1, samples]} mono audio to the
 * {@code [batch, 2 * latentSize, frames]} parameters of the latent posterior, its mean in the
 * first {@code latentSize} channels and its scale in the rest ({@link Rave#posteriorMean},
 * {@link Rave#posteriorStd}).
 *
 * <p>The chain, each unit a layer of {@code rave.pdsl}: the analysis half of the multiband
 * filter bank; a projection from the bands to the capacity ({@code encoder.encoder.net.0}); one
 * stage per ratio, each a batch normalization ({@code net.1 + 3i}), a leaky ReLU and a strided
 * convolution ({@code net.3 + 3i}) that divides the length by the ratio and doubles the width;
 * and the output, a leaky ReLU and a grouped convolution ({@code net.<3n + 2>}).</p>
 *
 * @see RaveConfig
 * @see RaveDecoder
 */
public class RaveEncoder extends RaveCodec {

	/**
	 * Creates the encoder.
	 *
	 * @param config  the configuration
	 * @param weights the weights, in the published naming
	 * @param batch   the batch size
	 * @param samples the number of audio samples, a multiple of {@link RaveConfig#getHopLength()}
	 * @throws IllegalArgumentException if the length is not a whole number of latent frames
	 */
	public RaveEncoder(RaveConfig config, StateDictionary weights, int batch, int samples) {
		super(new TraversalPolicy(batch, 1, samples), config, weights);
		if (samples % config.getHopLength() != 0) {
			throw new IllegalArgumentException(samples + " samples are not a whole number of "
					+ config.getHopLength() + "-sample latent frames");
		}

		Map<String, Object> analysis = new HashMap<>();
		analysis.put("bank", bank());
		addUnit("rave_multiband_analysis", analysis);

		Map<String, Object> projection = new HashMap<>();
		projection.put("conv_weight", convolution(config.encoderLayer(0),
				config.getCapacity(), config.getBands(), RaveConfig.PROJECTION_KERNEL));
		projection.put("kernel", RaveConfig.PROJECTION_KERNEL);
		addUnit("rave_projection", projection);

		int[] ratios = config.getRatios();
		for (int i = 0; i < ratios.length; i++) {
			String norm = config.encoderLayer(1 + 3 * i);
			Map<String, Object> stage = new HashMap<>();
			stage.put("norm_weight", weights.require(norm + ".weight"));
			stage.put("norm_bias", weights.require(norm + ".bias"));
			stage.put("norm_mean", weights.require(norm + ".running_mean"));
			stage.put("norm_var", weights.require(norm + ".running_var"));
			stage.put("epsilon", RaveConfig.BATCH_NORM_EPSILON);
			stage.put("slope", RaveConfig.LEAKY_SLOPE);
			stage.put("conv_weight", convolution(config.encoderLayer(3 + 3 * i),
					config.width(i + 1), config.width(i), 2 * ratios[i] + 1));
			stage.put("ratio", ratios[i]);
			addUnit("rave_encoder_stage", stage);
		}

		Map<String, Object> output = new HashMap<>();
		output.put("slope", RaveConfig.LEAKY_SLOPE);
		output.put("conv_weight", convolution(config.encoderLayer(3 * ratios.length + 2),
				2 * config.getLatentSize(), config.width(ratios.length) / 2, RaveConfig.LATENT_KERNEL));
		output.put("kernel", RaveConfig.LATENT_KERNEL);
		addUnit("rave_encoder_output", output);
	}
}
