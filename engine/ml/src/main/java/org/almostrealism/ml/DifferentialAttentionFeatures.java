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
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.model.Block;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Adds differential attention as a selectable {@link AttentionVariant} on top of the shared
 * {@link AttentionFeatures} attention/transformer stack.
 *
 * <p>Differential attention (from the <em>Differential Transformer</em> line of work) computes two
 * scaled-dot-product attention maps and subtracts the second, scaled by a learned per-head lambda,
 * from the first. A class gains the variant simply by implementing this interface instead of
 * {@link AttentionFeatures}: the {@link #selfAttention} override is invoked virtually from the shared
 * {@code transformerBlock} builder, so no block-assembly code is forked. The
 * {@link AttentionVariant#STANDARD} path is untouched and continues to flow through
 * {@link AttentionFeatures#sequenceAttention}.</p>
 *
 * <p>The projection used by the differential variant is a fused {@code to_qkv} of width
 * {@code dim * 5} whose five equal sections are, in order, {@code [Q1, K1, K2, V, Q2]}. The two
 * attention maps are {@code map1 = softmax(Q1·K1ᵀ/√d)} and {@code map2 = softmax(Q2·K2ᵀ/√d)} and the
 * differential output is {@code (map1 − λ·map2)·V}. Because matrix multiplication is linear this is
 * evaluated as {@code map1·V − λ·(map2·V)}: each map is scaled dot-product attention, and the
 * existing output projection is applied to their lambda-weighted difference. With {@code λ = 0} the
 * result is exactly the standard scaled-dot-product attention over {@code [Q1, K1, V]}. The structure
 * is defined by the layers of {@link #DIFFERENTIAL_ATTENTION_ASSET}; the methods here bind it.</p>
 *
 * <p>{@link AttentionVariant#PAIRED_DIFFERENTIAL} is the same computation with the sections laid out
 * as {@code [Q1, K1, V, Q2, K2]} and a lambda of one, and it makes the cross-attention differential as
 * well ({@link #differentialCrossAttention}): two query sections attend over two key sections of the
 * context and the second map's values are subtracted from the first's.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author  Michael Murray
 * @see AttentionVariant
 * @see AttentionFeatures#selfAttention
 */
public interface DifferentialAttentionFeatures extends AttentionFeatures {

	/**
	 * Classpath location of the asset describing differential self-attention: the
	 * {@code differential_attention} layers {@link #differentialSequenceAttention} builds, one for each
	 * query/key normalization, and the {@code attention_map} layers each of them runs twice. It imports
	 * {@link #SEQUENCE_ATTENTION_ASSET} for the per-head layout of the projected sections and the merge
	 * of the heads.
	 */
	String DIFFERENTIAL_ATTENTION_ASSET = "/pdsl/differential_attention.pdsl";

	/**
	 * Indices of the sections {@code Q1, K1, V, Q2, K2} within the fused projection of
	 * {@link AttentionVariant#DIFFERENTIAL}, whose sections are laid out {@code [Q1, K1, K2, V, Q2]}.
	 */
	int[] DIFFERENTIAL_SECTIONS = {0, 1, 3, 4, 2};

	/**
	 * Indices of the sections {@code Q1, K1, V, Q2, K2} within the fused projection of
	 * {@link AttentionVariant#PAIRED_DIFFERENTIAL}, laid out {@code [Q1, K1, V, Q2, K2]} as the
	 * reference's {@code to_qkv(x).chunk(5)} yields {@code q, k, v, q_diff, k_diff}.
	 */
	int[] PAIRED_DIFFERENTIAL_SECTIONS = {0, 1, 2, 3, 4};

	/**
	 * The operands of differential cross-attention, as indices of the sections {@code K1, K2, V} of its
	 * context projection: the two key sections and the value section once for each map,
	 * {@code [K1, K2, V, V]} (see {@link #crossAttentionOperands}).
	 */
	int[] DIFFERENTIAL_CROSS_OPERANDS = {0, 1, 2, 2};

	/**
	 * {@inheritDoc}
	 *
	 * <p>Routes both differential variants to {@link #differentialSequenceAttention(int, int, int, int,
	 * int[], PackedCollection, PackedCollection, PackedCollection, PackedCollection, PackedCollection,
	 * PackedCollection, PackedCollection, Producer, ProjectionFactory, NormalizationType, Producer)}:
	 * {@link AttentionVariant#DIFFERENTIAL} with its sections {@link #DIFFERENTIAL_SECTIONS} and the
	 * given lambda, {@link AttentionVariant#PAIRED_DIFFERENTIAL} with its sections
	 * {@link #PAIRED_DIFFERENTIAL_SECTIONS} and the lambda of one that defines it. Every other variant
	 * (including {@link AttentionVariant#STANDARD}) is deferred to the base implementation, so the
	 * default path remains unchanged.</p>
	 *
	 * <p>The differential variants do not support causal masking, so requesting one with
	 * {@code causal = true} is rejected rather than silently building non-causal attention.</p>
	 *
	 * @throws UnsupportedOperationException if {@code variant} is a differential variant and
	 *         {@code causal} is set
	 * @throws IllegalArgumentException if {@code variant} is {@link AttentionVariant#PAIRED_DIFFERENTIAL}
	 *         and a {@code diffLambda} is supplied, since that variant's lambda is one by definition
	 */
	@Override
	default Block selfAttention(int batchSize, int seqLen, int dim, int heads, AttentionVariant variant,
								PackedCollection toQkvWeight, PackedCollection toOutWeight,
								PackedCollection qNormWeight, PackedCollection qNormBias,
								PackedCollection kNormWeight, PackedCollection kNormBias, PackedCollection invFreq,
								Producer<PackedCollection> diffLambda, ProjectionFactory projectionFactory,
								NormalizationType qkNorm, Producer<PackedCollection> paddingMask,
								boolean causal) {
		if ((variant == AttentionVariant.DIFFERENTIAL || variant == AttentionVariant.PAIRED_DIFFERENTIAL)
				&& causal) {
			throw new UnsupportedOperationException(
					"Causal masking is not supported by differential attention");
		}

		if (variant == AttentionVariant.PAIRED_DIFFERENTIAL) {
			if (diffLambda != null) {
				throw new IllegalArgumentException(variant + " subtracts its second map with a lambda of one; "
						+ "build differentialSequenceAttention with PAIRED_DIFFERENTIAL_SECTIONS for another lambda");
			}

			return differentialSequenceAttention(batchSize, seqLen, dim, heads, PAIRED_DIFFERENTIAL_SECTIONS,
					toQkvWeight, toOutWeight,
					qNormWeight, qNormBias, kNormWeight, kNormBias,
					invFreq, unitLambda(batchSize, heads), projectionFactory, qkNorm, paddingMask);
		}

		if (variant == AttentionVariant.DIFFERENTIAL) {
			return differentialSequenceAttention(batchSize, seqLen, dim, heads, DIFFERENTIAL_SECTIONS,
					toQkvWeight, toOutWeight,
					qNormWeight, qNormBias, kNormWeight, kNormBias,
					invFreq, diffLambda, projectionFactory, qkNorm, paddingMask);
		}

		return AttentionFeatures.super.selfAttention(batchSize, seqLen, dim, heads, variant,
				toQkvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, diffLambda, projectionFactory, qkNorm, paddingMask, causal);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Routes {@link AttentionVariant#PAIRED_DIFFERENTIAL} to {@link #differentialCrossAttention}
	 * with a lambda of one, and every other variant to the base implementation.</p>
	 *
	 * @throws UnsupportedOperationException if {@code variant} is
	 *         {@link AttentionVariant#PAIRED_DIFFERENTIAL} and {@code attentionScores} is supplied, since
	 *         its two attention maps have no single score tensor to capture
	 */
	@Override
	default Block crossAttention(AttentionVariant variant, int batchSize, int querySeqLen, int contextSeqLen,
								 int dim, int heads,
								 PackedCollection toQWeight, PackedCollection toKvWeight,
								 PackedCollection toOutWeight,
								 PackedCollection qNormWeight, PackedCollection qNormBias,
								 PackedCollection kNormWeight, PackedCollection kNormBias,
								 Block contextInput, Receptor<PackedCollection> attentionScores,
								 ProjectionFactory projectionFactory, NormalizationType normType) {
		if (variant == AttentionVariant.PAIRED_DIFFERENTIAL) {
			if (attentionScores != null) {
				throw new UnsupportedOperationException(
						"Differential cross-attention has two attention maps and captures neither");
			}

			return differentialCrossAttention(batchSize, querySeqLen, contextSeqLen, dim, heads,
					toQWeight, toKvWeight, toOutWeight, qNormWeight, qNormBias, kNormWeight, kNormBias,
					contextInput, unitLambda(batchSize, heads), projectionFactory, normType);
		}

		return AttentionFeatures.super.crossAttention(variant, batchSize, querySeqLen, contextSeqLen, dim, heads,
				toQWeight, toKvWeight, toOutWeight, qNormWeight, qNormBias, kNormWeight, kNormBias,
				contextInput, attentionScores, projectionFactory, normType);
	}

	/**
	 * Builds differential cross-attention: the sequence attends over an external context through two
	 * maps, {@code out = W_o · merge_heads(softmax(Q1 K1ᵀ/√d) V − λ ⊙ softmax(Q2 K2ᵀ/√d) V)}, with the
	 * query projection laid out {@code [Q1, Q2]} and the context projection {@code [K1, K2, V]}, as the
	 * reference's {@code to_q(x).chunk(2)} and {@code to_kv(context).chunk(3)} yield them. Neither the
	 * queries nor the keys are rotated; both query sections share the query normalization and both key
	 * sections the key normalization.
	 *
	 * <p>The context is projected by {@link #crossAttentionOperands}, the context stage standard
	 * cross-attention uses as well, with the operand layout {@link #DIFFERENTIAL_CROSS_OPERANDS}: its
	 * key sections (normalized, one row per head) and its value section are graph operands of the two
	 * maps' products, so a backward pass reaches the context projection. Each operand feeds one product,
	 * so the value section is laid out twice ({@code [K1, K2, V, V]}) rather than read by both maps. The
	 * structure is the
	 * {@code differential_cross_attention} layer of {@link #DIFFERENTIAL_ATTENTION_ASSET} for the
	 * normalization family.</p>
	 *
	 * @param batchSize         batch dimension
	 * @param querySeqLen       query sequence length
	 * @param contextSeqLen     context sequence length
	 * @param dim               model dimension
	 * @param heads             number of attention heads
	 * @param toQWeight         fused {@code dim*2} query projection weights ({@code [Q1, Q2]})
	 * @param toKvWeight        fused {@code dim*3} context projection weights ({@code [K1, K2, V]})
	 * @param toOutWeight       output projection weights
	 * @param qNormWeight       query normalization weights
	 * @param qNormBias         query normalization biases ({@code null} for none)
	 * @param kNormWeight       key normalization weights
	 * @param kNormBias         key normalization biases ({@code null} for none)
	 * @param contextInput      context block to attend over, output {@code [batch, contextSeqLen, dim]}
	 * @param lambda            per-head lambda, {@code heads} values
	 * @param projectionFactory factory for creating projection layers
	 * @param normType          family of the query/key normalization ({@link NormalizationType#RMS} or
	 *                          {@link NormalizationType#LAYER})
	 * @return the differential cross-attention block, {@code [batch, querySeqLen, dim]} to the same
	 * @throws IllegalArgumentException if a normalization weight is missing or the lambda does not hold
	 *                                  one value per head
	 * @throws UnsupportedOperationException if {@code batchSize} is not 1
	 */
	default Block differentialCrossAttention(int batchSize, int querySeqLen, int contextSeqLen,
											 int dim, int heads,
											 PackedCollection toQWeight, PackedCollection toKvWeight,
											 PackedCollection toOutWeight,
											 PackedCollection qNormWeight, PackedCollection qNormBias,
											 PackedCollection kNormWeight, PackedCollection kNormBias,
											 Block contextInput, Producer<PackedCollection> lambda,
											 ProjectionFactory projectionFactory, NormalizationType normType) {
		if (qNormWeight == null || kNormWeight == null) {
			throw new IllegalArgumentException("Differential cross-attention requires query and key norms");
		}
		if (shape(lambda).getTotalSize() != heads) {
			throw new IllegalArgumentException("Differential cross-attention requires one lambda per head ("
					+ heads + "), got " + shape(lambda));
		}
		if (batchSize != 1) {
			throw new UnsupportedOperationException("Batches of more than 1 are not currently supported");
		}

		int dimHead = dim / heads;
		TraversalPolicy queryShape = shape(batchSize, querySeqLen, dim);
		List<Block> operands = crossAttentionOperands(batchSize, contextSeqLen, dim, heads, toKvWeight,
				DIFFERENTIAL_CROSS_OPERANDS, 2, kNormWeight, kNormBias, contextInput, projectionFactory, normType);

		Map<String, Object> args = new HashMap<>();
		args.put("batch", batchSize);
		args.put("query_len", querySeqLen);
		args.put("heads", heads);
		args.put("head_dim", dimHead);
		args.put("q_projection", projectionFactory.create(queryShape, toQWeight,
				AdapterConfig.TargetLayer.CROSS_ATTENTION_Q));
		args.put("out_projection", projectionFactory.create(queryShape, toOutWeight,
				AdapterConfig.TargetLayer.CROSS_ATTENTION_OUT));
		args.put("q_norm_weight", qNormWeight);
		args.put("q_norm_bias", qNormBias);
		args.put("k1", operands.get(0));
		args.put("k2", operands.get(1));
		args.put("v1", operands.get(2));
		args.put("v2", operands.get(3));
		args.put("key_mask", everyPositionValid(batchSize, contextSeqLen));
		args.put("lambda", lambda);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(DIFFERENTIAL_ATTENTION_ASSET),
				"differential_cross_attention" + queryKeyNormalization(qNormWeight, normType),
				queryShape, args);
	}

	/**
	 * A lambda of one for every head, {@code [batch, heads]}: the fixed weight with which
	 * {@link AttentionVariant#PAIRED_DIFFERENTIAL} subtracts its second attention map.
	 *
	 * @param batchSize the batch dimension
	 * @param heads     the number of heads
	 * @return the constant all-ones lambda
	 */
	default Producer<PackedCollection> unitLambda(int batchSize, int heads) {
		return constant(shape(batchSize, heads), 1.0);
	}

	/**
	 * Builds a differential self-attention block using the default dense projection factory.
	 *
	 * @param batchSize   batch dimension
	 * @param seqLen      sequence length
	 * @param dim         model dimension
	 * @param heads       number of attention heads
	 * @param toQkvWeight fused {@code dim*5} projection weights ({@code [Q1, K1, K2, V, Q2]})
	 * @param toOutWeight output projection weights
	 * @param qNormWeight query normalization weights
	 * @param qNormBias   query normalization biases
	 * @param kNormWeight key normalization weights
	 * @param kNormBias   key normalization biases
	 * @param invFreq     RoPE inverse frequencies
	 * @param diffLambda  learned per-head lambda (shape {@code [heads]})
	 * @return the differential self-attention block
	 */
	default Block differentialSequenceAttention(int batchSize, int seqLen, int dim, int heads,
												PackedCollection toQkvWeight, PackedCollection toOutWeight,
												PackedCollection qNormWeight, PackedCollection qNormBias,
												PackedCollection kNormWeight, PackedCollection kNormBias,
												PackedCollection invFreq,
												Producer<PackedCollection> diffLambda) {
		return differentialSequenceAttention(batchSize, seqLen, dim, heads,
				toQkvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, diffLambda, ProjectionFactory.dense());
	}

	/**
	 * Builds a differential self-attention block with LayerNorm query/key normalization (when its
	 * weights are given) and no padding mask.
	 *
	 * <p>The block maps {@code [batch, seqLen, dim]} to {@code [batch, seqLen, dim]}. The fused
	 * projection produces five equal sections {@code [Q1, K1, K2, V, Q2]}; the second attention map
	 * ({@code Q2} over {@code K2}) is split off as a branch and weighted by {@code -λ}, and the main
	 * path forms the first map ({@code Q1} over {@code K1}) and adds the weighted second map to it.
	 * RoPE and QK-normalization are applied to the queries and keys exactly as in
	 * {@link AttentionFeatures#sequenceAttention}.</p>
	 *
	 * @param batchSize         batch dimension
	 * @param seqLen            sequence length
	 * @param dim               model dimension
	 * @param heads             number of attention heads
	 * @param toQkvWeight       fused {@code dim*5} projection weights ({@code [Q1, K1, K2, V, Q2]})
	 * @param toOutWeight       output projection weights
	 * @param qNormWeight       query normalization weights
	 * @param qNormBias         query normalization biases
	 * @param kNormWeight       key normalization weights
	 * @param kNormBias         key normalization biases
	 * @param invFreq           RoPE inverse frequencies
	 * @param diffLambda        learned per-head lambda (shape {@code [heads]})
	 * @param projectionFactory factory for creating projection layers
	 * @return the differential self-attention block
	 */
	default Block differentialSequenceAttention(int batchSize, int seqLen, int dim, int heads,
												PackedCollection toQkvWeight, PackedCollection toOutWeight,
												PackedCollection qNormWeight, PackedCollection qNormBias,
												PackedCollection kNormWeight, PackedCollection kNormBias,
												PackedCollection invFreq,
												Producer<PackedCollection> diffLambda,
												ProjectionFactory projectionFactory) {
		return differentialSequenceAttention(batchSize, seqLen, dim, heads,
				toQkvWeight, toOutWeight,
				qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, diffLambda, projectionFactory, NormalizationType.LAYER, null);
	}

	/**
	 * Builds a differential self-attention block with a selectable query/key normalization family
	 * and an optional padding mask; this is the fully specified overload the others route to.
	 * The mask zeroes the shared value vectors at padded positions, and the query/key normalization
	 * is skipped when neither of its weights is supplied, exactly as
	 * {@link AttentionFeatures#sequenceAttention} does for standard attention.
	 *
	 * <p>The structure is not assembled here: it is the {@code differential_attention} layer of
	 * {@link #DIFFERENTIAL_ATTENTION_ASSET} for the requested query/key normalization. This method
	 * binds the arguments every self-attention layer takes (see {@link #sequenceAttentionArguments},
	 * which builds the two projections with {@code projectionFactory}) and the lambda, and builds that
	 * layer. Every section of the fused projection reaches the output through the graph — the keys and
	 * values of each map and the second map itself are branches that the products and the sum read as
	 * operands — so a backward pass delivers gradients to all five sections.</p>
	 *
	 * <p>The lambda given here is applied as a fixed factor: whatever {@code diffLambda} is built from
	 * receives no gradient. To train a learned lambda, pass the four vectors it is built from to the
	 * overload that takes {@code lambdaQ1}, {@code lambdaK1}, {@code lambdaQ2}, {@code lambdaK2} and
	 * {@code lambdaInit}.</p>
	 *
	 * @param batchSize         batch dimension
	 * @param seqLen            sequence length
	 * @param dim               model dimension
	 * @param heads             number of attention heads
	 * @param toQkvWeight       fused {@code dim*5} projection weights ({@code [Q1, K1, K2, V, Q2]})
	 * @param toOutWeight       output projection weights
	 * @param qNormWeight       query normalization weights ({@code null} for no query/key normalization)
	 * @param qNormBias         query normalization biases ({@code null} for none)
	 * @param kNormWeight       key normalization weights ({@code null} exactly when {@code qNormWeight} is)
	 * @param kNormBias         key normalization biases ({@code null} for none)
	 * @param invFreq           RoPE inverse frequencies
	 * @param diffLambda        per-head lambda, applied as a fixed factor (shape {@code [heads]})
	 * @param projectionFactory factory for creating projection layers
	 * @param qkNorm            family of the query/key normalization
	 * @param paddingMask       per-position validity, shape {@code (batch, seqLen)}, or
	 *                          {@code null} for no masking
	 * @return the differential self-attention block
	 * @throws IllegalArgumentException if {@code diffLambda} is {@code null} or does not hold one value
	 *                                  per head, or only one of {@code qNormWeight} and
	 *                                  {@code kNormWeight} is supplied
	 * @throws UnsupportedOperationException if {@code batchSize} is not 1
	 */
	default Block differentialSequenceAttention(int batchSize, int seqLen, int dim, int heads,
												PackedCollection toQkvWeight, PackedCollection toOutWeight,
												PackedCollection qNormWeight, PackedCollection qNormBias,
												PackedCollection kNormWeight, PackedCollection kNormBias,
												PackedCollection invFreq,
												Producer<PackedCollection> diffLambda,
												ProjectionFactory projectionFactory,
												NormalizationType qkNorm,
												Producer<PackedCollection> paddingMask) {
		return differentialSequenceAttention(batchSize, seqLen, dim, heads, DIFFERENTIAL_SECTIONS,
				toQkvWeight, toOutWeight, qNormWeight, qNormBias, kNormWeight, kNormBias, invFreq, diffLambda,
				projectionFactory, qkNorm, paddingMask);
	}

	/**
	 * Builds a differential self-attention block over a fused projection whose five sections are laid
	 * out in any order: {@code sections} gives the indices of {@code Q1, K1, V, Q2, K2} among them, as
	 * {@link #DIFFERENTIAL_SECTIONS} does for {@link AttentionVariant#DIFFERENTIAL} and
	 * {@link #PAIRED_DIFFERENTIAL_SECTIONS} for {@link AttentionVariant#PAIRED_DIFFERENTIAL}. A layout is a
	 * property of the checkpoint, so it is bound rather than applied by permuting the checkpoint's rows.
	 * Otherwise this is the overload without {@code sections}: the lambda is a fixed factor.
	 *
	 * @param batchSize         batch dimension
	 * @param seqLen            sequence length
	 * @param dim               model dimension
	 * @param heads             number of attention heads
	 * @param sections          indices of {@code Q1, K1, V, Q2, K2} among the five projected sections
	 * @param toQkvWeight       fused {@code dim*5} projection weights, laid out as {@code sections} says
	 * @param toOutWeight       output projection weights
	 * @param qNormWeight       query normalization weights ({@code null} for no query/key normalization)
	 * @param qNormBias         query normalization biases ({@code null} for none)
	 * @param kNormWeight       key normalization weights ({@code null} exactly when {@code qNormWeight} is)
	 * @param kNormBias         key normalization biases ({@code null} for none)
	 * @param invFreq           RoPE inverse frequencies
	 * @param diffLambda        per-head lambda, applied as a fixed factor (shape {@code [heads]})
	 * @param projectionFactory factory for creating projection layers
	 * @param qkNorm            family of the query/key normalization
	 * @param paddingMask       per-position validity, or {@code null} for no masking
	 * @return the differential self-attention block
	 * @throws IllegalArgumentException if {@code diffLambda} is {@code null} or does not hold one value
	 *                                  per head, or only one of {@code qNormWeight} and
	 *                                  {@code kNormWeight} is supplied
	 * @throws UnsupportedOperationException if {@code batchSize} is not 1
	 */
	default Block differentialSequenceAttention(int batchSize, int seqLen, int dim, int heads, int[] sections,
												PackedCollection toQkvWeight, PackedCollection toOutWeight,
												PackedCollection qNormWeight, PackedCollection qNormBias,
												PackedCollection kNormWeight, PackedCollection kNormBias,
												PackedCollection invFreq,
												Producer<PackedCollection> diffLambda,
												ProjectionFactory projectionFactory,
												NormalizationType qkNorm,
												Producer<PackedCollection> paddingMask) {
		return differentialSequenceAttention(batchSize, seqLen, dim, heads, sections,
				toQkvWeight, toOutWeight, qNormWeight, qNormBias, kNormWeight, kNormBias, invFreq, diffLambda,
				null, null, null, null, projectionFactory, qkNorm, paddingMask);
	}

	/**
	 * Builds a differential self-attention block whose per-head lambda is a learned
	 * re-parameterization and <em>trains</em>: the four vectors it is built from receive the gradient
	 * a backward pass implies, so a model fine-tuning a differential-attention block learns how much
	 * of each head's second map to subtract.
	 *
	 * <p>The lambda is {@link #differentialLambda(PackedCollection, PackedCollection, PackedCollection,
	 * PackedCollection, double) differentialLambda}{@code (λ_q1, λ_k1, λ_q2, λ_k2, λ_init)}; the four
	 * vectors are registered as the weights of the lambda-scaling stage, which is what carries the
	 * gradient back to them. The forward pass is identical to passing the same lambda as a fixed
	 * producer to the {@link #differentialSequenceAttention(int, int, int, int, PackedCollection,
	 * PackedCollection, PackedCollection, PackedCollection, PackedCollection, PackedCollection,
	 * PackedCollection, Producer, ProjectionFactory, NormalizationType, Producer) producer overload};
	 * only the backward pass differs, delivering a gradient to {@code λ_q1}, {@code λ_k1}, {@code λ_q2}
	 * and {@code λ_k2} instead of treating them as constants. With a lambda of zero the block still
	 * reduces to standard scaled-dot-product attention over {@code [Q1, K1, V]}.</p>
	 *
	 * @param batchSize         batch dimension
	 * @param seqLen            sequence length
	 * @param dim               model dimension
	 * @param heads             number of attention heads
	 * @param toQkvWeight       fused {@code dim*5} projection weights ({@code [Q1, K1, K2, V, Q2]})
	 * @param toOutWeight       output projection weights
	 * @param qNormWeight       query normalization weights ({@code null} for no query/key normalization)
	 * @param qNormBias         query normalization biases ({@code null} for none)
	 * @param kNormWeight       key normalization weights ({@code null} exactly when {@code qNormWeight} is)
	 * @param kNormBias         key normalization biases ({@code null} for none)
	 * @param invFreq           RoPE inverse frequencies
	 * @param lambdaQ1          first query lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaK1          first key lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaQ2          second query lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaK2          second key lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaInit        the depth-dependent initialization constant
	 * @param projectionFactory factory for creating projection layers
	 * @param qkNorm            family of the query/key normalization
	 * @param paddingMask       per-position validity, shape {@code (batch, seqLen)}, or
	 *                          {@code null} for no masking
	 * @return the differential self-attention block
	 * @throws IllegalArgumentException if the lambda vectors do not hold one lambda per head, or only
	 *                                  one of {@code qNormWeight} and {@code kNormWeight} is supplied
	 * @throws UnsupportedOperationException if {@code batchSize} is not 1
	 */
	default Block differentialSequenceAttention(int batchSize, int seqLen, int dim, int heads,
												PackedCollection toQkvWeight, PackedCollection toOutWeight,
												PackedCollection qNormWeight, PackedCollection qNormBias,
												PackedCollection kNormWeight, PackedCollection kNormBias,
												PackedCollection invFreq,
												PackedCollection lambdaQ1, PackedCollection lambdaK1,
												PackedCollection lambdaQ2, PackedCollection lambdaK2,
												double lambdaInit,
												ProjectionFactory projectionFactory,
												NormalizationType qkNorm,
												Producer<PackedCollection> paddingMask) {
		Producer<PackedCollection> diffLambda =
				differentialLambda(lambdaQ1, lambdaK1, lambdaQ2, lambdaK2, lambdaInit);
		return differentialSequenceAttention(batchSize, seqLen, dim, heads, DIFFERENTIAL_SECTIONS,
				toQkvWeight, toOutWeight, qNormWeight, qNormBias, kNormWeight, kNormBias, invFreq, diffLambda,
				lambdaQ1, lambdaK1, lambdaQ2, lambdaK2, projectionFactory, qkNorm, paddingMask);
	}

	/**
	 * The single build path both lambda forms route to: it binds every self-attention argument, the
	 * forward lambda producer, and the four vectors the lambda is built from (any of which may be
	 * {@code null}), and builds the {@code differential_attention} layer for the requested query/key
	 * normalization with the given section layout. When the vectors are supplied they are bound as the
	 * weights of the lambda-scaling stage, so the stage differentiates the lambda with respect to them;
	 * when they are {@code null} the stage scales by the lambda without registering a weight, which is
	 * how a caller applies a fixed, untrained lambda. The forward pass is the same either way.
	 *
	 * @param batchSize         batch dimension
	 * @param seqLen            sequence length
	 * @param dim               model dimension
	 * @param heads             number of attention heads
	 * @param sections          indices of {@code Q1, K1, V, Q2, K2} among the five projected sections
	 * @param toQkvWeight       fused {@code dim*5} projection weights, laid out as {@code sections} says
	 * @param toOutWeight       output projection weights
	 * @param qNormWeight       query normalization weights ({@code null} for no query/key normalization)
	 * @param qNormBias         query normalization biases ({@code null} for none)
	 * @param kNormWeight       key normalization weights ({@code null} exactly when {@code qNormWeight} is)
	 * @param kNormBias         key normalization biases ({@code null} for none)
	 * @param invFreq           RoPE inverse frequencies
	 * @param diffLambda        the per-head lambda forward producer (shape {@code [heads]})
	 * @param lambdaQ1          first query lambda vectors to register as weights, or {@code null}
	 * @param lambdaK1          first key lambda vectors to register as weights, or {@code null}
	 * @param lambdaQ2          second query lambda vectors to register as weights, or {@code null}
	 * @param lambdaK2          second key lambda vectors to register as weights, or {@code null}
	 * @param projectionFactory factory for creating projection layers
	 * @param qkNorm            family of the query/key normalization
	 * @param paddingMask       per-position validity, or {@code null} for no masking
	 * @return the differential self-attention block
	 * @throws IllegalArgumentException if {@code diffLambda} is {@code null} or does not hold one value
	 *                                  per head, or only one of {@code qNormWeight} and
	 *                                  {@code kNormWeight} is supplied
	 * @throws UnsupportedOperationException if {@code batchSize} is not 1
	 */
	private Block differentialSequenceAttention(int batchSize, int seqLen, int dim, int heads, int[] sections,
												PackedCollection toQkvWeight, PackedCollection toOutWeight,
												PackedCollection qNormWeight, PackedCollection qNormBias,
												PackedCollection kNormWeight, PackedCollection kNormBias,
												PackedCollection invFreq,
												Producer<PackedCollection> diffLambda,
												PackedCollection lambdaQ1, PackedCollection lambdaK1,
												PackedCollection lambdaQ2, PackedCollection lambdaK2,
												ProjectionFactory projectionFactory,
												NormalizationType qkNorm,
												Producer<PackedCollection> paddingMask) {
		if (diffLambda == null) {
			throw new IllegalArgumentException("Differential attention requires a lambda producer");
		}
		if (shape(diffLambda).getTotalSize() != heads) {
			throw new IllegalArgumentException("Differential attention requires one lambda per head ("
					+ heads + "), got " + shape(diffLambda));
		}

		Map<String, Object> args = sequenceAttentionArguments(batchSize, seqLen, dim, heads,
				toQkvWeight, toOutWeight, qNormWeight, qNormBias, kNormWeight, kNormBias,
				invFreq, projectionFactory, paddingMask, null);
		args.put("q1", sections[0]);
		args.put("k1", sections[1]);
		args.put("value", sections[2]);
		args.put("q2", sections[3]);
		args.put("k2", sections[4]);
		args.put("lambda", diffLambda);
		args.put("lambda_q1", lambdaQ1);
		args.put("lambda_k1", lambdaK1);
		args.put("lambda_q2", lambdaQ2);
		args.put("lambda_k2", lambdaK2);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(DIFFERENTIAL_ATTENTION_ASSET),
				"differential_attention" + queryKeyNormalization(qNormWeight, qkNorm),
				shape(batchSize, seqLen, dim), args);
	}

	/**
	 * Computes the differential attention lambda from its learned re-parameterization.
	 *
	 * <p>Following the <em>Differential Transformer</em> formulation, the per-head lambda is
	 * {@code λ = exp(λ_q1 · λ_k1) − exp(λ_q2 · λ_k2) + λ_init}, where each dot product is taken over
	 * the trailing dimension of the corresponding learned vector. The result is suitable for use as
	 * the {@code diffLambda} argument of {@link #differentialSequenceAttention}.</p>
	 *
	 * @param lambdaQ1   first query lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaK1   first key lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaQ2   second query lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaK2   second key lambda vectors, shape {@code [heads, lambdaDim]}
	 * @param lambdaInit the depth-dependent initialization constant
	 * @return a producer of the per-head lambda, shape {@code [heads]}
	 */
	default Producer<PackedCollection> differentialLambda(
			PackedCollection lambdaQ1, PackedCollection lambdaK1,
			PackedCollection lambdaQ2, PackedCollection lambdaK2,
			double lambdaInit) {
		int heads = lambdaQ1.getShape().length(0);
		int lambdaDim = lambdaQ1.getShape().getTotalSize() / heads;

		CollectionProducer dot1 =
				multiply(traverseEach(cp(lambdaQ1)), traverseEach(cp(lambdaK1)))
						.reshape(heads, lambdaDim).traverse(1).sum();
		CollectionProducer dot2 =
				multiply(traverseEach(cp(lambdaQ2)), traverseEach(cp(lambdaK2)))
						.reshape(heads, lambdaDim).traverse(1).sum();

		return exp(dot1).subtract(exp(dot2)).add(c(lambdaInit)).reshape(shape(heads));
	}
}
