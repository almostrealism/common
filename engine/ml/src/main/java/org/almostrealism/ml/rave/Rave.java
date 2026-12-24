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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.ml.StateDictionary;

import java.util.Random;

/**
 * A RAVE realtime audio variational autoencoder (Caillon and Esling, 2021) with its weights: the
 * entry point that builds the encoder and decoder for given lengths and reads the latent
 * posterior from the encoder's output. The architecture, the published configuration it
 * reproduces and the replication's stages are described in {@code engine/ml/docs/rave.md}.
 *
 * <p>Encoding and decoding are inference: the encoder's output gives the posterior mean and
 * standard deviation of every latent frame ({@link #posteriorMean}, {@link #posteriorStd}), and
 * the decoder turns a latent, usually the mean, back into audio. Sampling the posterior and its
 * KL regularisation belong to training, which is a later stage.</p>
 *
 * @see RaveEncoder
 * @see RaveDecoder
 */
public class Rave implements LayerFeatures {

	/** The floor added to the posterior's standard deviation (the reference's minimum). */
	public static final double MINIMUM_STD = 1e-4;

	/** The configuration. */
	private final RaveConfig config;

	/** The weights, in the published naming. */
	private final StateDictionary weights;

	/**
	 * Creates the autoencoder.
	 *
	 * @param config  the configuration
	 * @param weights the weights, in the published naming ({@link RaveConfig#checkpointShapes})
	 */
	public Rave(RaveConfig config, StateDictionary weights) {
		this.config = config;
		this.weights = weights;
	}

	/**
	 * Returns the configuration.
	 *
	 * @return the configuration
	 */
	public RaveConfig getConfig() { return config; }

	/**
	 * Returns the number of latent frames of {@code samples} audio samples.
	 *
	 * @param samples the number of samples, a multiple of {@link RaveConfig#getHopLength()}
	 * @return the number of latent frames
	 */
	public int latentFrames(int samples) {
		return samples / config.getHopLength();
	}

	/**
	 * Builds the encoder for {@code [batch, 1, samples]} audio.
	 *
	 * @param batch   the batch size
	 * @param samples the number of samples, a multiple of {@link RaveConfig#getHopLength()}
	 * @return the encoder
	 */
	public RaveEncoder encoder(int batch, int samples) {
		return new RaveEncoder(config, weights, batch, samples);
	}

	/**
	 * Builds the decoder for a {@code [batch, latentSize, frames]} latent.
	 *
	 * @param batch  the batch size
	 * @param frames the number of latent frames
	 * @param noise  the uniform noise of the noise branch ({@link #uniformNoise}), or {@code null}
	 *               when the configuration does not use noise
	 * @return the decoder
	 */
	public RaveDecoder decoder(int batch, int frames, Producer<PackedCollection> noise) {
		return new RaveDecoder(config, weights, batch, frames, noise);
	}

	/**
	 * Returns uniform noise in {@code [-1, 1)} of the shape the decoder's noise branch shapes
	 * ({@link RaveConfig#noiseShape}). Its values are drawn from {@code random} and stay fixed
	 * from one evaluation to the next, so a decoder given this noise is deterministic.
	 *
	 * @param batch  the batch size
	 * @param frames the number of latent frames
	 * @param random the source of the values
	 * @return the noise
	 */
	public CollectionProducer uniformNoise(int batch, int frames, Random random) {
		TraversalPolicy shape = config.noiseShape(batch, frames);
		return rand(shape, random).multiply(c(2.0)).add(c(-1.0)).reshape(shape);
	}

	/**
	 * Returns the posterior mean from the encoder's output: its first {@code latentSize} channels.
	 *
	 * @param encoded the {@code [batch, 2 * latentSize, frames]} encoder output
	 * @return the {@code [batch, latentSize, frames]} mean
	 */
	public CollectionProducer posteriorMean(Producer<PackedCollection> encoded) {
		return half(encoded, 0);
	}

	/**
	 * Returns the posterior standard deviation from the encoder's output:
	 * {@code softplus(scale) + }{@value #MINIMUM_STD}, where the scale is the output's last
	 * {@code latentSize} channels.
	 *
	 * @param encoded the {@code [batch, 2 * latentSize, frames]} encoder output
	 * @return the {@code [batch, latentSize, frames]} standard deviation
	 */
	public CollectionProducer posteriorStd(Producer<PackedCollection> encoded) {
		return softplus(half(encoded, 1)).add(c(MINIMUM_STD));
	}

	/**
	 * Returns one half of the encoder output's channels.
	 *
	 * @param encoded the {@code [batch, 2 * latentSize, frames]} encoder output
	 * @param half    0 for the mean, 1 for the scale
	 * @return the {@code [batch, latentSize, frames]} half
	 */
	private CollectionProducer half(Producer<PackedCollection> encoded, int half) {
		TraversalPolicy shape = shape(encoded);
		int latent = config.getLatentSize();
		return c(encoded).subset(shape(shape.length(0), latent, shape.length(2)), 0, half * latent, 0);
	}
}
