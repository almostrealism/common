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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Receptor;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Full-sequence multi-head attention: self-attention over a whole sequence with a fused QKV
 * projection, cross-attention over an external context, and the scaled dot-product attention
 * core they share, including its additive logit masks (per-key masking and causal masking).
 *
 * <p>Unlike the single-position attention in {@link AttentionFeatures}, which reads keys and
 * values from a KV cache, these blocks process every position of the sequence in one pass, which
 * is what training and non-autoregressive inference need.</p>
 *
 * @see AttentionFeatures
 */
public interface SequenceAttentionFeatures extends RotationFeatures, FeedForwardFeatures {

	/**
	 * Allocates the key cache, or the value cache, of an attention that decodes one token at a
	 * time, for one layer or for every layer of a decoder stacked along a leading axis. Every
	 * entry is zero until a forward pass writes its row.
	 *
	 * @param shape the shape of the cache, {@code [seqLen, width]} for one layer
	 * @return the cache, which belongs to the caller
	 */
	default PackedCollection keyValueCache(TraversalPolicy shape) {
		PackedCollection cache = new PackedCollection(shape);
		cache.clear();
		return cache;
	}

	/**
	 * Magnitude of the negative bias added to the attention logit of a masked key, large enough
	 * that the key's softmax weight underflows to zero in single precision.
	 */
	double MASKED_LOGIT_PENALTY = 1e9;

	/**
	 * Classpath location of the asset describing parallel (full-sequence) scaled dot-product
	 * attention: the score layers ({@code sdpa_scores}, with soft-capped, causal and logit-masked
	 * forms) and the {@code sdpa_context} layer that the {@link #scaledDotProductAttention} overloads build and the
	 * layers of {@link #SEQUENCE_ATTENTION_ASSET} call. It is the full-sequence counterpart of
	 * {@link AttentionFeatures#ATTENTION_ASSET}'s autoregressive {@code attend} layer.
	 */
	String SDPA_ASSET = "/pdsl/sdpa.pdsl";

	/**
	 * Classpath location of the asset describing parallel (full-sequence) self-attention: the
	 * {@code sequence_attention} layers {@link #sequenceAttention} builds, one for each combination
	 * of query/key normalization, logit soft-capping and causal masking. It imports
	 * {@link #SDPA_ASSET} for the score and context halves.
	 */
	String SEQUENCE_ATTENTION_ASSET = "/pdsl/sequence_attention.pdsl";

	/**
	 * Creates a sequence-based multi-head attention block with fused QKV projection.
	 *
	 * <p>This implements full-sequence attention (not autoregressive) with:
	 * <ul>
	 *   <li>Fused QKV projection for efficiency</li>
	 *   <li>QK normalization for stability</li>
	 *   <li>Rotary positional embeddings (RoPE)</li>
	 *   <li>Scaled dot-product attention</li>
	 * </ul></p>
	 *
	 * @param batchSize Batch dimension
	 * @param seqLen Sequence length
	 * @param dim Model dimension
	 * @param heads Number of attention heads
	 * @param toQkvWeight Fused QKV projection weights
	 * @param toOutWeight Output projection weights
	 * @param qNormWeight Query normalization weights
	 * @param qNormBias Query normalization biases
	 * @param kNormWeight Key normalization weights
	 * @param kNormBias Key normalization biases
	 * @param invFreq RoPE inverse frequencies
	 * @return Sequence attention block
	 */
	default Block sequenceAttention(int batchSize, int seqLen, int dim, int heads,
									PackedCollection toQkvWeight, PackedCollection toOutWeight,
									PackedCollection qNormWeight, PackedCollection qNormBias,
									PackedCollection kNormWeight, PackedCollection kNormBias,
									PackedCollection invFreq) {
		return sequenceAttention(batchSize, seqLen, dim, heads,
				toQkvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, ProjectionFactory.dense());
	}

	/**
	 * Creates a sequence-based multi-head attention block with fused QKV projection
	 * and customizable projection layers.
	 *
	 * <p>This version accepts a {@link ProjectionFactory} to customize how projection
	 * layers are created, enabling LoRA or other adapter patterns without code duplication.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param seqLen Sequence length
	 * @param dim Model dimension
	 * @param heads Number of attention heads
	 * @param toQkvWeight Fused QKV projection weights
	 * @param toOutWeight Output projection weights
	 * @param qNormWeight Query normalization weights
	 * @param qNormBias Query normalization biases
	 * @param kNormWeight Key normalization weights
	 * @param kNormBias Key normalization biases
	 * @param invFreq RoPE inverse frequencies
	 * @param projectionFactory Factory for creating projection layers
	 * @return Sequence attention block
	 */
	default Block sequenceAttention(int batchSize, int seqLen, int dim, int heads,
									PackedCollection toQkvWeight, PackedCollection toOutWeight,
									PackedCollection qNormWeight, PackedCollection qNormBias,
									PackedCollection kNormWeight, PackedCollection kNormBias,
									PackedCollection invFreq,
									ProjectionFactory projectionFactory) {
		return sequenceAttention(batchSize, seqLen, dim, heads,
				toQkvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, projectionFactory, NormalizationType.LAYER, null, null, 0.0);
	}

	/**
	 * Creates a sequence-based multi-head attention block with a selectable query/key
	 * normalization family, an optional value padding mask, an optional key mask and optional
	 * logit soft-capping.
	 *
	 * <p>This is the fully specified overload; every other {@code sequenceAttention} routes here
	 * with {@link NormalizationType#LAYER}, no masks and no soft-cap. The two masks serve two
	 * conventions for padded sequences: the padding mask zeroes the value vectors at masked
	 * positions so they contribute nothing to any output while still occupying their softmax
	 * slots (value masking), whereas the key mask removes masked keys from the softmax entirely
	 * (logit masking). Query/key normalization is skipped when {@code qNormWeight} is
	 * {@code null}.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param seqLen Sequence length
	 * @param dim Model dimension
	 * @param heads Number of attention heads
	 * @param toQkvWeight Fused QKV projection weights
	 * @param toOutWeight Output projection weights
	 * @param qNormWeight Query normalization weights ({@code null} for no query/key normalization)
	 * @param qNormBias Query normalization biases ({@code null} for none)
	 * @param kNormWeight Key normalization weights
	 * @param kNormBias Key normalization biases ({@code null} for none)
	 * @param invFreq RoPE inverse frequencies
	 * @param projectionFactory Factory for creating projection layers
	 * @param qkNorm Family of the query/key normalization
	 * @param paddingMask Per-position validity, shape {@code (batch, seqLen)} with one for a
	 *                    valid position and zero for padding, or {@code null} for no value masking
	 * @param keyMask Per-key validity, shape {@code (batch, seqLen)}, or {@code null} for no
	 *                logit masking
	 * @param logitSoftcap Soft-cap applied to the scaled attention logits, or {@code 0} for none
	 * @return Sequence attention block
	 */
	default Block sequenceAttention(int batchSize, int seqLen, int dim, int heads,
									PackedCollection toQkvWeight, PackedCollection toOutWeight,
									PackedCollection qNormWeight, PackedCollection qNormBias,
									PackedCollection kNormWeight, PackedCollection kNormBias,
									PackedCollection invFreq,
									ProjectionFactory projectionFactory,
									NormalizationType qkNorm,
									Producer<PackedCollection> paddingMask,
									Producer<PackedCollection> keyMask,
									double logitSoftcap) {
		return sequenceAttention(batchSize, seqLen, dim, heads,
				toQkvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, projectionFactory, qkNorm, paddingMask, keyMask, logitSoftcap, false);
	}

	/**
	 * Creates a sequence-based multi-head attention block with every option, including causal
	 * masking.
	 *
	 * <p>This is the fully specified overload; every other {@code sequenceAttention} routes here.
	 * The structure is not assembled here: it is a layer of {@link #SEQUENCE_ATTENTION_ASSET}, in
	 * which the fused projection output is split into query, key and value parts, the key and value
	 * parts become branches and the query part continues as the main path, which is permuted to
	 * {@code (batch, heads, seqLen, dimHead)}, normalized (when {@code qNormWeight} is given),
	 * rotated, attended over the key and value branches, permuted back and projected. This method
	 * builds the two projections with {@code projectionFactory}, binds them with the weights and the
	 * masks, and builds the layer for the requested query/key normalization, soft-cap and causal
	 * masking. A missing mask is bound as an all-ones mask, which leaves every value and every logit
	 * unchanged.</p>
	 *
	 * <p>When {@code causal} is set, position {@code i} attends only to keys {@code j <= i}: the
	 * {@link #causalLogitMask lower-triangular logit mask} is added to the attention logits before
	 * the softmax over key positions, alongside the key mask, so a key is attended only when it is
	 * both causally allowed and unmasked.</p>
	 *
	 * <p>The key and value branches are the second operands of the two attention products rather
	 * than host-side copies, so the backward pass delivers gradients to the query, key and value
	 * slices of {@code toQkvWeight} alike.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param seqLen Sequence length
	 * @param dim Model dimension
	 * @param heads Number of attention heads
	 * @param toQkvWeight Fused QKV projection weights, shape {@code (3 * dim, dim)}
	 * @param toOutWeight Output projection weights
	 * @param qNormWeight Query normalization weights ({@code null} for no query/key normalization)
	 * @param qNormBias Query normalization biases ({@code null} for none)
	 * @param kNormWeight Key normalization weights ({@code null} exactly when {@code qNormWeight} is)
	 * @param kNormBias Key normalization biases ({@code null} for none)
	 * @param invFreq RoPE inverse frequencies
	 * @param projectionFactory Factory for creating projection layers
	 * @param qkNorm Family of the query/key normalization
	 * @param paddingMask Per-position validity, shape {@code (batch, seqLen)}, or {@code null}
	 * @param keyMask Per-key validity, shape {@code (batch, seqLen)}, or {@code null}
	 * @param logitSoftcap Soft-cap applied to the scaled attention logits, or {@code 0} for none
	 * @param causal Whether each position may attend only to itself and earlier positions
	 * @return Sequence attention block
	 * @throws IllegalArgumentException if only one of {@code qNormWeight} and {@code kNormWeight}
	 *                                  is supplied
	 */
	default Block sequenceAttention(int batchSize, int seqLen, int dim, int heads,
									PackedCollection toQkvWeight, PackedCollection toOutWeight,
									PackedCollection qNormWeight, PackedCollection qNormBias,
									PackedCollection kNormWeight, PackedCollection kNormBias,
									PackedCollection invFreq,
									ProjectionFactory projectionFactory,
									NormalizationType qkNorm,
									Producer<PackedCollection> paddingMask,
									Producer<PackedCollection> keyMask,
									double logitSoftcap,
									boolean causal) {
		Map<String, Object> args = sequenceAttentionArguments(batchSize, seqLen, dim, heads,
				toQkvWeight, toOutWeight, qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, projectionFactory, paddingMask, keyMask);
		args.put("softcap", logitSoftcap);

		String layer = "sequence_attention" + queryKeyNormalization(qNormWeight, qkNorm)
				+ (logitSoftcap > 0.0 ? "_softcapped" : "") + (causal ? "_causal" : "");

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SEQUENCE_ATTENTION_ASSET), layer,
				shape(batchSize, seqLen, dim), args);
	}

	/**
	 * Binds the arguments every full-sequence self-attention layer takes — those of
	 * {@link #SEQUENCE_ATTENTION_ASSET} and of {@code /pdsl/differential_attention.pdsl}: the batch,
	 * sequence and head geometry, the fused and output projections built with
	 * {@code projectionFactory} (so adapters wrap them), the query/key normalization weights, the
	 * rotary frequencies and the two masks. A missing mask is bound as an all-ones mask, which leaves
	 * every value and every logit unchanged. Each layer takes further arguments of its own, with which
	 * the caller completes the map.
	 *
	 * @param batchSize         batch dimension
	 * @param seqLen            sequence length
	 * @param dim               model dimension
	 * @param heads             number of attention heads
	 * @param toQkvWeight       fused projection weights, as wide as the layer's sections
	 * @param toOutWeight       output projection weights
	 * @param qNormWeight       query normalization weights ({@code null} for no query/key normalization)
	 * @param qNormBias         query normalization biases ({@code null} for none)
	 * @param kNormWeight       key normalization weights ({@code null} exactly when {@code qNormWeight} is)
	 * @param kNormBias         key normalization biases ({@code null} for none)
	 * @param invFreq           RoPE inverse frequencies
	 * @param projectionFactory factory for creating projection layers
	 * @param paddingMask       per-position validity, shape {@code (batch, seqLen)}, or {@code null}
	 * @param keyMask           per-key validity, shape {@code (batch, seqLen)}, or {@code null}
	 * @return the argument bindings, to be completed with the layer-specific arguments
	 * @throws IllegalArgumentException if only one of {@code qNormWeight} and {@code kNormWeight}
	 *                                  is supplied, or {@code heads} does not divide {@code dim}
	 */
	default Map<String, Object> sequenceAttentionArguments(int batchSize, int seqLen, int dim, int heads,
														   PackedCollection toQkvWeight,
														   PackedCollection toOutWeight,
														   PackedCollection qNormWeight, PackedCollection qNormBias,
														   PackedCollection kNormWeight, PackedCollection kNormBias,
														   PackedCollection invFreq,
														   ProjectionFactory projectionFactory,
														   Producer<PackedCollection> paddingMask,
														   Producer<PackedCollection> keyMask) {
		if ((qNormWeight == null) != (kNormWeight == null)) {
			throw new IllegalArgumentException("QK-Norm requires both query and key weights");
		}

		TraversalPolicy inputShape = shape(batchSize, seqLen, dim);
		Map<String, Object> args = new HashMap<>();
		args.put("batch", batchSize);
		args.put("seq_len", seqLen);
		args.put("heads", heads);
		args.put("head_dim", headWidth(dim, heads));
		args.put("qkv_projection", PdslLoader.owned(projectionFactory.create(inputShape, toQkvWeight,
				AdapterConfig.TargetLayer.SELF_ATTENTION_QKV)));
		args.put("out_projection", PdslLoader.owned(projectionFactory.create(inputShape, toOutWeight,
				AdapterConfig.TargetLayer.SELF_ATTENTION_OUT)));
		args.put("q_norm_weight", qNormWeight);
		args.put("q_norm_bias", qNormBias);
		args.put("k_norm_weight", kNormWeight);
		args.put("k_norm_bias", kNormBias);
		args.put("inv_freq", invFreq);
		args.put("padding_mask", paddingMask != null ? paddingMask : everyPositionValid(batchSize, seqLen));
		args.put("key_mask", keyMask != null ? keyMask : everyPositionValid(batchSize, seqLen));
		return args;
	}

	/**
	 * Names the query/key normalization in the layer names of the full-sequence self-attention
	 * assets, which give each normalization a layer of its own: nothing without normalization,
	 * {@code _qk_rmsnorm} for RMSNorm and {@code _qk_layernorm} for LayerNorm.
	 *
	 * @param qNormWeight query normalization weights, {@code null} for no query/key normalization
	 * @param qkNorm      family of the query/key normalization
	 * @return the suffix that names the normalization
	 */
	default String queryKeyNormalization(PackedCollection qNormWeight, NormalizationType qkNorm) {
		if (qNormWeight == null) {
			return "";
		}

		return qkNorm == NormalizationType.RMS ? "_qk_rmsnorm" : "_qk_layernorm";
	}

	/**
	 * Creates a cross-attention block for attending over external context.
	 *
	 * <p>Cross-attention allows the model to attend to a different sequence (context) than
	 * the main input. This is used in encoder-decoder architectures where the decoder
	 * attends to encoder outputs.</p>
	 *
	 * <p>Implementation details:
	 * <ul>
	 *   <li>Queries (Q) come from the main input</li>
	 *   <li>Keys (K) and Values (V) come from the context input</li>
	 *   <li>QK normalization for stability</li>
	 *   <li>No rotary embeddings (context positions are independent)</li>
	 * </ul></p>
	 *
	 * @param batchSize Batch dimension
	 * @param querySeqLen Query sequence length
	 * @param contextSeqLen Context sequence length
	 * @param dim Model dimension
	 * @param heads Number of attention heads
	 * @param toQWeight Query projection weights
	 * @param toKvWeight Fused KV projection weights for context
	 * @param toOutWeight Output projection weights
	 * @param qNormWeight Query normalization weights
	 * @param qNormBias Query normalization biases
	 * @param kNormWeight Key normalization weights
	 * @param kNormBias Key normalization biases
	 * @param contextInput Context block to attend over
	 * @param attentionScores Optional receptor to capture attention weights
	 * @return Cross-attention block
	 */
	default Block sequenceCrossAttention(int batchSize, int querySeqLen, int contextSeqLen,
										 int dim, int heads,
										 PackedCollection toQWeight, PackedCollection toKvWeight,
										 PackedCollection toOutWeight,
										 PackedCollection qNormWeight, PackedCollection qNormBias,
										 PackedCollection kNormWeight, PackedCollection kNormBias,
										 Block contextInput, Receptor<PackedCollection> attentionScores) {
		return sequenceCrossAttention(batchSize, querySeqLen, contextSeqLen, dim, heads,
				toQWeight, toKvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				contextInput, attentionScores, ProjectionFactory.dense());
	}

	/**
	 * Creates a cross-attention block with customizable projection layers, using layer
	 * normalization for the query/key norms.
	 *
	 * <p>This version accepts a {@link ProjectionFactory} to customize how projection
	 * layers are created, enabling LoRA or other adapter patterns without code duplication.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param querySeqLen Query sequence length
	 * @param contextSeqLen Context sequence length
	 * @param dim Model dimension
	 * @param heads Number of attention heads
	 * @param toQWeight Query projection weights
	 * @param toKvWeight Fused KV projection weights for context
	 * @param toOutWeight Output projection weights
	 * @param qNormWeight Query normalization weights
	 * @param qNormBias Query normalization biases
	 * @param kNormWeight Key normalization weights
	 * @param kNormBias Key normalization biases
	 * @param contextInput Context block to attend over
	 * @param attentionScores Optional receptor to capture attention weights
	 * @param projectionFactory Factory for creating projection layers
	 * @return Cross-attention block
	 */
	default Block sequenceCrossAttention(int batchSize, int querySeqLen, int contextSeqLen,
										 int dim, int heads,
										 PackedCollection toQWeight, PackedCollection toKvWeight,
										 PackedCollection toOutWeight,
										 PackedCollection qNormWeight, PackedCollection qNormBias,
										 PackedCollection kNormWeight, PackedCollection kNormBias,
										 Block contextInput, Receptor<PackedCollection> attentionScores,
										 ProjectionFactory projectionFactory) {
		return sequenceCrossAttention(batchSize, querySeqLen, contextSeqLen, dim, heads,
				toQWeight, toKvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				contextInput, attentionScores, projectionFactory, NormalizationType.LAYER);
	}

	/**
	 * Creates a cross-attention block with customizable projection layers and query/key
	 * normalization family, so that a block builder can be parameterized by the normalization
	 * its checkpoint was trained with.
	 *
	 * <p>This version accepts a {@link ProjectionFactory} to customize how projection
	 * layers are created, enabling LoRA or other adapter patterns without code duplication.</p>
	 *
	 * <p>The keys and values are computed on a {@link Block#branch() branch} of {@code contextInput}
	 * and fed to the score and context products as graph operands (see the {@link Block}-valued
	 * {@link #scaledDotProductAttention(int, int, int, int, int, Block, Block, Receptor) overload}),
	 * so the backward pass delivers gradients to both halves of {@code toKvWeight} and to the key
	 * normalization weights — the key and value projections of the context train rather than staying
	 * frozen at their initialization.</p>
	 *
	 * <p>{@code contextInput} is an input of the same {@link org.almostrealism.model.Model} as the
	 * query (added with {@link org.almostrealism.model.Model#addInput(Block)}) and fed alongside it,
	 * so the context's keys and values are produced by the same compiled pass that consumes them and
	 * the backward pass reaches their projections.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param querySeqLen Query sequence length
	 * @param contextSeqLen Context sequence length
	 * @param dim Model dimension
	 * @param heads Number of attention heads
	 * @param toQWeight Query projection weights
	 * @param toKvWeight Fused KV projection weights for context
	 * @param toOutWeight Output projection weights
	 * @param qNormWeight Query normalization weights
	 * @param qNormBias Query normalization biases
	 * @param kNormWeight Key normalization weights
	 * @param kNormBias Key normalization biases
	 * @param contextInput Context block to attend over
	 * @param attentionScores Optional receptor to capture attention weights
	 * @param projectionFactory Factory for creating projection layers
	 * @param normType Family of the query/key normalization
	 * @return Cross-attention block
	 */
	default Block sequenceCrossAttention(int batchSize, int querySeqLen, int contextSeqLen,
										 int dim, int heads,
										 PackedCollection toQWeight, PackedCollection toKvWeight,
										 PackedCollection toOutWeight,
										 PackedCollection qNormWeight, PackedCollection qNormBias,
										 PackedCollection kNormWeight, PackedCollection kNormBias,
										 Block contextInput, Receptor<PackedCollection> attentionScores,
										 ProjectionFactory projectionFactory,
										 NormalizationType normType) {
		int dimHead = headWidth(dim, heads);
		TraversalPolicy queryShape = shape(batchSize, querySeqLen, dim);
		Block queries = projectionFactory.create(queryShape, toQWeight,
				AdapterConfig.TargetLayer.CROSS_ATTENTION_Q);

		// Process context input through separate branch for K and V
		SequentialBlock contextBranch = contextInput.branch();
		contextBranch.add(projectionFactory.create(contextInput.getOutputShape(), toKvWeight,
				AdapterConfig.TargetLayer.CROSS_ATTENTION_KV));
		contextBranch.reshape(batchSize, contextSeqLen, 2, dim);

		List<Block> kv = contextBranch.split(shape(batchSize, contextSeqLen, 1, dim), 0);
		SequentialBlock k = (SequentialBlock) kv.get(0);
		SequentialBlock v = (SequentialBlock) kv.get(1);

		// Lay K and V out as (batch, heads, contextSeqLen, dimHead)
		k.add(headLayout("split_heads", k.getOutputShape(), contextSeqLen, heads, dimHead));
		v.add(headLayout("split_heads", v.getOutputShape(), contextSeqLen, heads, dimHead));

		// Apply K normalization (no rotary for context keys/values)
		k.add(norm(normType, kNormWeight, kNormBias, 1e-6));

		return crossAttentionOver(queries, norm(normType, qNormWeight, qNormBias, 1e-6), heads, k, v,
				null, attentionScores, projectionFactory.create(queryShape, toOutWeight,
						AdapterConfig.TargetLayer.CROSS_ATTENTION_OUT));
	}

	/**
	 * Assembles cross-attention from its parts, for every cross-attention this interface builds:
	 * the sequence is projected to queries, laid out one row per head and optionally normalized,
	 * attends to keys and values computed from the context, and is laid out as a sequence again and
	 * projected. The attention itself is {@link #scaledDotProductAttentionOver}. What differs between
	 * the builders is only how each makes the parts: a fused or a separate key and value projection,
	 * a query and key normalization or none, adapters, biases.
	 *
	 * @param queries         the query projection, {@code [batch, seqLen, dim] -> [batch, seqLen, inner]}
	 * @param queryNorm       the normalization of each head's queries, or {@code null} for none
	 * @param heads           the number of attention heads, dividing {@code inner}
	 * @param keys            the block producing the keys, {@code [batch, heads, contextSeqLen, inner / heads]}
	 * @param values          the block producing the values, of the same shape
	 * @param contextMask     the block producing one validity value per context token,
	 *                        {@code [batch, contextSeqLen]}, or {@code null} when every token is valid
	 * @param attentionScores optional receptor to capture the attention weights, or {@code null}
	 * @param output          the output projection, whose input is {@code [batch, seqLen, inner]}
	 * @return the cross-attention block
	 * @throws IllegalArgumentException if {@code heads} does not divide the width of the queries
	 */
	private Block crossAttentionOver(Block queries, Function<TraversalPolicy, CellularLayer> queryNorm, int heads,
									 Block keys, Block values, Block contextMask,
									 Receptor<PackedCollection> attentionScores, Block output) {
		TraversalPolicy queryShape = queries.getOutputShape();
		int batchSize = queryShape.length(0);
		int seqLen = queryShape.length(1);
		int dimHead = headWidth(queryShape.length(2), heads);

		SequentialBlock attention = new SequentialBlock(queries.getInputShape());
		attention.add(queries);
		attention.add(headLayout("split_heads", queryShape, seqLen, heads, dimHead));
		if (queryNorm != null) attention.add(queryNorm);
		attention.add(scaledDotProductAttentionOver(batchSize, seqLen, keys.getOutputShape().length(2),
				heads, dimHead, keys, values, attentionScores, 0.0, contextMask, null));
		attention.add(headLayout("merge_heads", attention.getOutputShape(), seqLen, heads, dimHead));
		attention.add(output);
		return attention;
	}

	/**
	 * Builds the {@code split_heads} or the {@code merge_heads} layer of
	 * {@link #SEQUENCE_ATTENTION_ASSET}, the definition of the layout with one row per head that
	 * self-attention uses as well: {@code [batch, seqLen, heads * dimHead]} to
	 * {@code [batch, heads, seqLen, dimHead]}, or back.
	 *
	 * @param layer      {@code split_heads} or {@code merge_heads}
	 * @param inputShape the shape of the layer's input, whose first axis is the batch
	 * @param seqLen     the sequence length
	 * @param heads      the number of attention heads
	 * @param dimHead    the width of each head
	 * @return the block changing the layout
	 */
	private Block headLayout(String layer, TraversalPolicy inputShape, int seqLen, int heads, int dimHead) {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", inputShape.length(0));
		args.put("seq_len", seqLen);
		args.put("heads", heads);
		args.put("head_dim", dimHead);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SEQUENCE_ATTENTION_ASSET), layer, inputShape, args);
	}

	/**
	 * Returns the width of each head of a multi-head attention.
	 *
	 * @param inner the width of the query, key and value projections
	 * @param heads the number of attention heads
	 * @return {@code inner / heads}
	 * @throws IllegalArgumentException if {@code heads} is not positive or does not divide {@code inner}
	 */
	private static int headWidth(int inner, int heads) {
		if (heads <= 0 || inner % heads != 0) {
			throw new IllegalArgumentException(heads + " heads do not divide an attention " + inner + " wide");
		}

		return inner / heads;
	}

	/**
	 * Builds bidirectional self-attention with separate query, key, value and output projections
	 * and no position rotation or query/key normalization: the {@code projected_self_attention}
	 * layer of {@link #SEQUENCE_ATTENTION_ASSET}. Every position of a
	 * {@code [batch, seqLen, dim]} sequence attends to every position of its own batch entry.
	 *
	 * @param batchSize the batch dimension
	 * @param seqLen    the sequence length
	 * @param heads     the number of attention heads, dividing the projections' width
	 * @param wq        query projection, {@code [inner, dim]}
	 * @param bq        query bias, {@code [inner]}, or {@code null}
	 * @param wk        key projection, {@code [inner, dim]}
	 * @param bk        key bias, {@code [inner]}, or {@code null}
	 * @param wv        value projection, {@code [inner, dim]}
	 * @param bv        value bias, {@code [inner]}, or {@code null}
	 * @param wo        output projection, {@code [dim, inner]}
	 * @param bo        output bias, {@code [dim]}, or {@code null}
	 * @return the self-attention block, {@code [batch, seqLen, dim] -> [batch, seqLen, dim]}
	 * @throws IllegalArgumentException if {@code heads} does not divide the projections' width
	 */
	default Block projectedSelfAttention(int batchSize, int seqLen, int heads,
										 PackedCollection wq, PackedCollection bq,
										 PackedCollection wk, PackedCollection bk,
										 PackedCollection wv, PackedCollection bv,
										 PackedCollection wo, PackedCollection bo) {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", batchSize);
		args.put("seq_len", seqLen);
		args.put("heads", heads);
		args.put("head_dim", headWidth(wq.getShape().length(0), heads));
		args.put("wq", wq);
		args.put("bq", bq);
		args.put("wk", wk);
		args.put("bk", bk);
		args.put("wv", wv);
		args.put("bv", bv);
		args.put("wo", wo);
		args.put("bo", bo);
		args.put("key_mask", everyPositionValid(batchSize, seqLen));

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SEQUENCE_ATTENTION_ASSET), "projected_self_attention",
				shape(batchSize, seqLen, wq.getShape().length(1)), args);
	}

	/**
	 * Builds cross-attention from a sequence to an encoder context with separate query, key,
	 * value and output projections and no position rotation or query/key normalization: the attention
	 * of a latent diffusion U-Net to its text conditioning. It is the attention
	 * {@link #sequenceCrossAttention} builds, whose keys and values come from one fused projection
	 * and whose queries and keys are normalized, with these parts in their place.
	 *
	 * <p>The keys and values are projected by {@link #contextHeads} on {@link Block#branch() branches}
	 * of {@code context} and feed the score and context products as graph operands, so a backward
	 * pass reaches the key and value projections.
	 * {@code context} is an input of the same {@link org.almostrealism.model.Model} as the query
	 * (added with {@link org.almostrealism.model.Model#addInput(Block)}).</p>
	 *
	 * @param batchSize     the batch dimension
	 * @param seqLen        the query sequence length
	 * @param contextSeqLen the number of context tokens
	 * @param heads         the number of attention heads, dividing the projections' width
	 * @param wq            query projection, {@code [inner, dim]}
	 * @param bq            query bias, {@code [inner]}, or {@code null}
	 * @param wk            key projection, {@code [inner, contextDim]}
	 * @param bk            key bias, {@code [inner]}, or {@code null}
	 * @param wv            value projection, {@code [inner, contextDim]}
	 * @param bv            value bias, {@code [inner]}, or {@code null}
	 * @param wo            output projection, {@code [dim, inner]}
	 * @param bo            output bias, {@code [dim]}, or {@code null}
	 * @param context       the block producing the context, {@code [batch, contextSeqLen, contextDim]}
	 * @param contextMask   the block producing one validity value per context token,
	 *                      {@code [batch, contextSeqLen]}, computed from an input of the same model
	 *                      as the context, or {@code null} when every token is valid
	 * @return the cross-attention block, {@code [batch, seqLen, dim] -> [batch, seqLen, dim]}
	 * @throws IllegalArgumentException if {@code heads} does not divide the projections' width, or
	 *                                  the context does not hold {@code contextSeqLen} tokens
	 */
	default Block projectedCrossAttention(int batchSize, int seqLen, int contextSeqLen, int heads,
										  PackedCollection wq, PackedCollection bq,
										  PackedCollection wk, PackedCollection bk,
										  PackedCollection wv, PackedCollection bv,
										  PackedCollection wo, PackedCollection bo,
										  Block context, Block contextMask) {
		TraversalPolicy contextShape = context.getOutputShape();
		if (contextShape.length(0) != batchSize || contextShape.length(1) != contextSeqLen) {
			throw new IllegalArgumentException("Context " + contextShape + " does not hold " + contextSeqLen
					+ " tokens for each of " + batchSize + " batch entries");
		}

		return crossAttentionOver(dense(shape(batchSize, seqLen, wq.getShape().length(1)), wq, bq, false),
				null, heads, contextHeads(context, heads, wk, bk), contextHeads(context, heads, wv, bv),
				contextMask, null,
				dense(shape(batchSize, seqLen, wo.getShape().length(1)), wo, bo, false));
	}

	/**
	 * Projects an encoder context to the keys or values of an attention, one row per head, on a
	 * {@link Block#branch() branch} of the block producing the context:
	 * {@code [batch, contextSeqLen, contextDim] -> [batch, heads, contextSeqLen, inner / heads]}.
	 * The projection is a layer of the graph, so a backward pass through whatever reads the branch
	 * reaches its weights.
	 *
	 * @param context the block producing the context, {@code [batch, contextSeqLen, contextDim]}
	 * @param heads   the number of attention heads, dividing {@code inner}
	 * @param weight  the projection, {@code [inner, contextDim]}
	 * @param bias    the projection bias, {@code [inner]}, or {@code null}
	 * @return the branch producing the projected context, one row per head
	 * @throws IllegalArgumentException if {@code heads} does not divide {@code inner}
	 */
	private Block contextHeads(Block context, int heads, PackedCollection weight, PackedCollection bias) {
		int dimHead = headWidth(weight.getShape().length(0), heads);
		SequentialBlock projected = context.branch();
		projected.add(dense(weight, bias));
		projected.add(headLayout("split_heads", projected.getOutputShape(),
				context.getOutputShape().length(1), heads, dimHead));
		return projected;
	}

	/**
	 * Builds a scaled dot-product attention block using the same sequence length for queries and context.
	 *
	 * @param batchSize Batch dimension
	 * @param seqLen    Sequence length for both queries and context
	 * @param heads     Number of attention heads
	 * @param dimHead   Dimension per head
	 * @param k         Key tensor (batch, heads, seqLen, dimHead)
	 * @param v         Value tensor (batch, heads, seqLen, dimHead)
	 * @return Block computing softmax(Q @ K^T / sqrt(dimHead)) @ V
	 */
	default Block scaledDotProductAttention(int batchSize, int seqLen, int heads, int dimHead,
											PackedCollection k, PackedCollection v) {
		return scaledDotProductAttention(batchSize, seqLen, seqLen, heads, dimHead, k, v, null);
	}

	/**
	 * Builds a scaled dot-product attention block with optional attention score capture.
	 *
	 * @param batchSize       Batch dimension
	 * @param seqLen          Sequence length for both queries and context
	 * @param heads           Number of attention heads
	 * @param dimHead         Dimension per head
	 * @param k               Key tensor (batch, heads, seqLen, dimHead)
	 * @param v               Value tensor (batch, heads, seqLen, dimHead)
	 * @param attentionScores Optional receptor to receive the attention weight matrix; may be null
	 * @return Block computing softmax(Q @ K^T / sqrt(dimHead)) @ V
	 */
	default Block scaledDotProductAttention(int batchSize, int seqLen, int heads, int dimHead,
											PackedCollection k, PackedCollection v,
											Receptor<PackedCollection> attentionScores) {
		return scaledDotProductAttention(batchSize, seqLen, seqLen, heads, dimHead, k, v, attentionScores);
	}

	/**
	 * Computes scaled dot-product attention: softmax(Q @ K^T / sqrt(d_k)) @ V
	 * This implementation properly handles K and V as tensor data rather than computational blocks.
	 *
	 * @param batchSize batch dimension
	 * @param querySeqLen sequence length for queries
	 * @param contextSeqLen sequence length for context (keys/values)
	 * @param heads number of attention heads
	 * @param dimHead dimension per head
	 * @param k key tensor data (batch, heads, seqLenK, dimHead)
	 * @param v value tensor data (batch, heads, seqLenV, dimHead)
	 */
	default Block scaledDotProductAttention(int batchSize, int querySeqLen, int contextSeqLen, int heads, int dimHead,
											PackedCollection k, PackedCollection v,
											Receptor<PackedCollection> attentionScores) {
		return scaledDotProductAttention(batchSize, querySeqLen, contextSeqLen, heads, dimHead,
				k, v, attentionScores, 0.0, null);
	}

	/**
	 * Builds bidirectional scaled dot-product attention over a whole sequence at once,
	 * {@code softmax(mask(softcap(Q Kᵀ / sqrt(d_k)))) V}, as the overload with a {@code causal} flag
	 * builds it with causal masking off.
	 *
	 * @param batchSize batch dimension
	 * @param querySeqLen sequence length for queries
	 * @param contextSeqLen sequence length for context (keys/values)
	 * @param heads number of attention heads
	 * @param dimHead dimension per head
	 * @param k key tensor data (batch, heads, seqLenK, dimHead)
	 * @param v value tensor data (batch, heads, seqLenV, dimHead)
	 * @param attentionScores Optional receptor to receive the attention weight matrix; may be null
	 * @param logitSoftcap the soft-cap applied to the scaled logits, or {@code 0} for none
	 * @param keyMask per-key validity, shape {@code (batch, contextSeqLen)} with one for a key that
	 *                may be attended and zero for one that may not, or {@code null} for no masking
	 * @return Block computing the attention output
	 */
	default Block scaledDotProductAttention(int batchSize, int querySeqLen, int contextSeqLen, int heads, int dimHead,
											PackedCollection k, PackedCollection v,
											Receptor<PackedCollection> attentionScores,
											double logitSoftcap, Producer<PackedCollection> keyMask) {
		return scaledDotProductAttention(batchSize, querySeqLen, contextSeqLen, heads, dimHead,
				k, v, attentionScores, logitSoftcap, keyMask, false);
	}

	/**
	 * Builds scaled dot-product attention over a whole sequence at once from the {@link #SDPA_ASSET}
	 * asset, with every masking option: {@code softmax(mask(softcap(Q Kᵀ / sqrt(d_k)))) V}.
	 * Soft-capping squashes the scaled logits to {@code cap * tanh(logit / cap)}; the key mask adds a
	 * large negative bias to the logits of masked keys, and causal masking to the logits of every key
	 * after the query's own position, so those keys receive no attention.
	 *
	 * <p>This is the {@link #scaledDotProductAttention(int, int, int, int, int, Producer, Producer,
	 * Receptor, double, Producer, Producer) producer-valued overload} over the two tensors, with
	 * {@link #causalLogitMask} as the logit mask when causal masking is requested, so the two build
	 * the same computation.</p>
	 *
	 * <p>The keys and values enter the computation as constants, so no gradient flows to whatever
	 * produced them. Attention that computes its keys and values in the same graph and trains them
	 * reads them from branches instead: {@link #sequenceAttention} from branches of its asset layer,
	 * and {@link #sequenceCrossAttention} through the {@link Block}-valued
	 * {@link #scaledDotProductAttention(int, int, int, int, int, Block, Block, Receptor) overload}.</p>
	 *
	 * @param batchSize batch dimension
	 * @param querySeqLen sequence length for queries
	 * @param contextSeqLen sequence length for context (keys/values)
	 * @param heads number of attention heads
	 * @param dimHead dimension per head
	 * @param k key tensor data (batch, heads, seqLenK, dimHead)
	 * @param v value tensor data (batch, heads, seqLenV, dimHead)
	 * @param attentionScores Optional receptor to receive the attention weight matrix; may be null
	 * @param logitSoftcap the soft-cap applied to the scaled logits, or {@code 0} for none
	 * @param keyMask per-key validity, shape {@code (batch, contextSeqLen)}, or {@code null}
	 * @param causal whether query {@code i} may attend only to keys {@code j <= i}
	 * @return Block computing the attention output
	 */
	default Block scaledDotProductAttention(int batchSize, int querySeqLen, int contextSeqLen, int heads, int dimHead,
											PackedCollection k, PackedCollection v,
											Receptor<PackedCollection> attentionScores,
											double logitSoftcap, Producer<PackedCollection> keyMask,
											boolean causal) {
		return scaledDotProductAttention(batchSize, querySeqLen, contextSeqLen, heads, dimHead,
				cp(k), cp(v), attentionScores, logitSoftcap, keyMask,
				causal ? causalLogitMask(shape(batchSize, heads, querySeqLen, contextSeqLen)) : null);
	}

	/**
	 * Builds scaled dot-product attention over keys and values that are computed by the graph, with an
	 * additive mask of the query-key logits: {@code softmax(softcap(Q Kᵀ / sqrt(d_k)) + mask) V}. The
	 * queries are the input of the block, so whatever stage precedes it computes them.
	 *
	 * <p>The logit mask is the general form of attention masking. It is added to the logits, so zero
	 * leaves a query free to attend a key, {@link #MASKED_LOGIT_PENALTY -MASKED_LOGIT_PENALTY} removes
	 * the key from that query's softmax, and any other value is a bias (a relative position bias, for
	 * example). It may differ for every query, which the per-key {@code keyMask} cannot express; when
	 * both are given, both apply. Causal masking is the mask {@link #causalLogitMask} builds.</p>
	 *
	 * <p>The producers are constants to the backward pass. Keys and values that train are computed by
	 * blocks and given to the {@link #scaledDotProductAttention(int, int, int, int, int, Block, Block,
	 * Receptor, double, Producer, Producer) block-valued overload}.</p>
	 *
	 * @param batchSize       batch dimension
	 * @param querySeqLen     sequence length for queries
	 * @param contextSeqLen   sequence length for context (keys/values)
	 * @param heads           number of attention heads
	 * @param dimHead         dimension per head
	 * @param k               computed keys, shape {@code (batch, heads, contextSeqLen, dimHead)}
	 * @param v               computed values, shape {@code (batch, heads, contextSeqLen, dimHead)}
	 * @param attentionScores optional receptor to receive the attention weight matrix; may be null
	 * @param logitSoftcap    the soft-cap applied to the scaled logits, or {@code 0} for none
	 * @param keyMask         per-key validity, shape {@code (batch, contextSeqLen)}, or {@code null}
	 * @param logitMask       values added to the logits, shape {@code (batch, heads, querySeqLen,
	 *                        contextSeqLen)} or trailing axes of it such as {@code (querySeqLen,
	 *                        contextSeqLen)}, which every batch entry and head then share; or
	 *                        {@code null} for none
	 * @return Block computing the attention output
	 */
	default Block scaledDotProductAttention(int batchSize, int querySeqLen, int contextSeqLen, int heads, int dimHead,
											Producer<PackedCollection> k, Producer<PackedCollection> v,
											Receptor<PackedCollection> attentionScores,
											double logitSoftcap, Producer<PackedCollection> keyMask,
											Producer<PackedCollection> logitMask) {
		return scaledDotProductAttentionOver(batchSize, querySeqLen, contextSeqLen, heads, dimHead,
				k, v, attentionScores, logitSoftcap, keyMask, logitMask);
	}

	/**
	 * Builds scaled dot-product attention whose keys and values are computed by {@link Block}s in the
	 * same graph, so a backward pass delivers gradients to whatever produced them. This is the
	 * gradient-carrying counterpart of the {@link PackedCollection}-valued
	 * {@link #scaledDotProductAttention(int, int, int, int, int, PackedCollection, PackedCollection,
	 * Receptor) overload}, which reads the keys and values as constants.
	 *
	 * <p>The {@code k} and {@code v} blocks become the second operands of the score and context
	 * products: the score product reads {@code k}'s output and the context product reads {@code v}'s,
	 * and the backward pass carries each product's gradient back into the block that produced the
	 * operand, exactly as a {@code branch} of {@link #SEQUENCE_ATTENTION_ASSET} does for self-attention.
	 * The blocks may be branches of an auxiliary input (the context of cross-attention), which lets the
	 * key and value projections of {@link #sequenceCrossAttention} train. Each block feeds one product;
	 * pass a separate block for the keys and for the values.</p>
	 *
	 * @param batchSize batch dimension
	 * @param querySeqLen sequence length for queries
	 * @param contextSeqLen sequence length for context (keys/values)
	 * @param heads number of attention heads
	 * @param dimHead dimension per head
	 * @param k block producing the keys, output shape {@code (batch, heads, contextSeqLen, dimHead)}
	 * @param v block producing the values, output shape {@code (batch, heads, contextSeqLen, dimHead)}
	 * @param attentionScores Optional receptor to receive the attention weight matrix; may be null
	 * @return Block computing the attention output
	 */
	default Block scaledDotProductAttention(int batchSize, int querySeqLen, int contextSeqLen, int heads, int dimHead,
											Block k, Block v,
											Receptor<PackedCollection> attentionScores) {
		return scaledDotProductAttention(batchSize, querySeqLen, contextSeqLen, heads, dimHead,
				k, v, attentionScores, 0.0, null, null);
	}

	/**
	 * Builds scaled dot-product attention whose keys and values are computed by {@link Block}s in the
	 * same graph, as the {@link #scaledDotProductAttention(int, int, int, int, int, Block, Block,
	 * Receptor) shorter overload} does, with a soft-cap, a key mask and an additive mask of the
	 * query-key logits. The backward pass reaches the blocks that computed the keys and values; the
	 * masks are constants to it.
	 *
	 * @param batchSize       batch dimension
	 * @param querySeqLen     sequence length for queries
	 * @param contextSeqLen   sequence length for context (keys/values)
	 * @param heads           number of attention heads
	 * @param dimHead         dimension per head
	 * @param k               block producing the keys, output shape
	 *                        {@code (batch, heads, contextSeqLen, dimHead)}
	 * @param v               block producing the values, output shape
	 *                        {@code (batch, heads, contextSeqLen, dimHead)}
	 * @param attentionScores optional receptor to receive the attention weight matrix; may be null
	 * @param logitSoftcap    the soft-cap applied to the scaled logits, or {@code 0} for none
	 * @param keyMask         per-key validity, shape {@code (batch, contextSeqLen)}, or {@code null}
	 * @param logitMask       values added to the logits, shape {@code (batch, heads, querySeqLen,
	 *                        contextSeqLen)} or trailing axes of it, or {@code null} for none
	 * @return Block computing the attention output
	 */
	default Block scaledDotProductAttention(int batchSize, int querySeqLen, int contextSeqLen, int heads, int dimHead,
											Block k, Block v,
											Receptor<PackedCollection> attentionScores,
											double logitSoftcap, Producer<PackedCollection> keyMask,
											Producer<PackedCollection> logitMask) {
		return scaledDotProductAttentionOver(batchSize, querySeqLen, contextSeqLen, heads, dimHead,
				k, v, attentionScores, logitSoftcap, keyMask, logitMask);
	}

	/**
	 * Builds scaled dot-product attention from {@link #SDPA_ASSET}, binding the keys and values to the
	 * asset's score and context products. The operand is a {@link Producer} (read as a constant, so no
	 * gradient flows to it) or a {@link Block} whose output is the product's second operand (so the
	 * backward pass reaches it); the asset's {@code scaled_dot_product} stage handles them uniformly,
	 * which is why a single builder serves both.
	 *
	 * <p>One of the asset's score layers computes the attention weights and its {@code sdpa_context}
	 * layer their weighted sum of values. A missing key mask is bound as an all-ones mask, which adds
	 * zero to every score. When a receptor is supplied the attention weights are tapped to it between
	 * the two halves.</p>
	 *
	 * @param batchSize batch dimension
	 * @param querySeqLen sequence length for queries
	 * @param contextSeqLen sequence length for context (keys/values)
	 * @param heads number of attention heads
	 * @param dimHead dimension per head
	 * @param k key operand, a {@code (batch, heads, contextSeqLen, dimHead)} tensor or a block producing one
	 * @param v value operand, a {@code (batch, heads, contextSeqLen, dimHead)} tensor or a block producing one
	 * @param attentionScores Optional receptor to receive the attention weight matrix; may be null
	 * @param logitSoftcap the soft-cap applied to the scaled logits, or {@code 0} for none
	 * @param keyMask per-key validity, a {@code (batch, contextSeqLen)} tensor or a block producing one,
	 *                or {@code null}
	 * @param logitMask values added to the logits, or {@code null} for none
	 * @param <T> the kind of operand that holds the keys and the values
	 * @param <M> the kind of operand that holds the key mask
	 * @return Block computing the attention output
	 */
	private <T, M> Block scaledDotProductAttentionOver(int batchSize, int querySeqLen, int contextSeqLen,
													   int heads, int dimHead, T k, T v,
													   Receptor<PackedCollection> attentionScores,
													   double logitSoftcap, M keyMask,
													   Producer<PackedCollection> logitMask) {
		TraversalPolicy inputShape = shape(batchSize, heads, querySeqLen, dimHead);
		Map<String, Object> scoresArgs = new HashMap<>();
		scoresArgs.put("k", k);
		scoresArgs.put("key_mask", keyMask != null ? keyMask : everyPositionValid(batchSize, contextSeqLen));
		scoresArgs.put("logit_mask", logitMask);
		scoresArgs.put("dim_head", dimHead);
		scoresArgs.put("softcap", logitSoftcap);
		String scoresLayer = "sdpa_scores" + (logitSoftcap > 0.0 ? "_softcapped" : "")
				+ (logitMask != null ? "_masked" : "");

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(SDPA_ASSET);
		SequentialBlock attention = new SequentialBlock(inputShape);
		attention.add(loader.buildLayer(program, scoresLayer, inputShape, scoresArgs));

		// Tap the attention weights to the receptor between the score and context halves.
		if (attentionScores != null) {
			attention.branch().andThen(attentionScores);
		}

		Map<String, Object> contextArgs = new HashMap<>();
		contextArgs.put("v", v);
		attention.add(loader.buildLayer(program, "sdpa_context",
				attention.getOutputShape(), contextArgs));

		return attention;
	}

	/**
	 * Builds banded attention over keys and values computed by the graph: position {@code i} of the
	 * sequence attends to the positions {@code i - before} to {@code i + after} that exist, and to no
	 * other. The result is that of full attention with a mask removing every other key, but no score
	 * of a removed key is stored: the memory used grows with {@code seqLen} times the window, where
	 * full attention, masked or not, needs {@code seqLen * seqLen} scores for each head.
	 *
	 * <p>The structure is the {@code sdpa_windowed} layer of {@link #SDPA_ASSET}. The queries are cut
	 * into blocks as long as the larger side of the window, and every block is attended as a batch
	 * entry over the run of keys that covers the windows of its queries, with {@code sdpa_scores_masked}
	 * and {@code sdpa_context}. Each query is then scored against at most three times the larger side
	 * of its window. When that is no fewer scores than the {@code seqLen * seqLen} of full attention,
	 * as it is for every window that reaches the whole sequence on either side, the window is built as
	 * full attention under {@link #bandedLogitMask}, or under no mask when it removes no key. A
	 * window of every earlier position and none later is therefore built exactly as
	 * {@link #scaledDotProductAttention(int, int, int, int, int, PackedCollection, PackedCollection,
	 * Receptor, double, Producer, boolean) causal attention} is.</p>
	 *
	 * <p>The producers are constants to the backward pass; keys and values that train are given to the
	 * {@link #windowedScaledDotProductAttention(int, int, int, int, int, int, Block, Block, Producer)
	 * block-valued overload}.</p>
	 *
	 * @param batchSize batch dimension
	 * @param seqLen    sequence length for queries, keys and values
	 * @param heads     number of attention heads
	 * @param dimHead   dimension per head
	 * @param before    number of positions before its own that a query attends to
	 * @param after     number of positions after its own that a query attends to
	 * @param k         computed keys, shape {@code (batch, heads, seqLen, dimHead)}
	 * @param v         computed values, shape {@code (batch, heads, seqLen, dimHead)}
	 * @param keyMask   per-key validity, shape {@code (batch, seqLen)}, or {@code null} for no masking;
	 *                  a query needs at least one valid key in its window, as every softmax does
	 * @return Block computing the attention output, shape {@code (batch, heads, seqLen, dimHead)}
	 * @throws IllegalArgumentException if either side of the window is negative
	 */
	default Block windowedScaledDotProductAttention(int batchSize, int seqLen, int heads, int dimHead,
													int before, int after,
													Producer<PackedCollection> k, Producer<PackedCollection> v,
													Producer<PackedCollection> keyMask) {
		return this.<Producer<PackedCollection>>windowedScaledDotProductAttentionOver(batchSize, seqLen,
				heads, dimHead, before, after, k, v, keyMask,
				(lead, trail) -> sequence -> attentionRuns(seqLen, lead, trail, sequence));
	}

	/**
	 * Builds banded attention whose keys and values are computed by {@link Block}s in the same graph,
	 * so a backward pass reaches whatever computed them. It is otherwise the
	 * {@link #windowedScaledDotProductAttention(int, int, int, int, int, int, Producer, Producer,
	 * Producer) producer-valued overload}.
	 *
	 * @param batchSize batch dimension
	 * @param seqLen    sequence length for queries, keys and values
	 * @param heads     number of attention heads
	 * @param dimHead   dimension per head
	 * @param before    number of positions before its own that a query attends to
	 * @param after     number of positions after its own that a query attends to
	 * @param k         block producing the keys, output shape {@code (batch, heads, seqLen, dimHead)}
	 * @param v         block producing the values, output shape {@code (batch, heads, seqLen, dimHead)}
	 * @param keyMask   per-key validity, shape {@code (batch, seqLen)}, or {@code null}
	 * @return Block computing the attention output, shape {@code (batch, heads, seqLen, dimHead)}
	 * @throws IllegalArgumentException if either side of the window is negative
	 */
	default Block windowedScaledDotProductAttention(int batchSize, int seqLen, int heads, int dimHead,
													int before, int after, Block k, Block v,
													Producer<PackedCollection> keyMask) {
		return this.<Block>windowedScaledDotProductAttentionOver(batchSize, seqLen, heads, dimHead,
				before, after, k, v, keyMask,
				(lead, trail) -> sequence -> attentionRuns(seqLen, lead, trail, sequence));
	}

	/**
	 * Builds banded attention over keys and values of either kind of operand, which both public
	 * overloads of {@link #windowedScaledDotProductAttention(int, int, int, int, int, int, Producer,
	 * Producer, Producer) windowedScaledDotProductAttention} are. Each side of the window is reduced to
	 * the longest reach the sequence allows. A window whose blocks would hold at least as many scores
	 * as full attention is full attention under its {@link #bandedLogitMask band}, or under no mask when
	 * it removes no key, built by {@code scaledDotProductAttentionOver}. Any other window is the
	 * {@code sdpa_windowed} layer of {@link #SDPA_ASSET} over the runs of keys and values that its
	 * blocks of queries read, with the per-key mask cut into the same runs and the band of each
	 * block's queries bound as its window mask.
	 *
	 * @param batchSize batch dimension
	 * @param seqLen    sequence length for queries, keys and values
	 * @param heads     number of attention heads
	 * @param dimHead   dimension per head
	 * @param before    number of positions before its own that a query attends to
	 * @param after     number of positions after its own that a query attends to
	 * @param k         the keys, shape {@code (batch, heads, seqLen, dimHead)}
	 * @param v         the values, shape {@code (batch, heads, seqLen, dimHead)}
	 * @param keyMask   per-key validity, shape {@code (batch, seqLen)}, or {@code null}
	 * @param runs      given the two reduced sides of the window, the operation that cuts keys or
	 *                  values into the runs that the blocks of queries read
	 * @param <T>       the kind of operand that holds the keys and the values
	 * @return Block computing the attention output
	 * @throws IllegalArgumentException if either side of the window is negative
	 */
	private <T> Block windowedScaledDotProductAttentionOver(int batchSize, int seqLen, int heads, int dimHead,
															int before, int after, T k, T v,
															Producer<PackedCollection> keyMask,
															BiFunction<Integer, Integer, UnaryOperator<T>> runs) {
		int lead = Math.min(before, seqLen - 1);
		int trail = Math.min(after, seqLen - 1);
		int blockLength = attentionBlockLength(lead, trail);
		int blocks = attentionBlockCount(seqLen, blockLength);
		int contextLength = lead + blockLength + trail;

		if ((long) blocks * blockLength * contextLength >= (long) seqLen * seqLen) {
			Producer<PackedCollection> band = Math.min(lead, trail) == seqLen - 1 ? null :
					bandedLogitMask(shape(batchSize, heads, seqLen, seqLen), -lead, trail);
			return scaledDotProductAttentionOver(batchSize, seqLen, seqLen, heads, dimHead,
					k, v, null, 0.0, keyMask, band);
		}

		UnaryOperator<T> cut = runs.apply(lead, trail);
		Map<String, Object> args = new HashMap<>();
		args.put("k", cut.apply(k));
		args.put("v", cut.apply(v));
		args.put("key_mask", sequenceWindows(blocks, contextLength, blockLength, lead,
				c(keyMask != null ? keyMask : everyPositionValid(batchSize, seqLen))
						.reshape(batchSize, 1, seqLen, 1))
				.reshape(batchSize * blocks, contextLength));
		// Query i of a block has the keys of its window at positions i to i + lead + trail of the run
		args.put("window_mask", bandedLogitMask(shape(1, blockLength, contextLength), 0, lead + trail)
				.reshape(blockLength, contextLength));
		args.put("batch", batchSize);
		args.put("heads", heads);
		args.put("seq_len", seqLen);
		args.put("dim_head", dimHead);
		args.put("blocks", blocks);
		args.put("block_len", blockLength);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SDPA_ASSET), "sdpa_windowed",
				shape(batchSize, heads, seqLen, dimHead), args);
	}

	/**
	 * The number of consecutive queries that banded attention scores together: the larger side of the
	 * window, and at least one.
	 *
	 * @param before number of positions before its own that a query attends to
	 * @param after  number of positions after its own that a query attends to
	 * @return the length of each block of queries
	 * @throws IllegalArgumentException if either side of the window is negative
	 */
	private static int attentionBlockLength(int before, int after) {
		if (before < 0 || after < 0) {
			throw new IllegalArgumentException("An attention window cannot reach " + before
					+ " positions before its own and " + after + " after it");
		}

		return Math.max(1, Math.max(before, after));
	}

	/**
	 * The number of blocks of queries that cover a sequence, the last of which may be partly filled.
	 *
	 * @param seqLen      the sequence length
	 * @param blockLength the length of each block
	 * @return the number of blocks
	 */
	private static int attentionBlockCount(int seqLen, int blockLength) {
		return (seqLen + blockLength - 1) / blockLength;
	}

	/**
	 * Cuts computed keys, or values, into the runs that the blocks of banded attention read: for each
	 * block of queries, the positions covered by the windows of all of its queries.
	 *
	 * @param seqLen   the sequence length
	 * @param before   number of positions before its own that a query attends to
	 * @param after    number of positions after its own that a query attends to
	 * @param sequence the keys or values, shape {@code (batch, heads, seqLen, dimHead)}
	 * @return a producer of the runs, one batch entry for each block
	 * @throws IllegalArgumentException if either side of the window is negative
	 */
	private CollectionProducer attentionRuns(int seqLen, int before, int after,
											 Producer<PackedCollection> sequence) {
		int blockLength = attentionBlockLength(before, after);
		return sequenceWindows(attentionBlockCount(seqLen, blockLength),
				before + blockLength + after, blockLength, before, sequence);
	}

	/**
	 * Continues the block that computes keys, or values, with the stage that cuts them into the runs
	 * that the blocks of banded attention read, as the producer-valued overload does.
	 *
	 * @param seqLen   the sequence length
	 * @param before   number of positions before its own that a query attends to
	 * @param after    number of positions after its own that a query attends to
	 * @param sequence block producing the keys or values, output shape
	 *                 {@code (batch, heads, seqLen, dimHead)}
	 * @return a block computing the runs from the input of {@code sequence}
	 * @throws IllegalArgumentException if either side of the window is negative
	 */
	private Block attentionRuns(int seqLen, int before, int after, Block sequence) {
		int blockLength = attentionBlockLength(before, after);
		SequentialBlock runs = new SequentialBlock(sequence.getInputShape());
		runs.add(sequence);
		runs.add(sequenceWindows(sequence.getOutputShape(), attentionBlockCount(seqLen, blockLength),
				before + blockLength + after, blockLength, before));
		return runs;
	}

	/**
	 * Takes windows of a sequence laid out one row per head and makes them batch entries:
	 * {@code (batch, heads, seqLen, dimHead)} becomes {@code (batch * windows, heads, size, dimHead)}.
	 *
	 * <p>Window {@code n} holds the {@code size} positions that begin at {@code n * stride - lead}.
	 * The sequence is padded so that every window lies inside it, and the windows are those
	 * {@link #enumerate(int, int, int, Producer)} takes. The last window must reach the end of the
	 * sequence, so that no position is left out.</p>
	 *
	 * @param windows  the number of windows
	 * @param size     the positions in each window
	 * @param stride   the positions between the starts of consecutive windows
	 * @param lead     the positions of the first window that precede the sequence
	 * @param sequence the sequence
	 * @return a producer of the windows, zero beyond either end of the sequence
	 * @throws IllegalArgumentException if the arguments describe no windows, or windows that end
	 *                                  before the sequence does
	 */
	default CollectionProducer sequenceWindows(int windows, int size, int stride, int lead,
											   Producer<PackedCollection> sequence) {
		TraversalPolicy shape = shape(sequence).extentShape();
		int span = (windows - 1) * stride + size;
		if (windows < 1 || size < 1 || stride < 1 || lead < 0 || span < lead + shape.length(2)) {
			throw new IllegalArgumentException(windows + " windows of " + size + " every " + stride
					+ " positions, led by " + lead + ", do not cover a sequence of " + shape.length(2));
		}

		CollectionProducer padded = pad(shape.replaceDimension(2, span), c(sequence).reshape(shape),
				0, 0, lead, 0);
		return padded.traverse(2).enumerate(2, size, stride)
				.permute(0, 2, 1, 3, 4)
				.reshape(shape.length(0) * windows, shape.length(1), size, shape.length(3));
	}

	/**
	 * Creates the layer that takes the windows of a sequence, as
	 * {@link #sequenceWindows(int, int, int, int, Producer)} does for a producer.
	 *
	 * @param inputShape the sequence shape, {@code (batch, heads, seqLen, dimHead)}
	 * @param windows    the number of windows
	 * @param size       the positions in each window
	 * @param stride     the positions between the starts of consecutive windows
	 * @param lead       the positions of the first window that precede the sequence
	 * @return the layer
	 */
	default Block sequenceWindows(TraversalPolicy inputShape, int windows, int size, int stride, int lead) {
		TraversalPolicy plain = inputShape.extentShape();
		return layer("sequenceWindows", plain,
				shape(plain.length(0) * windows, plain.length(1), size, plain.length(3)),
				input -> sequenceWindows(windows, size, stride, lead, c(input).reshape(plain)));
	}

	/**
	 * A validity mask that marks every position valid: ones of shape {@code (batch, length)}. Bound
	 * in place of a mask the caller did not give, it leaves the values and the logits a mask stage of
	 * an attention asset applies to unchanged, which is how a model whose attention masks only its
	 * keys (or nothing) binds the value mask the attention assets declare.
	 *
	 * @param batchSize the batch dimension
	 * @param length    the number of positions
	 * @return the all-ones mask
	 */
	default CollectionProducer everyPositionValid(int batchSize, int length) {
		return zeros(shape(batchSize, length)).add(1.0);
	}

	/**
	 * Builds the additive causal mask for attention logits of the given shape: zero where the key
	 * index {@code j} is at most the query index {@code i}, and {@link #MASKED_LOGIT_PENALTY
	 * -MASKED_LOGIT_PENALTY} where {@code j > i}, so a query receives no attention from later
	 * keys. It is the {@link #bandedLogitMask band} that ends at the query's own position, and the
	 * mask the PDSL {@code sequence_causal_mask()} stage adds to the scores of the causal attention
	 * layers of {@link #SDPA_ASSET}.
	 *
	 * @param scoresShape the logit shape, whose last two axes are the query and key positions
	 * @return a producer of the mask with shape {@code scoresShape}
	 */
	default CollectionProducer causalLogitMask(TraversalPolicy scoresShape) {
		return bandedLogitMask(scoresShape, 1 - scoresShape.length(scoresShape.getDimensions() - 2), 0);
	}

	/**
	 * Builds the additive mask that lets each query attend a band of keys: zero where the key index
	 * {@code j} lies from {@code i + first} to {@code i + last} for query index {@code i}, and
	 * {@link #MASKED_LOGIT_PENALTY -MASKED_LOGIT_PENALTY} elsewhere. The mask depends on both indices,
	 * which is why it cannot be expressed as a per-key mask; it is computed by comparing two index
	 * producers broadcast over the query and key axes, and is the same for every batch and head. A
	 * side of the band that no key lies beyond takes no comparison.
	 *
	 * @param scoresShape the logit shape, whose first axis is the batch and whose last two are the
	 *                    query and key positions
	 * @param first       the first key of the band, relative to the query
	 * @param last        the last key of the band, relative to the query
	 * @return a producer of the mask with shape {@code scoresShape}
	 */
	default CollectionProducer bandedLogitMask(TraversalPolicy scoresShape, int first, int last) {
		int queryAxis = scoresShape.getDimensions() - 2;
		int keyAxis = scoresShape.getDimensions() - 1;
		int batch = scoresShape.length(0);
		CollectionProducer queryIndex = broadcast(scoresShape, queryAxis,
				integers(0, scoresShape.length(queryAxis)).repeat(0, batch));
		CollectionProducer keyIndex = broadcast(scoresShape, keyAxis,
				integers(0, scoresShape.length(keyAxis)).repeat(0, batch));

		CollectionProducer mask = null;
		if (last < scoresShape.length(keyAxis) - 1) {
			mask = greaterThan(keyIndex, queryIndex.add(c((double) last)),
					c(-MASKED_LOGIT_PENALTY), c(0.0));
		}
		if (first > 1 - scoresShape.length(queryAxis)) {
			mask = greaterThan(queryIndex.add(c((double) first)), keyIndex,
					c(-MASKED_LOGIT_PENALTY), mask == null ? c(0.0) : mask);
		}

		return mask == null ? zeros(scoresShape) : mask;
	}
}
