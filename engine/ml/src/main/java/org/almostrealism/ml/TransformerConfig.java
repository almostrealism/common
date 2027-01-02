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

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Base configuration class for transformer language models.
 *
 * <p>Holds the architectural parameters common to all transformer models in this
 * framework. The binary checkpoint header format is seven consecutive 32-bit
 * little-endian integers: dim, hiddenDim, layerCount, headCount, kvHeadCount,
 * vocabSize, seqLen. A negative vocabSize indicates that the embedding weights
 * are not shared with the output classifier.</p>
 *
 * @author Michael Murray
 * @see org.almostrealism.ml.llama2.Llama2Config
 * @see org.almostrealism.ml.qwen3.Qwen3Config
 */
public class TransformerConfig {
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
	 * Reads the standard transformer configuration header from a checkpoint buffer.
	 * Consumes exactly 7 int32 values: dim, hiddenDim, layerCount, headCount,
	 * kvHeadCount, vocabSize, seqLen.
	 *
	 * @param buffer the byte buffer positioned at the start of the header
	 * @throws IllegalArgumentException for any header the explicit-parameter constructor would
	 *                                  reject
	 */
	protected TransformerConfig(ByteBuffer buffer) {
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
		this.dim = dim;
		this.hiddenDim = hiddenDim;
		this.layerCount = layerCount;
		this.headCount = headCount;
		this.kvHeadCount = kvHeadCount;
		this.vocabSize = vocabSize;
		this.seqLen = seqLen;
		this.sharedWeights = sharedWeights;
		this.headSize = headSize;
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
	private static int derivedHeadSize(int dim, int headCount) {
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
	 *                                  if {@link #layerCount} is negative, or if the query heads
	 *                                  do not divide evenly into groups, one per key/value head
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

		if (headCount % kvHeadCount != 0) {
			throw new IllegalArgumentException(headCount + " query heads cannot be grouped evenly over "
					+ kvHeadCount + " key/value heads");
		}
	}

	/**
	 * Requires a mixture of experts to choose at least one expert for each token, and no more than
	 * it has.
	 *
	 * @param expertsPerToken number of experts chosen for each token
	 * @param experts         number of experts in each layer
	 * @throws IllegalArgumentException if that many cannot be chosen
	 */
	protected static void requireExpertChoice(int expertsPerToken, int experts) {
		if (expertsPerToken <= 0 || expertsPerToken > experts) {
			throw new IllegalArgumentException("Cannot choose " + expertsPerToken + " of "
					+ experts + " experts");
		}
	}

	/**
	 * Returns the shape of the key cache, or of the value cache, of a whole decoder that decodes
	 * one token at a time: one {@code [seqLen, width]} cache per layer, stacked along a leading
	 * layer axis, where the width is that of the attention's projected keys. A model program takes
	 * one such tensor for its keys and one for its values, and gives each layer its
	 * {@code range(...)} view at that layer's position. This configuration's width is {@link #dim}.
	 * An architecture whose layers cache different numbers of rows stacks each layer's rows one
	 * after another instead, and its model program slices them the same way.
	 *
	 * @return {@code [layerCount, seqLen, dim]}
	 */
	public TraversalPolicy keyValueCacheShape() {
		return new TraversalPolicy(layerCount, seqLen, dim);
	}

	/**
	 * Returns this configuration as the {@code settings} argument of a PDSL model, which reads
	 * each entry as {@code settings.<name>}: {@code dim}, {@code hidden_dim}, {@code layers},
	 * {@code heads}, {@code kv_heads}, {@code head_size}, {@code vocab_size} and {@code seq_len}.
	 * Subclasses add the entries of their own architecture.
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
		config.put("head_size", headSize);
		config.put("vocab_size", vocabSize);
		config.put("seq_len", seqLen);
		return config;
	}
}
