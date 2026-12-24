/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;

/**
 * The bottleneck of a variational autoencoder whose encoder outputs the parameters of the latent
 * distribution.
 *
 * <p>The bottleneck takes the encoder output, twice as many channels as the latent has, and splits
 * it into the mean and the scale of the latent. For inference, we use
 * only the mean for deterministic output. For training, the reparameterization
 * trick would be used: z = mean + std * epsilon.</p>
 *
 * <p>The latent has 64 channels, as in the Oobleck autoencoder, unless another number is given.</p>
 *
 * <h2>Architecture</h2>
 * <pre>
 * Encoder Output: (B, 128, L)
 *         |
 *         v
 *    Split channels
 *    /           \
 * mean[:64]    logvar[64:128]
 *    |              |
 *    v              v
 * (B, 64, L)    (unused in inference)
 *    |
 *    v
 * Decoder Input: (B, 64, L)
 * </pre>
 *
 * <p>This is the autoencoder's {@link Bottleneck} &mdash; the encoder-output to latent stage. The
 * VAE realisation of that contract is the deterministic mean split described above.</p>
 *
 * @see Bottleneck
 * @see OobleckEncoder
 * @see OobleckDecoder
 * @see OobleckAutoEncoder
 * @see RaveAutoEncoder
 */
public class VAEBottleneck implements Bottleneck, LayerFeatures {

	/** Latent dimension (mean or logvar individually) of the Oobleck autoencoder. */
	private static final int OOBLECK_LATENT_DIM = 64;

	/** Latent dimension; the encoder output has twice as many channels. */
	private final int latentDim;

	/** Block that extracts the mean, the first half of the channels, from encoder output. */
	private final Block bottleneck;

	/** Batch size this bottleneck was configured for. */
	private final int batchSize;

	/** Latent sequence length this bottleneck was configured for. */
	private final int seqLength;

	/**
	 * Creates a VAE bottleneck for inference (deterministic, uses mean only) with the latent
	 * dimension of the Oobleck autoencoder.
	 *
	 * @param batchSize Batch size
	 * @param seqLength Latent sequence length
	 */
	public VAEBottleneck(int batchSize, int seqLength) {
		this(batchSize, seqLength, OOBLECK_LATENT_DIM);
	}

	/**
	 * Creates a VAE bottleneck for inference (deterministic, uses mean only).
	 *
	 * @param batchSize Batch size
	 * @param seqLength Latent sequence length
	 * @param latentDim Latent dimension, half the channels of the encoder output
	 */
	public VAEBottleneck(int batchSize, int seqLength, int latentDim) {
		this.batchSize = batchSize;
		this.seqLength = seqLength;
		this.latentDim = latentDim;
		this.bottleneck = buildBottleneck(batchSize, seqLength);
	}

	/**
	 * Builds the bottleneck block, which extracts the mean component (the first half of the
	 * channels) from the encoder output for deterministic inference.
	 *
	 * @param batchSize Batch size
	 * @param seqLength Latent sequence length
	 * @return The bottleneck block
	 */
	private Block buildBottleneck(int batchSize, int seqLength) {
		TraversalPolicy inputShape = shape(batchSize, getInputDim(), seqLength);
		TraversalPolicy outputShape = shape(batchSize, latentDim, seqLength);

		// For inference: extract the mean (the first half of the channels), ignore logvar
		return layer("vaeBottleneck", inputShape.traverseEach(), outputShape.traverseEach(),
				input -> {
					CollectionProducer in = c(input);
					return subset(outputShape, in, 0, 0, 0).traverseEach();
				});
	}

	/**
	 * Gets the bottleneck block that was built for the batch size and sequence length supplied at
	 * construction.
	 *
	 * @return The bottleneck Block
	 */
	public Block getBottleneck() {
		return bottleneck;
	}

	/**
	 * Builds a bottleneck block for the given batch size and latent sequence length. The transform
	 * is the same deterministic mean split used by
	 * {@link #getBottleneck()}; the parameters allow a block to be built for a configuration other
	 * than the one supplied at construction.
	 *
	 * @param batchSize Batch size
	 * @param seqLength Latent sequence length
	 * @return The bottleneck Block
	 */
	@Override
	public Block bottleneck(int batchSize, int seqLength) {
		return buildBottleneck(batchSize, seqLength);
	}

	/**
	 * Gets the input dimension (encoder output channels).
	 *
	 * @return Input dimension, twice the latent dimension
	 */
	@Override
	public int getInputDim() {
		return 2 * latentDim;
	}

	/**
	 * Gets the output dimension (latent channels).
	 *
	 * @return Output dimension
	 */
	@Override
	public int getOutputDim() {
		return latentDim;
	}

	/**
	 * Gets the batch size this bottleneck was configured for.
	 *
	 * @return Batch size
	 */
	public int getBatchSize() {
		return batchSize;
	}

	/**
	 * Gets the sequence length this bottleneck was configured for.
	 *
	 * @return Sequence length
	 */
	public int getSeqLength() {
		return seqLength;
	}
}
