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

import java.util.Arrays;

/**
 * The architecture of a {@link LatentDiffusionUNet}: the conditional U-Net of latent diffusion
 * models, as the widely used {@code UNet2DConditionModel} module describes it and as text-to-audio
 * latent diffusion models built on mel-spectrogram autoencoders publish it.
 *
 * <p>The network has {@link #getLevels()} resolution levels, each with its own
 * {@link #getChannels(int) channels}. Each level of the encoder half runs
 * {@link #getLayersPerBlock()} residual blocks, each followed by a spatial transformer when the level
 * has cross-attention, and every level but the last halves the map with a strided convolution. A
 * middle block (residual block, spatial transformer, residual block) joins
 * the halves, and the decoder half mirrors the encoder with one more residual block per level, each
 * taking a skip connection from the encoder half, and an upsampler on every level but the last.</p>
 *
 * <p>Every residual block receives the timestep embedding, {@link #getTimeEmbedDim()} wide, and every
 * spatial transformer attends to a context of {@link #getContextLength()} tokens of
 * {@link #getCrossAttentionDim()} features. The number of attention heads is given per level; the
 * head width is the level's channels divided by its heads.</p>
 *
 * <p>Instances are immutable; {@link #tango(int)} describes the published Tango U-Net, and the
 * constructor any other size, such as the small synthetic configurations the tests use.</p>
 */
public final class LatentDiffusionUNetConfig {

	/** The channels of the latent the network denoises. */
	private final int inChannels;

	/** The channels of the network's prediction. */
	private final int outChannels;

	/** The channels of each resolution level, from the full-resolution level down. */
	private final int[] blockOutChannels;

	/** Whether each resolution level has spatial transformers with cross-attention. */
	private final boolean[] crossAttention;

	/** The attention heads of each resolution level. */
	private final int[] attentionHeads;

	/** The residual blocks of each encoder level; each decoder level has one more. */
	private final int layersPerBlock;

	/** The number of groups of every group normalization. */
	private final int normGroups;

	/** The epsilon of the residual blocks' and the output stage's group normalizations. */
	private final double normEpsilon;

	/** The epsilon of the spatial transformers' group normalizations. */
	private final double transformerNormEpsilon;

	/** The epsilon of the transformer blocks' LayerNorms. */
	private final double layerNormEpsilon;

	/** The features of each context token. */
	private final int crossAttentionDim;

	/** The number of context tokens. */
	private final int contextLength;

	/** The height of the latent. */
	private final int latentHeight;

	/** The width of the latent. */
	private final int latentWidth;

	/** Whether the timestep features hold the cosines before the sines. */
	private final boolean flipSinToCos;

	/** The shift applied to the frequency spacing of the timestep features. */
	private final double freqShift;

	/** The number of timesteps of the training schedule. */
	private final int trainTimesteps;

	/**
	 * Creates a configuration.
	 *
	 * @param inChannels             the channels of the latent
	 * @param outChannels            the channels of the prediction
	 * @param blockOutChannels       the channels of each resolution level
	 * @param crossAttention         whether each level has spatial transformers
	 * @param attentionHeads         the attention heads of each level
	 * @param layersPerBlock         the residual blocks of each encoder level
	 * @param normGroups             the groups of every group normalization
	 * @param normEpsilon            the epsilon of the residual and output group normalizations
	 * @param transformerNormEpsilon the epsilon of the spatial transformers' group normalizations
	 * @param layerNormEpsilon       the epsilon of the transformer blocks' LayerNorms
	 * @param crossAttentionDim      the features of each context token
	 * @param contextLength          the number of context tokens
	 * @param latentHeight           the height of the latent
	 * @param latentWidth            the width of the latent
	 * @param flipSinToCos           whether the timestep features put the cosines first
	 * @param freqShift              the frequency spacing shift of the timestep features
	 * @param trainTimesteps         the number of timesteps of the training schedule
	 * @throws IllegalArgumentException if the per-level arrays are empty or differ in length, a
	 *                                  level has no heads or there are no normalization groups, a
	 *                                  level's channels are not divisible by either, or the latent cannot be halved once per level boundary
	 */
	public LatentDiffusionUNetConfig(int inChannels, int outChannels, int[] blockOutChannels,
									 boolean[] crossAttention, int[] attentionHeads, int layersPerBlock,
									 int normGroups, double normEpsilon, double transformerNormEpsilon,
									 double layerNormEpsilon, int crossAttentionDim, int contextLength,
									 int latentHeight, int latentWidth, boolean flipSinToCos,
									 double freqShift, int trainTimesteps) {
		int levels = blockOutChannels.length;
		if (levels == 0 || crossAttention.length != levels || attentionHeads.length != levels) {
			throw new IllegalArgumentException("Every resolution level needs its channels, cross-attention flag and heads");
		}

		for (int i = 0; i < levels; i++) {
			if (attentionHeads[i] < 1 || normGroups < 1) {
				throw new IllegalArgumentException("Level " + i + " needs at least one attention head and one"
						+ " normalization group, not " + attentionHeads[i] + " and " + normGroups);
			}

			if (blockOutChannels[i] % attentionHeads[i] != 0 || blockOutChannels[i] % normGroups != 0) {
				throw new IllegalArgumentException("Level " + i + " has " + blockOutChannels[i]
						+ " channels, not divisible by its " + attentionHeads[i] + " heads and "
						+ normGroups + " normalization groups");
			}
		}

		int scale = 1 << (levels - 1);
		if (latentHeight % scale != 0 || latentWidth % scale != 0) {
			throw new IllegalArgumentException("A " + latentHeight + "x" + latentWidth
					+ " latent cannot be halved " + (levels - 1) + " times");
		}

		this.inChannels = inChannels;
		this.outChannels = outChannels;
		this.blockOutChannels = blockOutChannels.clone();
		this.crossAttention = crossAttention.clone();
		this.attentionHeads = attentionHeads.clone();
		this.layersPerBlock = layersPerBlock;
		this.normGroups = normGroups;
		this.normEpsilon = normEpsilon;
		this.transformerNormEpsilon = transformerNormEpsilon;
		this.layerNormEpsilon = layerNormEpsilon;
		this.crossAttentionDim = crossAttentionDim;
		this.contextLength = contextLength;
		this.latentHeight = latentHeight;
		this.latentWidth = latentWidth;
		this.flipSinToCos = flipSinToCos;
		this.freqShift = freqShift;
		this.trainTimesteps = trainTimesteps;
	}

	/**
	 * The U-Net of the published Tango text-to-audio models: an 8-channel 256x16 latent (10.24 s of
	 * 64-band mel spectrogram at a hop of 160 samples at 16 kHz, compressed fourfold by the
	 * autoencoder), four levels of 320, 640, 1280 and 1280 channels with cross-attention on the
	 * first three, two residual blocks per level, 5, 10, 20 and 20 heads of 64 features, 32
	 * normalization groups, and a 1024-feature context (the hidden states of the instruction-tuned
	 * text encoder). Every published Tango and Tango 2 checkpoint shares this architecture.
	 *
	 * @param contextLength the number of text-encoder tokens the model attends to
	 * @return the configuration
	 */
	public static LatentDiffusionUNetConfig tango(int contextLength) {
		return new LatentDiffusionUNetConfig(8, 8, new int[] { 320, 640, 1280, 1280 },
				new boolean[] { true, true, true, false }, new int[] { 5, 10, 20, 20 }, 2,
				32, 1e-5, 1e-6, 1e-5, 1024, contextLength, 256, 16, true, 0.0, 1000);
	}

	/**
	 * Returns the channels of the latent.
	 *
	 * @return the channels of the latent
	 */
	public int getInChannels() { return inChannels; }

	/**
	 * Returns the channels of the prediction.
	 *
	 * @return the channels of the prediction
	 */
	public int getOutChannels() { return outChannels; }

	/**
	 * Returns the number of resolution levels.
	 *
	 * @return the number of resolution levels
	 */
	public int getLevels() { return blockOutChannels.length; }

	/**
	 * Returns the channels of one resolution level.
	 *
	 * @param level the level, zero for the full resolution
	 * @return its channels
	 */
	public int getChannels(int level) { return blockOutChannels[level]; }

	/**
	 * Returns whether a resolution level has spatial transformers with cross-attention.
	 *
	 * @param level the level, zero for the full resolution
	 * @return whether it has cross-attention
	 */
	public boolean hasCrossAttention(int level) { return crossAttention[level]; }

	/**
	 * Returns the attention heads of a resolution level.
	 *
	 * @param level the level, zero for the full resolution
	 * @return its heads
	 */
	public int getAttentionHeads(int level) { return attentionHeads[level]; }

	/**
	 * Returns the residual blocks of each encoder level.
	 *
	 * @return the residual blocks of each encoder level
	 */
	public int getLayersPerBlock() { return layersPerBlock; }

	/**
	 * Returns the groups of every group normalization.
	 *
	 * @return the groups of every group normalization
	 */
	public int getNormGroups() { return normGroups; }

	/**
	 * Returns the epsilon of the residual blocks' and output stage's group normalizations.
	 *
	 * @return the epsilon of the residual blocks' and output stage's group normalizations
	 */
	public double getNormEpsilon() { return normEpsilon; }

	/**
	 * Returns the epsilon of the spatial transformers' group normalizations.
	 *
	 * @return the epsilon of the spatial transformers' group normalizations
	 */
	public double getTransformerNormEpsilon() { return transformerNormEpsilon; }

	/**
	 * Returns the epsilon of the transformer blocks' LayerNorms.
	 *
	 * @return the epsilon of the transformer blocks' LayerNorms
	 */
	public double getLayerNormEpsilon() { return layerNormEpsilon; }

	/**
	 * Returns the features of each context token.
	 *
	 * @return the features of each context token
	 */
	public int getCrossAttentionDim() { return crossAttentionDim; }

	/**
	 * Returns the number of context tokens.
	 *
	 * @return the number of context tokens
	 */
	public int getContextLength() { return contextLength; }

	/**
	 * Returns the height of the latent.
	 *
	 * @return the height of the latent
	 */
	public int getLatentHeight() { return latentHeight; }

	/**
	 * Returns the width of the latent.
	 *
	 * @return the width of the latent
	 */
	public int getLatentWidth() { return latentWidth; }

	/**
	 * Returns whether the timestep features put the cosines first.
	 *
	 * @return whether the timestep features put the cosines first
	 */
	public boolean isFlipSinToCos() { return flipSinToCos; }

	/**
	 * Returns the frequency spacing shift of the timestep features.
	 *
	 * @return the frequency spacing shift of the timestep features
	 */
	public double getFreqShift() { return freqShift; }

	/**
	 * Returns the number of timesteps of the training schedule.
	 *
	 * @return the number of timesteps of the training schedule
	 */
	public int getTrainTimesteps() { return trainTimesteps; }

	/**
	 * The width of the timestep embedding every residual block receives: four times the channels of
	 * the first level, as the published architecture fixes it.
	 *
	 * @return the timestep embedding width
	 */
	public int getTimeEmbedDim() { return 4 * blockOutChannels[0]; }

	/**
	 * The inner width of the feed-forward of a spatial transformer over {@code channels} features:
	 * four times those channels, as the published architecture fixes it. The fused projection into
	 * the gated unit is twice this wide.
	 *
	 * @param channels the features of the spatial transformer
	 * @return the feed-forward inner width
	 */
	public int getFeedForwardInnerDim(int channels) { return 4 * channels; }

	@Override
	public String toString() {
		return "LatentDiffusionUNetConfig[channels=" + Arrays.toString(blockOutChannels)
				+ ", crossAttention=" + Arrays.toString(crossAttention)
				+ ", heads=" + Arrays.toString(attentionHeads)
				+ ", layersPerBlock=" + layersPerBlock
				+ ", latent=" + inChannels + "x" + latentHeight + "x" + latentWidth
				+ ", context=" + contextLength + "x" + crossAttentionDim + "]";
	}
}
