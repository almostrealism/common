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

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.TransformerBlockFeatures;
import org.almostrealism.ml.DiffusionFeatures;
import org.almostrealism.ml.DifferentialAttentionFeatures;
import org.almostrealism.ml.LearnedTokenFeatures;
import org.almostrealism.model.Block;

import java.util.HashMap;
import java.util.Map;

/**
 * Mixin interface providing Fourier feature and timestep embedding building blocks
 * for diffusion transformer models.
 *
 * <p>Implementations of this interface can construct the conditioning inputs used
 * by {@link DiffusionTransformer}: Fourier projections for continuous timesteps
 * and a two-layer MLP that maps Fourier features to the transformer embedding dimension.
 * It includes {@link DifferentialAttentionFeatures}, so the transformer blocks it assembles can use
 * any {@link org.almostrealism.ml.AttentionVariant}.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see DiffusionTransformer
 * @see org.almostrealism.ml.TransformerBlockFeatures
 */
public interface DiffusionTransformerFeatures extends TransformerBlockFeatures, DifferentialAttentionFeatures,
		DiffusionFeatures, LearnedTokenFeatures {

	/** Classpath location of the Fourier feature projection asset. */
	String FOURIER_FEATURES_ASSET = "/pdsl/fourier_features.pdsl";

	/**
	 * The frequency shift of the geometric ladder of {@link #expoFourierFeatures(int, Producer, double,
	 * double)}: the ladder spans {@code h - 1} steps from its lowest to its highest frequency.
	 */
	double EXPO_FOURIER_SHIFT = 1.0;

	/**
	 * Classpath location of the timestep-embedding composition asset. Its {@code timestep_embedding}
	 * layer is the single definition of the {@code features -> silu_mlp} composition that
	 * {@link #timestepEmbedding(int, int, Block, PackedCollection, PackedCollection, PackedCollection,
	 * PackedCollection)} builds: the injected Fourier feature block followed by the two-layer SiLU MLP
	 * (imported from {@link DiffusionFeatures#SILU_MLP_ASSET}).
	 */
	String TIMESTEP_EMBEDDING_ASSET = "/pdsl/timestep_embedding.pdsl";

	/**
	 * Classpath location of the diffusion transformer stage asset: the input stage that turns a
	 * channels-first latent into the token sequence the transformer blocks attend over (with any
	 * memory or conditioning tokens in front of it), and the output stage that turns the blocks'
	 * result back into a latent. {@link DiffusionTransformer} builds one of each around its blocks.
	 */
	String DIFFUSION_TRANSFORMER_ASSET = "/pdsl/audio/diffusion_transformer.pdsl";

	/**
	 * Builds a Fourier feature projection layer from the {@link #FOURIER_FEATURES_ASSET} asset, bound
	 * to a learned frequency matrix.
	 * <p>
	 * Projects input values through the weights and applies cosine and sine transforms, producing
	 * {@code outFeatures / 2} cosine components followed by {@code outFeatures / 2} sine components.
	 * The structure is defined in {@code fourier_features.pdsl}; this method only binds the weights
	 * and loads it.
	 * </p>
	 * <p>
	 * The matrix is bound through the asset's {@code dense} stage, which registers it as a trainable
	 * weight of the layer, exactly as the pre-migration block form did. The deterministic (expo)
	 * projection must stay fixed, so {@link #expoFourierFeatures} does not share this path; it keeps
	 * its weightless producer form rather than registering its frequency ladder as a trainable weight.
	 * </p>
	 *
	 * @param batchSize      batch dimension
	 * @param inFeatures     number of input features (typically 1 for scalar timestep)
	 * @param outFeatures    number of output features; must be even for sin/cos pairs
	 * @param learnedWeights the projection weight matrix of shape {@code [outFeatures/2, inFeatures]}
	 * @return a block that performs the Fourier feature projection
	 */
	default Block fourierFeatures(int batchSize, int inFeatures, int outFeatures, PackedCollection learnedWeights) {
		requireEvenFourierFeatures(outFeatures);

		Map<String, Object> args = new HashMap<>();
		args.put("batch", batchSize);
		args.put("half", outFeatures / 2);
		args.put("frequencies", learnedWeights);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FOURIER_FEATURES_ASSET), "fourier_features",
				shape(batchSize, inFeatures), args);
	}

	/**
	 * Builds the Fourier feature projection as a {@link CollectionProducer}, the producer-level
	 * counterpart of {@link #fourierFeatures(int, int, int, PackedCollection)}.
	 * <p>
	 * Projects {@code input} through {@code learnedWeights}, scales by {@code 2*pi}, and concatenates
	 * the cosine components ({@code outFeatures / 2}) followed by the sine components
	 * ({@code outFeatures / 2}) into a single {@code [batchSize, outFeatures]} producer. Returning a
	 * producer (rather than a {@link Block}) lets callers compose the Fourier features directly into a
	 * larger computation graph without an intervening host evaluation; this is the form reused by
	 * {@link NumberConditioner}.
	 * </p>
	 *
	 * <p>The frequency matrix is the learned one. A fixed geometric ladder is not passed here: it is
	 * {@link #expoFourierFeatures(int, Producer, double, double)}, so that one request for it builds
	 * one computation.</p>
	 *
	 * @param batchSize      batch dimension
	 * @param outFeatures    number of output features; must be even for sin/cos pairs
	 * @param input          the scalar input producer of shape {@code [batchSize, inFeatures]}
	 * @param learnedWeights the projection weight matrix of shape {@code [outFeatures/2, inFeatures]}
	 * @return a producer of the Fourier feature projection
	 */
	default CollectionProducer fourierFeatures(int batchSize, int outFeatures,
											   Producer<PackedCollection> input, PackedCollection learnedWeights) {
		requireEvenFourierFeatures(outFeatures);

		CollectionProducer values = c(input);
		CollectionProducer weights = cp(learnedWeights);

		CollectionProducer f = multiply(
				c(2.0 * Math.PI),
				matmul(values, weights.transpose(1))
		);

		return concat(shape(batchSize, outFeatures), cos(f), sin(f));
	}

	/**
	 * Builds a two-layer MLP timestep embedding that maps a scalar timestep
	 * to a dense conditioning vector.
	 * <p>
	 * The pipeline is: Fourier features → linear → SiLU → linear.
	 * Output shape is {@code [batchSize, embedDim]}.
	 * </p>
	 *
	 * @param batchSize              batch dimension
	 * @param embedDim               output embedding dimension
	 * @param timestepFeaturesWeight Fourier projection weights of shape {@code [128, 1]}
	 * @param weight0                first linear layer weights of shape {@code [embedDim, 256]}
	 * @param bias0                  first linear layer bias of shape {@code [embedDim]}
	 * @param weight2                second linear layer weights of shape {@code [embedDim, embedDim]}
	 * @param bias2                  second linear layer bias of shape {@code [embedDim]}
	 * @return a sequential block that produces the timestep embedding
	 */
	default Block timestepEmbedding(int batchSize, int embedDim,
									PackedCollection timestepFeaturesWeight,
									PackedCollection weight0, PackedCollection bias0,
									PackedCollection weight2, PackedCollection bias2) {
		return timestepEmbedding(batchSize, embedDim,
				fourierFeatures(batchSize, 1, 2 * timestepFeaturesWeight.getShape().length(0), timestepFeaturesWeight),
				weight0, bias0, weight2, bias2);
	}

	/**
	 * Builds the timestep embedding — an injected Fourier feature block followed by the two-layer SiLU
	 * MLP — as a {@link Block} from the {@link #TIMESTEP_EMBEDDING_ASSET} asset, mapping a
	 * {@code [batch, 1]} timestep to a {@code [batch, embedDim]} embedding.
	 *
	 * <p>The composition is not assembled here: the asset places the {@code features} block, then the
	 * {@code silu_mlp} layer of {@link DiffusionFeatures#SILU_MLP_ASSET} ({@code dense -> silu -> dense})
	 * over its output. This method only binds the two MLP projections, injects the Fourier feature
	 * block and loads the asset. The Fourier features arrive as the {@code features} block rather than
	 * being written out in the asset because the diffusion transformer builds them two ways — the
	 * learned {@link #fourierFeatures(int, int, int, PackedCollection)} (a trainable frequency matrix)
	 * and the deterministic {@link #expoFourierFeatures} (a weightless fixed ladder) — and injects
	 * whichever it needs; the choice of frequency source belongs to the caller, not to this
	 * composition.</p>
	 *
	 * @param batchSize batch size
	 * @param embedDim  embedding dimension
	 * @param features  the Fourier feature block mapping {@code [batch, 1]} to {@code [batch, featureDim]}
	 * @param weight0   first linear weight, shape {@code [embedDim, featureDim]}
	 * @param bias0     first linear bias, shape {@code [embedDim]}
	 * @param weight2   second linear weight, shape {@code [embedDim, embedDim]}
	 * @param bias2     second linear bias, shape {@code [embedDim]}
	 * @return the embedding block, which owns {@code features}
	 */
	default Block timestepEmbedding(int batchSize, int embedDim, Block features,
									PackedCollection weight0, PackedCollection bias0,
									PackedCollection weight2, PackedCollection bias2) {
		Map<String, Object> args = new HashMap<>();
		args.put("features", PdslLoader.owned(features));
		args.put("w_in", weight0);
		args.put("b_in", bias0);
		args.put("w_out", weight2);
		args.put("b_out", bias2);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(TIMESTEP_EMBEDDING_ASSET), "timestep_embedding",
				shape(batchSize, 1), args);
	}

	/**
	 * The geometric frequency ladder of {@link #expoFourierFeatures}: {@code outFeatures / 2}
	 * frequencies spaced uniformly in log space from {@code minFreq} to {@code maxFreq}, as a
	 * {@code [outFeatures / 2, 1]} column. It is {@code minFreq} times the
	 * {@link #sinusoidalFrequencies(Producer, int, double, double) ladder} that
	 * {@link #expoFourierFeatures(int, Producer, double, double)} takes its sinusoids over, so the
	 * ladder has one definition.
	 *
	 * @param outFeatures number of output features (even)
	 * @param minFreq     lowest frequency
	 * @param maxFreq     highest frequency
	 * @return a producer of the frequency matrix
	 */
	default CollectionProducer expoFourierFrequencies(int outFeatures, double minFreq, double maxFreq) {
		requireEvenFourierFeatures(outFeatures);

		int half = outFeatures / 2;
		return sinusoidalFrequencies(integers(0, half), outFeatures, EXPO_FOURIER_SHIFT, minFreq / maxFreq)
				.multiply(minFreq).reshape(half, 1);
	}

	/**
	 * Deterministic Fourier features of a scalar: {@code [cos(2 pi t f), sin(2 pi t f)]} over the
	 * geometric frequency ladder of {@link #expoFourierFrequencies}. This is the block form of
	 * {@link #expoFourierFeatures(int, Producer, double, double)}.
	 *
	 * @param batchSize   batch size
	 * @param outFeatures number of output features (even)
	 * @param minFreq     lowest frequency
	 * @param maxFreq     highest frequency
	 * @return a block mapping {@code [batch, 1]} to {@code [batch, outFeatures]}
	 */
	default Block expoFourierFeatures(int batchSize, int outFeatures, double minFreq, double maxFreq) {
		requireEvenFourierFeatures(outFeatures);
		return layer("expoFourierFeatures",
				shape(batchSize, 1),
				shape(batchSize, outFeatures),
				in -> expoFourierFeatures(outFeatures, in, minFreq, maxFreq));
	}

	/**
	 * Deterministic Fourier features of each value of {@code input}, as a producer. They are the
	 * {@link #sinusoidalPositions(Producer, int, boolean, double, double, double) sinusoidal table} of
	 * the values, cosines first, whose frequencies rise from {@code minFreq} to {@code maxFreq}, so
	 * every embedding of a scalar by a fixed geometric ladder is one computation. No weight is
	 * involved: the ladder is fixed, unlike the matrix of the learned {@link #fourierFeatures}.
	 *
	 * @param outFeatures number of output features (even)
	 * @param input       the {@code n} scalars
	 * @param minFreq     lowest frequency
	 * @param maxFreq     highest frequency
	 * @return a producer of the {@code [n, outFeatures]} features
	 */
	default CollectionProducer expoFourierFeatures(int outFeatures, Producer<PackedCollection> input,
												   double minFreq, double maxFreq) {
		requireEvenFourierFeatures(outFeatures);
		return sinusoidalPositions(input, outFeatures, true, EXPO_FOURIER_SHIFT,
				2.0 * Math.PI * minFreq, minFreq / maxFreq);
	}

	/**
	 * Rejects an odd number of Fourier features: each frequency contributes a cosine and a sine, so
	 * the width of every Fourier feature embedding is even.
	 *
	 * @param outFeatures the number of output features
	 * @throws IllegalArgumentException if {@code outFeatures} is odd
	 */
	private static void requireEvenFourierFeatures(int outFeatures) {
		if (outFeatures % 2 != 0) {
			throw new IllegalArgumentException("Output features must be even for Fourier features");
		}
	}

	/**
	 * Projects a per-position local conditioning tensor to the transformer width for additive
	 * injection into a block, as {@code siluMlp} over each position, and left-pads the result with
	 * zeros so that any prepended tokens (memory tokens, conditioning tokens) at the head of the
	 * sequence receive no local conditioning.
	 *
	 * @param localCond       the local conditioning, shape {@code [batch, positions, condDim]}
	 * @param weightIn        first linear weight, shape {@code [dim, condDim]}
	 * @param biasIn          first linear bias, shape {@code [dim]}
	 * @param weightOut       second linear weight, shape {@code [dim, dim]}
	 * @param biasOut         second linear bias, shape {@code [dim]}
	 * @param batchSize       batch size
	 * @param positions       number of conditioned (audio) positions
	 * @param prependedTokens number of leading sequence positions that receive zeros
	 * @param dim             transformer embedding dimension
	 * @return a producer of shape {@code [batch, prependedTokens + positions, dim]}
	 */
	default CollectionProducer localConditioningEmbedding(Producer<PackedCollection> localCond,
														  PackedCollection weightIn, PackedCollection biasIn,
														  PackedCollection weightOut, PackedCollection biasOut,
														  int batchSize, int positions, int prependedTokens, int dim) {
		int condDim = weightIn.getShape().length(1);
		CollectionProducer embedded = siluMlp(c(localCond).reshape(batchSize, positions, condDim),
				weightIn, biasIn, weightOut, biasOut).reshape(batchSize, positions, dim);

		if (prependedTokens == 0) {
			return embedded;
		}

		return concat(1, zeros(shape(batchSize, prependedTokens, dim)), embedded);
	}
}