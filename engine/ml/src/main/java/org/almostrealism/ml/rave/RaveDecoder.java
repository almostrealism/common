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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;

import java.util.HashMap;
import java.util.Map;

/**
 * The decoder of a RAVE autoencoder: a {@code [batch, latentSize, frames]} latent to
 * {@code [batch, 1, frames * hopLength]} mono audio.
 *
 * <p>The chain, each unit a layer of {@code rave.pdsl}: a projection from the latent to the
 * widest width ({@code decoder.net.0}); one stage per ratio, deepest first, each an upsampling
 * unit ({@code decoder.net.<1 + 2s>.net.1}) that multiplies the length by the ratio and halves
 * the width, then one residual layer per dilation ({@code decoder.net.<2 + 2s>}); the synthesis
 * of the bands from three branches ({@code decoder.synth.branches.0}, {@code .1} and {@code .2}):
 * {@code tanh(waveform) * loudness + noise}; and the synthesis half of the multiband filter bank.</p>
 *
 * <p>The noise branch shapes a uniform noise signal in {@code [-1, 1)} with filters the network
 * predicts per frame. The noise is a producer supplied by the caller
 * ({@link Rave#uniformNoise}), {@code [batch, noiseFrames, bands, noiseFrameLength]}, so a run is
 * reproducible from its noise and a reference run's noise can be supplied to compare against
 * it.</p>
 *
 * @see RaveConfig
 * @see RaveEncoder
 */
public class RaveDecoder extends RaveCodec {

	/**
	 * Creates the decoder.
	 *
	 * @param config  the configuration
	 * @param weights the weights, in the published naming
	 * @param batch   the batch size
	 * @param frames  the number of latent frames
	 * @param noise   the uniform noise of the noise branch, of {@link RaveConfig#noiseShape} elements, or
	 *                {@code null} when the configuration does not use noise
	 * @throws IllegalArgumentException if noise is required and missing
	 */
	public RaveDecoder(RaveConfig config, StateDictionary weights, int batch, int frames,
					   Producer<PackedCollection> noise) {
		super(new TraversalPolicy(batch, config.getLatentSize(), frames), config, weights);
		if (config.isUseNoise() && noise == null) {
			throw new IllegalArgumentException("the configuration uses noise, but none was supplied");
		}

		int[] ratios = config.getRatios();
		int stages = ratios.length;

		Map<String, Object> projection = new HashMap<>();
		projection.put("conv_weight", convolution(config.decoderLayer(0),
				config.width(stages), config.getLatentSize(), RaveConfig.PROJECTION_KERNEL));
		projection.put("kernel", RaveConfig.PROJECTION_KERNEL);
		addUnit("rave_projection", projection);

		int[] dilations = config.getDilations();
		for (int s = 0; s < stages; s++) {
			int in = config.width(stages - s);
			int out = config.width(stages - s - 1);
			// TODO(review): verify the reversed ratio order; the v1 reference decoder may iterate ratios in encoder order
			int ratio = ratios[stages - 1 - s];

			Map<String, Object> upsample = new HashMap<>();
			upsample.put("slope", RaveConfig.LEAKY_SLOPE);
			upsample.put("up_weight", convolution(config.decoderLayer(1 + 2 * s) + ".net.1", in, out, 2 * ratio));
			upsample.put("ratio", ratio);
			addUnit("rave_upsample", upsample);

			for (int layer = 0; layer < dilations.length; layer++) {
				Map<String, Object> residual = new HashMap<>();
				residual.put("slope", RaveConfig.LEAKY_SLOPE);
				residual.put("conv1_weight", convolution(config.residualConvolution(s, layer, 0),
						out, out, config.getResidualKernel()));
				residual.put("conv2_weight", convolution(config.residualConvolution(s, layer, 1),
						out, out, config.getResidualKernel()));
				residual.put("kernel", config.getResidualKernel());
				residual.put("dilation", dilations[layer]);
				addUnit("rave_residual_layer", residual);
			}
		}

		int width = config.width(0);
		Map<String, Object> synthesis = new HashMap<>();
		synthesis.put("wave_weight", convolution(config.synthesisBranch(0),
				config.getBands(), width, RaveConfig.PROJECTION_KERNEL));
		synthesis.put("wave_kernel", RaveConfig.PROJECTION_KERNEL);
		synthesis.put("loud_weight", repeatRows(convolution(config.synthesisBranch(1),
				1, width, RaveConfig.SMALL_KERNEL), config.getBands()));
		synthesis.put("loud_kernel", RaveConfig.SMALL_KERNEL);
		if (config.isUseNoise()) {
			synthesis.put("noise", noiseBranch(noise));
			addUnit("rave_synthesis_with_noise", synthesis);
		} else {
			addUnit("rave_synthesis", synthesis);
		}

		Map<String, Object> bank = new HashMap<>();
		bank.put("bank", bank());
		addUnit("rave_multiband_synthesis", bank);
	}

	/**
	 * Builds the noise branch for the current output shape, {@code [batch, width, T]}: the noise
	 * generator's hidden convolutions, each with a leaky ReLU, then {@code rave_noise_synthesis}.
	 * The generator's convolutions have no bias, and the constant offset the reference subtracts
	 * from the last one's output is bound as that convolution's bias.
	 *
	 * @param noise the uniform noise
	 * @return the noise branch
	 */
	private Block noiseBranch(Producer<PackedCollection> noise) {
		int batch = getInputShape().length(0);
		int[] ratios = config.getNoiseRatios();
		int width = config.width(0);
		int amplitudes = config.getBands() * config.getNoiseBands();
		int frameLength = config.getNoiseFrameLength();

		SequentialBlock branch = new SequentialBlock(getOutputShape());
		for (int i = 0; i < ratios.length - 1; i++) {
			Map<String, Object> stage = new HashMap<>();
			stage.put("conv_weight", convolution(config.noiseConvolution(i), width, width, RaveConfig.SMALL_KERNEL));
			stage.put("kernel", RaveConfig.SMALL_KERNEL);
			stage.put("ratio", ratios[i]);
			stage.put("slope", RaveConfig.LEAKY_SLOPE);
			branch.add(buildUnit("rave_noise_stage", branch.getOutputShape(), stage));
		}

		int last = ratios.length - 1;
		int frames = branch.getOutputShape().length(2) / ratios[last];
		TraversalPolicy expected = new TraversalPolicy(batch, frames, config.getBands(), frameLength);
		if (shape(noise).getTotalSize() != expected.getTotalSize()) {
			throw new IllegalArgumentException("noise has shape " + shape(noise) + " but " + expected
					+ " is expected");
		}

		Map<String, Object> synthesis = new HashMap<>();
		synthesis.put("conv_weight", convolution(config.noiseConvolution(last), amplitudes, width, RaveConfig.SMALL_KERNEL));
		synthesis.put("conv_bias", new PackedCollection(shape(amplitudes)).fill(RaveConfig.NOISE_OFFSET));
		synthesis.put("kernel", RaveConfig.SMALL_KERNEL);
		synthesis.put("ratio", ratios[last]);
		synthesis.put("batch", batch);
		synthesis.put("frames", frames);
		synthesis.put("bands", config.getBands());
		synthesis.put("noise_bands", config.getNoiseBands());
		synthesis.put("frame_length", frameLength);
		synthesis.put("basis", zeroPhaseImpulseResponseBasis(config.getNoiseBands(), frameLength));
		synthesis.put("noise", noise);
		branch.add(buildUnit("rave_noise_synthesis", branch.getOutputShape(), synthesis));
		return branch;
	}

	/**
	 * Returns a weight with its single output row repeated {@code rows} times: the loudness
	 * convolution's one-channel envelope, computed once per band so that it multiplies every band
	 * element-wise. The copy is the framework's repeat, computed on the device by
	 * {@link #materialize}.
	 *
	 * @param weight the {@code [1, in, kernel]} weight
	 * @param rows   the number of rows
	 * @return the {@code [rows, in, kernel]} weight
	 */
	private PackedCollection repeatRows(PackedCollection weight, int rows) {
		TraversalPolicy rowShape = weight.getShape();
		return materialize(cp(weight.reshape(shape(rowShape.getTotalSize()))).repeat(rows)
				.reshape(shape(rows, rowShape.length(1), rowShape.length(2))));
	}
}
