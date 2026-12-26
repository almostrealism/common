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

package org.almostrealism.ml.mdlm;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.TransformerConfig;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * The architecture of a {@link MaskedDiffusionLanguageModel}: the bidirectional diffusion
 * transformer of MDLM, whose weights are named as the published checkpoint names them.
 *
 * <p>A configuration is validated when it is created and determines the shape and key of every
 * weight of a model of it. The keys are the published tensor names of the reference
 * implementation ({@code backbone.blocks.<i>.attn_qkv.weight}, ...), so a checkpoint converted
 * from the published safetensors file loads without renaming; {@link #getWeightShapes()} is the
 * key mapping, and the test of this class checks it against the header of the published file.</p>
 *
 * <p>The vocabulary includes the mask token. The published tokenizer (GPT-2) has no mask token, so
 * the reference appends one: the mask index is the tokenizer's vocabulary size and the model's
 * vocabulary is one larger. {@link #maskIndex} is therefore {@code vocabSize - 1} for the released
 * model, but it is kept separate so a configuration of a tokenizer that does define a mask token
 * can name it.</p>
 *
 * @see MaskedDiffusionLanguageModel
 * @see MaskedDiffusionSamplingStrategy
 */
public class MaskedDiffusionConfig extends TransformerConfig implements RotationFeatures {
	/** Width of the sinusoidal noise-level features the conditioning embedder reads. */
	public static final int FREQUENCY_EMBEDDING_SIZE = 256;

	/** Longest period of the sinusoidal noise-level features. */
	public static final double MAX_PERIOD = 10000.0;

	/** Rotary embedding base of the published model. */
	public static final double ROPE_BASE = 10000.0;

	/** Epsilon of every LayerNorm of the published model. */
	public static final double NORM_EPSILON = 1e-5;

	/** Ratio of the feed-forward width to the model dimension. */
	public static final int MLP_RATIO = 4;

	/** Number of {@code dim}-wide modulation components a block's adaLN projection produces. */
	public static final int BLOCK_MODULATION_COMPONENTS = 6;

	/** Number of {@code dim}-wide modulation components the output layer's adaLN projection produces. */
	public static final int OUTPUT_MODULATION_COMPONENTS = 2;

	/** Prefix of every published weight name. */
	public static final String PREFIX = "backbone.";

	/** Key of the token embedding table, {@code (vocabSize, dim)}. */
	public static final String EMBEDDING_KEY = PREFIX + "vocab_embed.embedding";

	/** Key of the rotary inverse frequencies, {@code (headSize / 2)}; a buffer, not trained. */
	public static final String INV_FREQ_KEY = PREFIX + "rotary_emb.inv_freq";

	/** Key prefix of the noise-level conditioning embedder. */
	public static final String SIGMA_MAP_PREFIX = PREFIX + "sigma_map.mlp.";

	/** Key prefix of the output layer. */
	public static final String OUTPUT_PREFIX = PREFIX + "output_layer.";

	/** Width of the conditioning vector each adaLN projection reads. */
	public final int condDim;

	/** Index of the mask token in the vocabulary. */
	public final int maskIndex;

	/** Number of sequences one forward pass denoises. */
	public final int batchSize;

	/**
	 * Whether the denoiser reads the noise level. When false, as for the released checkpoint, the
	 * conditioning vector is computed from a noise level of zero whatever the sampler passes.
	 */
	public final boolean timeConditioning;

	/**
	 * Creates and validates a configuration.
	 *
	 * @param vocabSize        number of tokens, the mask token included
	 * @param maskIndex        index of the mask token
	 * @param seqLen           number of positions per sequence
	 * @param dim              model dimension
	 * @param heads            number of attention heads
	 * @param depth            number of blocks
	 * @param condDim          width of the conditioning vector
	 * @param batchSize        number of sequences per forward pass
	 * @param timeConditioning whether the denoiser reads the noise level
	 * @throws IllegalArgumentException if {@link TransformerConfig} rejects the sizes, if the head
	 *                                  dimension is odd, if {@code condDim} or {@code batchSize} is not
	 *                                  positive, or if {@code maskIndex} is not a token of the vocabulary
	 */
	public MaskedDiffusionConfig(int vocabSize, int maskIndex, int seqLen, int dim, int heads, int depth,
								 int condDim, int batchSize, boolean timeConditioning) {
		super(dim, MLP_RATIO * dim, depth, heads, heads, vocabSize, seqLen, false);

		if (headSize % 2 != 0) {
			throw new IllegalArgumentException("Rotary embedding needs an even head dimension, not " + headSize);
		}

		if (condDim <= 0 || batchSize <= 0) {
			throw new IllegalArgumentException("condDim and batchSize must be positive, not "
					+ condDim + " and " + batchSize);
		}

		if (maskIndex < 0 || maskIndex >= vocabSize) {
			throw new IllegalArgumentException("Mask index " + maskIndex + " is not a token of a vocabulary of "
					+ vocabSize);
		}

		this.condDim = condDim;
		this.maskIndex = maskIndex;
		this.batchSize = batchSize;
		this.timeConditioning = timeConditioning;
	}

	/**
	 * The configuration of the released {@code kuleshov-group/mdlm-owt} checkpoint: the GPT-2
	 * vocabulary of 50257 tokens plus the appended mask token, a context of 1024, 12 blocks of
	 * width 768 with 12 heads, a conditioning width of 128, and no time conditioning. The values
	 * are those of the checkpoint's {@code config.json}.
	 *
	 * @param seqLen    number of positions per sequence; the checkpoint was trained at 1024, and its
	 *                  rotary embedding accepts any length
	 * @param batchSize number of sequences per forward pass
	 * @return the configuration
	 */
	public static MaskedDiffusionConfig mdlmOwt(int seqLen, int batchSize) {
		return new MaskedDiffusionConfig(50258, 50257, seqLen, 768, 12, 12, 128, batchSize, false);
	}

	/**
	 * Returns a configuration of the same architecture, and therefore the same weights, for another
	 * sequence length and batch size.
	 *
	 * @param seqLen    number of positions per sequence
	 * @param batchSize number of sequences per forward pass
	 * @return the configuration
	 */
	public MaskedDiffusionConfig withSequence(int seqLen, int batchSize) {
		return new MaskedDiffusionConfig(vocabSize, maskIndex, seqLen, dim, headCount, layerCount, condDim,
				batchSize, timeConditioning);
	}

	/**
	 * Returns the shape of a model input, {@code (batchSize, seqLen)} token ids.
	 *
	 * @return the input shape
	 */
	public TraversalPolicy getInputShape() {
		return new TraversalPolicy(batchSize, seqLen);
	}

	/**
	 * Returns the shape of the noise level a model reads, {@code (batchSize, 1)}.
	 *
	 * @return the noise level shape
	 */
	public TraversalPolicy getNoiseLevelShape() {
		return new TraversalPolicy(batchSize, 1);
	}

	/**
	 * Returns the shape of a model output, {@code (batchSize, seqLen, vocabSize)} logits.
	 *
	 * @return the output shape
	 */
	public TraversalPolicy getOutputShape() {
		return new TraversalPolicy(batchSize, seqLen, vocabSize);
	}

	/**
	 * Returns the published key of a per-block weight.
	 *
	 * @param block the block index
	 * @param name  the weight name within the block, such as {@code attn_qkv.weight}
	 * @return the weight key
	 */
	public String blockKey(int block, String name) {
		return PREFIX + "blocks." + block + "." + name;
	}

	/**
	 * Returns the shape of every weight of this configuration under its published key, in the order
	 * the reference module declares them. This is the checkpoint key mapping: each published tensor
	 * is read under its own name.
	 *
	 * @return the weight shapes, by key
	 */
	public Map<String, TraversalPolicy> getWeightShapes() {
		Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
		shapes.put(EMBEDDING_KEY, new TraversalPolicy(vocabSize, dim));
		shapes.put(SIGMA_MAP_PREFIX + "0.weight", new TraversalPolicy(condDim, FREQUENCY_EMBEDDING_SIZE));
		shapes.put(SIGMA_MAP_PREFIX + "0.bias", new TraversalPolicy(condDim));
		shapes.put(SIGMA_MAP_PREFIX + "2.weight", new TraversalPolicy(condDim, condDim));
		shapes.put(SIGMA_MAP_PREFIX + "2.bias", new TraversalPolicy(condDim));
		shapes.put(INV_FREQ_KEY, new TraversalPolicy(headSize / 2));

		for (int i = 0; i < layerCount; i++) {
			shapes.put(blockKey(i, "norm1.weight"), new TraversalPolicy(dim));
			shapes.put(blockKey(i, "attn_qkv.weight"), new TraversalPolicy(3 * dim, dim));
			shapes.put(blockKey(i, "attn_out.weight"), new TraversalPolicy(dim, dim));
			shapes.put(blockKey(i, "norm2.weight"), new TraversalPolicy(dim));
			shapes.put(blockKey(i, "mlp.0.weight"), new TraversalPolicy(hiddenDim, dim));
			shapes.put(blockKey(i, "mlp.0.bias"), new TraversalPolicy(hiddenDim));
			shapes.put(blockKey(i, "mlp.2.weight"), new TraversalPolicy(dim, hiddenDim));
			shapes.put(blockKey(i, "mlp.2.bias"), new TraversalPolicy(dim));
			shapes.put(blockKey(i, "adaLN_modulation.weight"),
					new TraversalPolicy(BLOCK_MODULATION_COMPONENTS * dim, condDim));
			shapes.put(blockKey(i, "adaLN_modulation.bias"), new TraversalPolicy(BLOCK_MODULATION_COMPONENTS * dim));
		}

		shapes.put(OUTPUT_PREFIX + "norm_final.weight", new TraversalPolicy(dim));
		shapes.put(OUTPUT_PREFIX + "linear.weight", new TraversalPolicy(vocabSize, dim));
		shapes.put(OUTPUT_PREFIX + "linear.bias", new TraversalPolicy(vocabSize));
		shapes.put(OUTPUT_PREFIX + "adaLN_modulation.weight",
				new TraversalPolicy(OUTPUT_MODULATION_COMPONENTS * dim, condDim));
		shapes.put(OUTPUT_PREFIX + "adaLN_modulation.bias", new TraversalPolicy(OUTPUT_MODULATION_COMPONENTS * dim));
		return shapes;
	}

	/**
	 * Checks that {@code weights} holds every weight of this configuration under its published key
	 * with the shape {@link #getWeightShapes()} gives. Entries the configuration does not declare
	 * are ignored.
	 *
	 * @param weights the weights to check
	 * @throws IllegalArgumentException if {@code weights} is null, or if a weight is missing or has
	 *                                  the wrong shape
	 */
	public void requireWeights(StateDictionary weights) {
		if (weights == null) {
			throw new IllegalArgumentException("weights must not be null");
		}

		weights.requireShapes(getWeightShapes());
	}

	/**
	 * Creates weights of this configuration for a model that has not been trained: every LayerNorm
	 * scale is one, the rotary inverse frequencies are those of {@link #ROPE_BASE}, and every other
	 * weight is drawn, in key order, from a normal distribution with mean zero and standard
	 * deviation {@code std}. The reference initializes its adaLN and output projections to zero,
	 * which makes every output identical; random values exercise every stage instead.
	 *
	 * @param std    standard deviation of the drawn weights
	 * @param random the source of the drawn weights
	 * @return the weights, under their published keys
	 */
	public StateDictionary createWeights(double std, Random random) {
		StateDictionary weights = new StateDictionary(new HashMap<>());

		getWeightShapes().forEach((key, shape) -> {
			PackedCollection weight = new PackedCollection(shape);

			if (key.endsWith("norm1.weight") || key.endsWith("norm2.weight") || key.endsWith("norm_final.weight")) {
				weight.fill(1.0);
			} else {
				CollectionProducer values = INV_FREQ_KEY.equals(key) ? computeInvFreq(headSize, ROPE_BASE)
						: randn(shape, 0.0, std, random);
				Destroyable.runOnce(a(cp(weight.each()), values.each()).get());
			}

			weights.put(key, weight);
		});

		return weights;
	}

	/**
	 * Returns the number of weights of {@link #getWeightShapes()} except the rotary frequencies.
	 *
	 * @return the parameter count
	 */
	public long getParameterCount() {
		return getWeightShapes().entrySet().stream()
				.filter(entry -> !INV_FREQ_KEY.equals(entry.getKey()))
				.mapToLong(entry -> entry.getValue().getTotalSize())
				.sum();
	}
}
