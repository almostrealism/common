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

package org.almostrealism.ml.sovits;

import io.almostrealism.collect.TraversalPolicy;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The hyperparameters of the so-vits-svc synthesizer (the 4.1 generation, whose default
 * configuration template is reproduced by {@link #published()}), and the names and shapes of the
 * weights its inference path reads, in the published checkpoint layout.
 *
 * <p>The synthesizer consumes frame-rate speech-content features ({@link #getContentChannels()}
 * channels, one frame per {@link #getHopLength()} output samples), a pitch track and a voicing
 * flag per frame, and a speaker identity, and produces a waveform at
 * {@link #getSampleRate()}. See {@link SoVitsModel} for the stages and
 * {@code engine/ml/docs/so-vits-svc.md} for the published sources each value comes from.</p>
 *
 * <p>Weight-normalised convolutions are listed by their stored magnitude ({@code weight_g}) and
 * direction ({@code weight_v}) parameters, as the published checkpoints hold them. Parameters only
 * the training path reads (the posterior encoder {@code enc_q.*}) and the optional automatic pitch
 * predictor ({@code f0_decoder.*}) are not part of {@link #weightShapes()}; they are named by
 * {@link #inferenceUnusedPrefixes()}.</p>
 */
public class SoVitsConfig {

	/** Number of coarse pitch bins of the pitch embedding. */
	public static final int PITCH_BINS = 256;

	/** Lowest pitch, in Hz, mapped to its own coarse bin. */
	public static final double PITCH_MIN = 50.0;

	/** Highest pitch, in Hz, mapped to its own coarse bin. */
	public static final double PITCH_MAX = 1100.0;

	/**
	 * Factor of the natural-logarithm mel scale the coarse pitch bins are spaced on,
	 * {@code mel = factor * ln(1 + f / 700)}; the published code uses exactly this value.
	 */
	public static final double PITCH_MEL_FACTOR = 1127.0;

	/** Kernel of the content projection {@code pre}. */
	public static final int CONTENT_KERNEL = 5;

	/** Kernel of the decoder's first and last convolutions. */
	public static final int DECODER_EDGE_KERNEL = 7;

	/** Kernel of the flow coupling networks. */
	public static final int FLOW_KERNEL = 5;

	/** Relative-position window of the content encoder's attention. */
	public static final int ATTENTION_WINDOW = 4;

	/** Leaky-rectifier slope inside the decoder. */
	public static final double DECODER_SLOPE = 0.1;

	/** Leaky-rectifier slope before the decoder's last convolution (the PyTorch default). */
	public static final double DECODER_FINAL_SLOPE = 0.01;

	/** Layer-normalization epsilon of the content encoder. */
	public static final double NORM_EPSILON = 1e-5;

	/** Amplitude of the sine excitation. */
	public static final double SINE_AMPLITUDE = 0.1;

	/** Standard deviation of the noise added to voiced excitation. */
	public static final double NOISE_STD = 0.003;

	/** Output sample rate. */
	private final int sampleRate;

	/** Content feature channels. */
	private final int contentChannels;

	/** Hidden channels of the content encoder and the flow networks. */
	private final int hiddenChannels;

	/** Latent channels. */
	private final int latentChannels;

	/** Feed-forward channels of the content encoder. */
	private final int filterChannels;

	/** Attention heads of the content encoder. */
	private final int heads;

	/** Layers of the content encoder. */
	private final int encoderLayers;

	/** Feed-forward kernel of the content encoder. */
	private final int encoderKernel;

	/** Number of affine couplings in the flow. */
	private final int flowCouplings;

	/** Number of gated layers in each coupling network (the published {@code n_flow_layer}). */
	private final int flowLayers;

	/** Rows of the speaker embedding table. */
	private final int speakers;

	/** Speaker embedding width. */
	private final int speakerChannels;

	/** Decoder channels before the first upsampling. */
	private final int upsampleInitialChannels;

	/** Decoder upsampling factors. */
	private final int[] upsampleRates;

	/** Decoder transposed-convolution kernels. */
	private final int[] upsampleKernels;

	/** Decoder residual-block kernels. */
	private final int[] residualKernels;

	/** Decoder residual-block dilations, one row per kernel. */
	private final int[][] residualDilations;

	/** Overtones of the harmonic source above the fundamental. */
	private final int overtones;

	/** Scale of the prior sample's noise at inference. */
	private final double noiseScale;

	/**
	 * Creates a configuration.
	 *
	 * @param sampleRate              output sample rate
	 * @param contentChannels         content feature channels
	 * @param hiddenChannels          hidden channels of the content encoder and flow networks
	 * @param latentChannels          latent channels (even)
	 * @param filterChannels          feed-forward channels of the content encoder
	 * @param heads                   attention heads (dividing {@code hiddenChannels})
	 * @param encoderLayers           layers of the content encoder
	 * @param encoderKernel           feed-forward kernel of the content encoder (odd)
	 * @param flowCouplings           affine couplings in the flow (four in every published version)
	 * @param flowLayers              gated layers of each coupling network ({@code n_flow_layer})
	 * @param speakers                rows of the speaker table
	 * @param speakerChannels         speaker embedding width
	 * @param upsampleInitialChannels decoder channels before the first upsampling, halved by each
	 * @param upsampleRates           decoder upsampling factors
	 * @param upsampleKernels         decoder transposed-convolution kernels
	 * @param residualKernels         decoder residual-block kernels
	 * @param residualDilations       decoder residual-block dilations, one row per kernel
	 * @param overtones               overtones of the harmonic source above the fundamental
	 * @param noiseScale              scale of the prior sample's noise
	 * @throws IllegalArgumentException if the values are inconsistent
	 */
	public SoVitsConfig(int sampleRate, int contentChannels, int hiddenChannels, int latentChannels,
						int filterChannels, int heads, int encoderLayers, int encoderKernel,
						int flowCouplings, int flowLayers, int speakers, int speakerChannels,
						int upsampleInitialChannels, int[] upsampleRates, int[] upsampleKernels,
						int[] residualKernels, int[][] residualDilations, int overtones,
						double noiseScale) {
		if (hiddenChannels % heads != 0) {
			throw new IllegalArgumentException(heads + " heads do not divide " + hiddenChannels + " channels");
		}

		if (latentChannels % 2 != 0) {
			throw new IllegalArgumentException("Latent channels must be even, not " + latentChannels);
		}

		if (upsampleRates.length != upsampleKernels.length || residualKernels.length != residualDilations.length) {
			throw new IllegalArgumentException("Decoder rates, kernels and dilations must correspond");
		}

		if ((upsampleInitialChannels >> upsampleRates.length) < 1) {
			throw new IllegalArgumentException(upsampleInitialChannels + " channels cannot be halved "
					+ upsampleRates.length + " times");
		}

		for (int i = 0; i < upsampleRates.length; i++) {
			if ((upsampleKernels[i] - upsampleRates[i]) % 2 != 0) {
				throw new IllegalArgumentException("Upsampling kernel " + upsampleKernels[i]
						+ " and rate " + upsampleRates[i] + " do not preserve an exact length");
			}
		}

		this.sampleRate = sampleRate;
		this.contentChannels = contentChannels;
		this.hiddenChannels = hiddenChannels;
		this.latentChannels = latentChannels;
		this.filterChannels = filterChannels;
		this.heads = heads;
		this.encoderLayers = encoderLayers;
		this.encoderKernel = encoderKernel;
		this.flowCouplings = flowCouplings;
		this.flowLayers = flowLayers;
		this.speakers = speakers;
		this.speakerChannels = speakerChannels;
		this.upsampleInitialChannels = upsampleInitialChannels;
		this.upsampleRates = upsampleRates.clone();
		this.upsampleKernels = upsampleKernels.clone();
		this.residualKernels = residualKernels.clone();
		this.residualDilations = Arrays.stream(residualDilations).map(int[]::clone).toArray(int[][]::new);
		this.overtones = overtones;
		this.noiseScale = noiseScale;
	}

	/**
	 * Returns the default configuration of the published 4.1 template: 44.1 kHz output with a
	 * hop of 512, 768-channel content features (the twelfth-layer ContentVec features), a
	 * 192-channel six-layer two-head encoder with a 768-channel feed-forward, a 192-channel
	 * latent, four couplings with four-layer networks, a 200-row table of 768-channel speaker embeddings, and the
	 * NSF-HiFi-GAN decoder with rates {@code [8, 8, 2, 2, 2]}, kernels {@code [16, 16, 4, 4, 4]},
	 * 512 initial channels, and residual kernels {@code [3, 7, 11]} with dilations
	 * {@code [1, 3, 5]}; eight overtones; prior noise scale 0.35.
	 *
	 * @return the published default configuration
	 */
	public static SoVitsConfig published() {
		int[] dilations = {1, 3, 5};
		return new SoVitsConfig(44100, 768, 192, 192, 768, 2, 6, 3, 4, 4, 200, 768,
				512, new int[] {8, 8, 2, 2, 2}, new int[] {16, 16, 4, 4, 4},
				new int[] {3, 7, 11}, new int[][] {dilations, dilations, dilations}, 8, 0.35);
	}

	/** Returns the output sample rate. */
	public int getSampleRate() { return sampleRate; }

	/** Returns the number of content feature channels. */
	public int getContentChannels() { return contentChannels; }

	/** Returns the hidden channels of the content encoder and the flow networks. */
	public int getHiddenChannels() { return hiddenChannels; }

	/** Returns the latent channels. */
	public int getLatentChannels() { return latentChannels; }

	/** Returns the feed-forward channels of the content encoder. */
	public int getFilterChannels() { return filterChannels; }

	/** Returns the number of attention heads. */
	public int getHeads() { return heads; }

	/** Returns the number of content encoder layers. */
	public int getEncoderLayers() { return encoderLayers; }

	/** Returns the feed-forward kernel of the content encoder. */
	public int getEncoderKernel() { return encoderKernel; }

	/** Returns the number of affine couplings in the flow. */
	public int getFlowCouplings() { return flowCouplings; }

	/** Returns the number of gated layers in each coupling network. */
	public int getFlowLayers() { return flowLayers; }

	/** Returns the number of rows of the speaker table. */
	public int getSpeakers() { return speakers; }

	/** Returns the speaker embedding width. */
	public int getSpeakerChannels() { return speakerChannels; }

	/** Returns the decoder channels before the first upsampling. */
	public int getUpsampleInitialChannels() { return upsampleInitialChannels; }

	/** Returns the number of decoder upsampling stages. */
	public int getUpsampleStages() { return upsampleRates.length; }

	/**
	 * Returns the upsampling factor of one decoder stage.
	 *
	 * @param stage the stage
	 * @return its factor
	 */
	public int getUpsampleRate(int stage) { return upsampleRates[stage]; }

	/**
	 * Returns the transposed-convolution kernel of one decoder stage.
	 *
	 * @param stage the stage
	 * @return its kernel
	 */
	public int getUpsampleKernel(int stage) { return upsampleKernels[stage]; }

	/** Returns the number of residual blocks per decoder stage. */
	public int getResidualBlocks() { return residualKernels.length; }

	/**
	 * Returns the kernel of one residual block of a stage.
	 *
	 * @param block the block within the stage
	 * @return its kernel
	 */
	public int getResidualKernel(int block) { return residualKernels[block]; }

	/**
	 * Returns the dilations of one residual block of a stage.
	 *
	 * @param block the block within the stage
	 * @return a copy of its dilations
	 */
	public int[] getResidualDilations(int block) { return residualDilations[block].clone(); }

	/** Returns the number of overtones of the harmonic source above the fundamental. */
	public int getOvertones() { return overtones; }

	/** Returns the number of harmonic-source components, the fundamental and its overtones. */
	public int getHarmonics() { return overtones + 1; }

	/** Returns the scale of the prior sample's noise. */
	public double getNoiseScale() { return noiseScale; }

	/** Returns the number of output samples per content frame, the product of the upsampling factors. */
	public int getHopLength() {
		return Arrays.stream(upsampleRates).reduce(1, (a, b) -> a * b);
	}

	/**
	 * Returns the channels of a decoder stage's output.
	 *
	 * @param stage the stage
	 * @return {@code upsampleInitialChannels / 2^(stage + 1)}
	 */
	public int getStageChannels(int stage) {
		return upsampleInitialChannels >> (stage + 1);
	}

	/**
	 * Returns the stride of the excitation convolution feeding a decoder stage: the product of the
	 * upsampling factors of the later stages, which brings the sample-rate excitation to the
	 * stage's rate.
	 *
	 * @param stage the stage
	 * @return the stride
	 */
	public int getExcitationStride(int stage) {
		int stride = 1;
		for (int i = stage + 1; i < upsampleRates.length; i++) stride *= upsampleRates[i];
		return stride;
	}

	/**
	 * Returns the kernel of the excitation convolution feeding a decoder stage: twice its stride,
	 * or one for the last stage, which runs at the sample rate.
	 *
	 * @param stage the stage
	 * @return the kernel
	 */
	public int getExcitationKernel(int stage) {
		return stage == upsampleRates.length - 1 ? 1 : 2 * getExcitationStride(stage);
	}

	/**
	 * Returns the checkpoint index of an affine coupling in the flow, whose published layout
	 * alternates couplings and parameterless channel flips.
	 *
	 * @param coupling the coupling
	 * @return its index in {@code flow.flows}
	 */
	public int getCouplingIndex(int coupling) {
		return 2 * coupling;
	}

	/**
	 * Returns the name prefixes of published parameters that inference does not read: the
	 * posterior encoder, used only in training, and the optional automatic pitch predictor.
	 *
	 * @return the prefixes
	 */
	public List<String> inferenceUnusedPrefixes() {
		return List.of("enc_q.", "f0_decoder.");
	}

	/**
	 * Returns the published name and shape of every parameter the inference path reads, in the
	 * order the stages use them.
	 *
	 * @return the weight shapes by name
	 */
	public Map<String, TraversalPolicy> weightShapes() {
		Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
		int h = hiddenChannels;
		shapes.put("emb_g.weight", new TraversalPolicy(speakers, speakerChannels));
		convolution(shapes, "pre", h, contentChannels, CONTENT_KERNEL, false);
		shapes.put("emb_uv.weight", new TraversalPolicy(2, h));
		shapes.put("enc_p.f0_emb.weight", new TraversalPolicy(PITCH_BINS, h));

		String encoder = "enc_p.enc_.";
		for (int i = 0; i < encoderLayers; i++) {
			String attention = encoder + "attn_layers." + i + ".";
			for (String projection : List.of("conv_q", "conv_k", "conv_v", "conv_o")) {
				convolution(shapes, attention + projection, h, h, 1, false);
			}

			shapes.put(attention + "emb_rel_k", new TraversalPolicy(1, 2 * ATTENTION_WINDOW + 1, h / heads));
			shapes.put(attention + "emb_rel_v", new TraversalPolicy(1, 2 * ATTENTION_WINDOW + 1, h / heads));
			layerNorm(shapes, encoder + "norm_layers_1." + i);
			convolution(shapes, encoder + "ffn_layers." + i + ".conv_1", filterChannels, h, encoderKernel, false);
			convolution(shapes, encoder + "ffn_layers." + i + ".conv_2", h, filterChannels, encoderKernel, false);
			layerNorm(shapes, encoder + "norm_layers_2." + i);
		}

		convolution(shapes, "enc_p.proj", 2 * latentChannels, h, 1, false);

		for (int c = 0; c < flowCouplings; c++) {
			String flow = "flow.flows." + getCouplingIndex(c) + ".";
			convolution(shapes, flow + "pre", h, latentChannels / 2, 1, false);
			for (int i = 0; i < flowLayers; i++) {
				convolution(shapes, flow + "enc.in_layers." + i, 2 * h, h, FLOW_KERNEL, true);
				int resSkip = i < flowLayers - 1 ? 2 * h : h;
				convolution(shapes, flow + "enc.res_skip_layers." + i, resSkip, h, 1, true);
			}

			convolution(shapes, flow + "enc.cond_layer", 2 * h * flowLayers, speakerChannels, 1, true);
			convolution(shapes, flow + "post", latentChannels / 2, h, 1, false);
		}

		shapes.put("dec.m_source.l_linear.weight", new TraversalPolicy(1, getHarmonics()));
		shapes.put("dec.m_source.l_linear.bias", new TraversalPolicy(1));
		for (int i = 0; i < upsampleRates.length; i++) {
			convolution(shapes, "dec.noise_convs." + i, getStageChannels(i), 1, getExcitationKernel(i), false);
		}

		convolution(shapes, "dec.conv_pre", upsampleInitialChannels, latentChannels, DECODER_EDGE_KERNEL, true);
		for (int i = 0; i < upsampleRates.length; i++) {
			int in = upsampleInitialChannels >> i;
			String up = "dec.ups." + i;
			shapes.put(up + ".weight_g", new TraversalPolicy(in, 1, 1));
			shapes.put(up + ".weight_v", new TraversalPolicy(in, getStageChannels(i), upsampleKernels[i]));
			shapes.put(up + ".bias", new TraversalPolicy(getStageChannels(i)));
		}

		for (int i = 0; i < upsampleRates.length; i++) {
			for (int j = 0; j < residualKernels.length; j++) {
				String block = "dec.resblocks." + (i * residualKernels.length + j) + ".";
				for (int k = 0; k < residualDilations[j].length; k++) {
					convolution(shapes, block + "convs1." + k, getStageChannels(i), getStageChannels(i),
							residualKernels[j], true);
					convolution(shapes, block + "convs2." + k, getStageChannels(i), getStageChannels(i),
							residualKernels[j], true);
				}
			}
		}

		convolution(shapes, "dec.conv_post", 1, getStageChannels(upsampleRates.length - 1),
				DECODER_EDGE_KERNEL, true);
		convolution(shapes, "dec.cond", upsampleInitialChannels, speakerChannels, 1, false);
		return shapes;
	}

	/**
	 * Adds the parameters of one convolution with a bias.
	 *
	 * @param shapes         the shapes to add to
	 * @param prefix         the convolution's name
	 * @param out            output channels
	 * @param in             input channels
	 * @param kernel         kernel size
	 * @param weightNormed   whether the weight is stored as magnitude and direction
	 */
	private void convolution(Map<String, TraversalPolicy> shapes, String prefix,
									int out, int in, int kernel, boolean weightNormed) {
		if (weightNormed) {
			shapes.put(prefix + ".weight_g", new TraversalPolicy(out, 1, 1));
			shapes.put(prefix + ".weight_v", new TraversalPolicy(out, in, kernel));
		} else {
			shapes.put(prefix + ".weight", new TraversalPolicy(out, in, kernel));
		}

		shapes.put(prefix + ".bias", new TraversalPolicy(out));
	}

	/**
	 * Adds the parameters of one channel layer normalization.
	 *
	 * @param shapes the shapes to add to
	 * @param prefix the normalization's name
	 */
	private void layerNorm(Map<String, TraversalPolicy> shapes, String prefix) {
		shapes.put(prefix + ".gamma", new TraversalPolicy(hiddenChannels));
		shapes.put(prefix + ".beta", new TraversalPolicy(hiddenChannels));
	}
}
