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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.WeightGroup;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Base configuration class for transformer language models.
 *
 * <p>Holds the architectural parameters common to all transformer models in this
 * framework. The binary checkpoint header format is seven consecutive 32-bit
 * little-endian integers: dim, hiddenDim, layerCount, headCount, kvHeadCount,
 * vocabSize, seqLen. A negative vocabSize indicates that the embedding weights
 * are not shared with the output classifier.</p>
 *
 * <p>A configuration that knows the weights of its models declares them through
 * {@link #getWeightShapes()}, together with which of them are normalization scales
 * ({@link #isScaleWeight(String)}) and which holds the rotary inverse frequencies
 * ({@link #getInvFreqKey()}). Checking a checkpoint against the configuration
 * ({@link #requireWeights(WeightGroup)}) and creating freshly initialized weights for it
 * ({@link #createWeights(double, double, Random)}) are then the same for every such
 * configuration.</p>
 *
 * @author Michael Murray
 * @see org.almostrealism.ml.llama2.Llama2Config
 * @see org.almostrealism.ml.qwen3.Qwen3Config
 */
public class TransformerConfig implements RotationFeatures {
	/** Transformer embedding dimension. */
	public final int dim;

	/** FFN hidden layer dimension. */
	public final int hiddenDim;

	/** Number of transformer layers. */
	public final int layerCount;

	/** Number of query attention heads. */
	public final int headCount;

	/** Number of key/value attention heads. */
	public final int kvHeadCount;

	/** Vocabulary size (always positive after parsing). */
	public final int vocabSize;

	/** Maximum sequence length. */
	public final int seqLen;

	/** Whether the token embedding table is shared with the classifier. */
	public final boolean sharedWeights;

	/**
	 * Size of each attention head: {@code dim / headCount} unless the model gives it, as a model
	 * whose attention is wider or narrower than its residual stream does.
	 */
	public final int headSize;

	/**
	 * Base frequency of the rotary position embedding, or {@code 0} for a configuration that does
	 * not give one (its rotary frequencies come with its weights, or it has none).
	 */
	public final double ropeTheta;

	/** Epsilon of every normalization layer, or {@code 0} for a configuration that does not give one. */
	public final double epsilon;

	/**
	 * Number of experts in each layer's mixture-of-experts feed-forward network, each
	 * {@link #hiddenDim} wide; {@code 0} for a dense model, whose feed-forward is one network.
	 */
	public final int experts;

	/** Number of {@link #experts} the router chooses for each token; {@code 0} for a dense model. */
	public final int expertsPerToken;

	/**
	 * Reads the standard transformer configuration header from a checkpoint buffer.
	 * Consumes exactly 7 int32 values: dim, hiddenDim, layerCount, headCount,
	 * kvHeadCount, vocabSize, seqLen.
	 *
	 * @param buffer the byte buffer positioned at the start of the header
	 * @throws IllegalArgumentException for any header the explicit-parameter constructor would
	 *                                  reject
	 */
	protected TransformerConfig(ByteBuffer buffer) {
		this(buffer, false, 0.0);
	}

	/**
	 * Reads the standard transformer configuration header from a checkpoint buffer, followed by an
	 * optional rotary base: the 7 int32 values of {@link #TransformerConfig(ByteBuffer)} and then,
	 * if at least 8 bytes remain, a double giving {@link #ropeTheta}.
	 *
	 * @param buffer           the byte buffer positioned at the start of the header
	 * @param defaultRopeTheta the rotary base of a header that does not give one
	 * @throws IllegalArgumentException for any header the explicit-parameter constructor would
	 *                                  reject
	 */
	protected TransformerConfig(ByteBuffer buffer, double defaultRopeTheta) {
		this(buffer, true, defaultRopeTheta);
	}

	/**
	 * Reads the standard transformer configuration header, and the rotary base after it when
	 * {@code readsRopeTheta} is set.
	 *
	 * @param buffer           the byte buffer positioned at the start of the header
	 * @param readsRopeTheta   whether an optional double rotary base follows the seven sizes
	 * @param defaultRopeTheta the rotary base when none is read
	 */
	private TransformerConfig(ByteBuffer buffer, boolean readsRopeTheta, double defaultRopeTheta) {
		this.dim = buffer.getInt();
		this.hiddenDim = buffer.getInt();
		this.layerCount = buffer.getInt();
		this.headCount = buffer.getInt();
		this.kvHeadCount = buffer.getInt();
		int vocabSize = buffer.getInt();
		this.vocabSize = Math.abs(vocabSize);
		this.seqLen = buffer.getInt();
		this.sharedWeights = vocabSize > 0;
		this.headSize = derivedHeadSize(dim, headCount);
		this.ropeTheta = readsRopeTheta && buffer.remaining() >= Double.BYTES ? buffer.getDouble() : defaultRopeTheta;
		this.epsilon = 0.0;
		this.experts = 0;
		this.expertsPerToken = 0;
		validate();
	}

	/**
	 * Constructs and validates a configuration from explicit parameters.
	 *
	 * @param dim           transformer embedding dimension
	 * @param hiddenDim     FFN hidden layer dimension
	 * @param layerCount    number of transformer layers
	 * @param headCount     number of query attention heads
	 * @param kvHeadCount   number of key/value attention heads
	 * @param vocabSize     vocabulary size (positive)
	 * @param seqLen        maximum sequence length
	 * @param sharedWeights whether embedding and output weights are shared
	 * @throws IllegalArgumentException if any size other than {@code layerCount} is not positive,
	 *                                  if {@code layerCount} is negative, or if {@code headCount}
	 *                                  does not divide {@code dim}
	 */
	protected TransformerConfig(int dim, int hiddenDim, int layerCount, int headCount,
								int kvHeadCount, int vocabSize, int seqLen, boolean sharedWeights) {
		this(dim, hiddenDim, layerCount, headCount, kvHeadCount, vocabSize, seqLen, sharedWeights,
				derivedHeadSize(dim, headCount));
	}

	/**
	 * Constructs and validates a configuration whose head size is given rather than derived from
	 * {@code dim}, for a model whose attention width {@code headCount * headSize} differs from the
	 * width of its residual stream.
	 *
	 * @param dim           transformer embedding dimension
	 * @param hiddenDim     FFN hidden layer dimension
	 * @param layerCount    number of transformer layers
	 * @param headCount     number of query attention heads
	 * @param kvHeadCount   number of key/value attention heads
	 * @param vocabSize     vocabulary size (positive)
	 * @param seqLen        maximum sequence length
	 * @param sharedWeights whether embedding and output weights are shared
	 * @param headSize      size of each attention head (positive); need not divide {@code dim},
	 *                      since the attention width may differ from the residual width
	 * @throws IllegalArgumentException if any size other than {@code layerCount} is not positive,
	 *                                  or if {@code layerCount} is negative
	 */
	protected TransformerConfig(int dim, int hiddenDim, int layerCount, int headCount,
								int kvHeadCount, int vocabSize, int seqLen, boolean sharedWeights,
								int headSize) {
		this(dim, hiddenDim, layerCount, headCount, kvHeadCount, vocabSize, seqLen, sharedWeights,
				headSize, 0.0, 0.0, 0, 0);
	}

	/**
	 * Constructs and validates a configuration from every parameter, including the rotary base,
	 * the normalization epsilon and the mixture-of-experts sizes. A dense model gives {@code 0}
	 * experts choosing {@code 0} per token; a value a model does not define is {@code 0}.
	 *
	 * @param dim             transformer embedding dimension
	 * @param hiddenDim       FFN hidden layer dimension (of each expert, for a mixture)
	 * @param layerCount      number of transformer layers
	 * @param headCount       number of query attention heads
	 * @param kvHeadCount     number of key/value attention heads
	 * @param vocabSize       vocabulary size (positive)
	 * @param seqLen          maximum sequence length
	 * @param sharedWeights   whether embedding and output weights are shared
	 * @param headSize        size of each attention head (positive)
	 * @param ropeTheta       base frequency of the rotary embedding, or {@code 0}
	 * @param epsilon         epsilon of every normalization layer, or {@code 0}
	 * @param experts         number of experts in each layer, or {@code 0} for a dense model
	 * @param expertsPerToken number of experts chosen for each token, or {@code 0} for a dense model
	 * @throws IllegalArgumentException if a size other than {@code layerCount} is not positive, if
	 *                                  {@code layerCount} is negative, or if more experts are
	 *                                  chosen than there are, or none of a mixture
	 */
	protected TransformerConfig(int dim, int hiddenDim, int layerCount, int headCount,
								int kvHeadCount, int vocabSize, int seqLen, boolean sharedWeights,
								int headSize, double ropeTheta, double epsilon,
								int experts, int expertsPerToken) {
		this.dim = dim;
		this.hiddenDim = hiddenDim;
		this.layerCount = layerCount;
		this.headCount = headCount;
		this.kvHeadCount = kvHeadCount;
		this.vocabSize = vocabSize;
		this.seqLen = seqLen;
		this.sharedWeights = sharedWeights;
		this.headSize = headSize;
		this.ropeTheta = ropeTheta;
		this.epsilon = epsilon;
		this.experts = experts;
		this.expertsPerToken = expertsPerToken;
		validate();
	}

	/**
	 * Derives the head size of a model that does not give one explicitly: an even division of
	 * {@code dim} among {@code headCount} heads. Returns {@code 0} when either size is not
	 * positive, leaving {@link #validate()} to report that.
	 *
	 * @param dim       transformer embedding dimension
	 * @param headCount number of query attention heads
	 * @return {@code dim / headCount}, or {@code 0} if either argument is not positive
	 * @throws IllegalArgumentException if {@code headCount} does not divide {@code dim}
	 */
	protected static int derivedHeadSize(int dim, int headCount) {
		if (dim <= 0 || headCount <= 0) {
			return 0;
		}

		if (dim % headCount != 0) {
			throw new IllegalArgumentException("dim " + dim + " is not divisible by " + headCount + " heads");
		}

		return dim / headCount;
	}

	/**
	 * Rejects sizes no transformer can have. The head size need not divide {@link #dim}; a model
	 * whose attention width differs from its residual stream gives one that does not, and only the
	 * derived head size (see {@link #derivedHeadSize(int, int)}) requires that division.
	 *
	 * @throws IllegalArgumentException if any size other than {@link #layerCount} is not positive,
	 *                                  if {@link #layerCount} is negative, or if a mixture chooses
	 *                                  no experts or more than it has
	 */
	private void validate() {
		if (dim <= 0 || hiddenDim <= 0 || headCount <= 0 || kvHeadCount <= 0 || vocabSize <= 0 || seqLen <= 0) {
			throw new IllegalArgumentException("dim, hiddenDim, headCount, kvHeadCount, vocabSize and seqLen " +
					"must be positive, not " + dim + ", " + hiddenDim + ", " + headCount + ", " + kvHeadCount +
					", " + vocabSize + ", " + seqLen);
		}

		if (layerCount < 0) {
			throw new IllegalArgumentException("layerCount must not be negative, not " + layerCount);
		}

		if (headSize <= 0) {
			throw new IllegalArgumentException("headSize must be positive, not " + headSize);
		}

		if ((experts != 0 || expertsPerToken != 0) && (expertsPerToken <= 0 || expertsPerToken > experts)) {
			throw new IllegalArgumentException("Cannot choose " + expertsPerToken + " of " + experts + " experts");
		}
	}

	/**
	 * Returns the shape of every weight of a model of this configuration, by key. A configuration
	 * that knows its models' weights overrides this; the others, whose weights are read from a
	 * checkpoint as they are, do not declare them.
	 *
	 * <p>{@link #createWeights(double, double, Random)} draws the weights in the iteration order of
	 * this map, so an override returns a map whose order is defined (a {@link java.util.LinkedHashMap}
	 * or a {@link java.util.TreeMap}); otherwise a seed would not determine the weights.</p>
	 *
	 * @return the weight shapes, by key, in initialization order
	 * @throws UnsupportedOperationException if this configuration does not declare its weights
	 */
	public Map<String, TraversalPolicy> getWeightShapes() {
		throw new UnsupportedOperationException(getClass().getSimpleName() + " does not declare its weights");
	}

	/**
	 * Returns whether the weight named {@code key} is a normalization scale, which
	 * {@link #createWeights(double, double, Random)} initializes to ones rather than drawing it.
	 *
	 * @param key a key of {@link #getWeightShapes()}
	 * @return true for a normalization scale; false unless a subclass says otherwise
	 */
	protected boolean isScaleWeight(String key) {
		return false;
	}

	/**
	 * Returns the key of the rotary inverse frequencies among {@link #getWeightShapes()}, which
	 * {@link #createWeights(double, double, Random)} computes from the rotary base rather than
	 * drawing; their shape is {@code (headSize / 2)}.
	 *
	 * @return the key, or {@code null} if the weights hold no rotary frequencies
	 */
	protected String getInvFreqKey() {
		return null;
	}

	/**
	 * Returns the shape of the rotary inverse frequencies, {@code (headSize / 2)}: one frequency
	 * for each pair of a head's channels.
	 *
	 * @return the shape
	 */
	protected TraversalPolicy getInvFreqShape() {
		return new TraversalPolicy(headSize / 2);
	}

	/**
	 * Checks that {@code weights} holds every weight of this configuration under its key with
	 * exactly the shape given by {@link #getWeightShapes()}. Entries the configuration does not
	 * declare are ignored.
	 *
	 * @param weights the weights to check
	 * @throws IllegalArgumentException if {@code weights} is null, or if a weight is missing (naming
	 *                                  it) or has the wrong shape (naming it and both shapes)
	 * @throws UnsupportedOperationException if this configuration does not declare its weights
	 */
	public void requireWeights(WeightGroup weights) {
		if (weights == null) {
			throw new IllegalArgumentException("weights must not be null");
		}

		weights.requireShapes(getWeightShapes());
	}

	/**
	 * Creates freshly initialized weights for this configuration. In the order
	 * {@link #getWeightShapes()} declares them, each weight is the rotary inverse frequencies of base {@code ropeBase} if it is
	 * {@link #getInvFreqKey() that key}, ones if it is a {@link #isScaleWeight(String) normalization
	 * scale}, and otherwise drawn from a normal distribution with mean 0 and standard deviation
	 * {@code std} using {@code random}. Only the drawn weights consume values of {@code random}, so
	 * the same seed gives the same weights however the others are interleaved.
	 *
	 * @param ropeBase rotary embedding base frequency
	 * @param std      standard deviation of the drawn weights
	 * @param random   the source of the drawn weights
	 * @return the weights, under this configuration's keys
	 * @throws IllegalArgumentException if the weights hold rotary frequencies and {@code ropeBase} is
	 *                                  not a finite positive number
	 * @throws UnsupportedOperationException if this configuration does not declare its weights
	 */
	public StateDictionary createWeights(double ropeBase, double std, Random random) {
		String invFreqKey = getInvFreqKey();
		CollectionProducer invFreqValues = invFreqKey == null ? null : computeInvFreq(headSize, ropeBase);
		StateDictionary weights = new StateDictionary(new HashMap<>());

		getWeightShapes().forEach((key, shape) -> {
			PackedCollection weight = new PackedCollection(shape);
			if (key.equals(invFreqKey)) {
				Destroyable.runOnce(a(cp(weight.each()), invFreqValues.each()).get());
			} else if (isScaleWeight(key)) {
				weight.fill(1.0);
			} else {
				Destroyable.runOnce(a(cp(weight.each()), randn(shape, 0.0, std, random).each()).get());
			}

			weights.put(key, weight);
		});

		return weights;
	}

	/**
	 * Returns the shape of the key cache, or of the value cache, of a whole decoder that decodes
	 * one token at a time: one {@code [seqLen, width]} cache per layer, stacked along a leading
	 * layer axis, where the width is that of the attention's projected keys. A model program takes
	 * one such tensor for its keys and one for its values, and gives each layer its
	 * {@code range(...)} view at that layer's position. This configuration's width is {@link #dim}.
	 *
	 * @return {@code [layerCount, seqLen, dim]}
	 */
	public TraversalPolicy keyValueCacheShape() {
		return new TraversalPolicy(layerCount, seqLen, dim);
	}

	/**
	 * Returns this configuration as the {@code settings} argument of a PDSL model, which reads
	 * each entry as {@code settings.<name>}: {@code dim}, {@code hidden_dim}, {@code layers},
	 * {@code heads}, {@code kv_heads}, {@code vocab_size} and {@code seq_len}; {@code rope_theta}
	 * and {@code epsilon} when the configuration gives them; and {@code experts} and
	 * {@code experts_per_token} for a mixture-of-experts model. Subclasses add the entries of their
	 * own architecture.
	 *
	 * @return a mutable map from PDSL entry name to value
	 */
	public Map<String, Object> toPdslSettings() {
		Map<String, Object> config = new HashMap<>();
		config.put("dim", dim);
		config.put("hidden_dim", hiddenDim);
		config.put("layers", layerCount);
		config.put("heads", headCount);
		config.put("kv_heads", kvHeadCount);
		config.put("vocab_size", vocabSize);
		config.put("seq_len", seqLen);
		if (ropeTheta > 0) config.put("rope_theta", ropeTheta);
		if (epsilon > 0) config.put("epsilon", epsilon);
		if (experts > 0) {
			config.put("experts", experts);
			config.put("experts_per_token", expertsPerToken);
		}

		return config;
	}
}
