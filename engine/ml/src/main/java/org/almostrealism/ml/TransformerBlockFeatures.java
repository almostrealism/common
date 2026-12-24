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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.graph.Receptor;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.model.Block;
import org.almostrealism.model.WeightGroup;

import java.util.HashMap;
import java.util.Map;

/**
 * Assembles complete pre-norm transformer blocks (self-attention, optional cross-attention and a
 * gated feed-forward, each in a residual branch) from the attention and feed-forward primitives of
 * {@link AttentionFeatures}.
 *
 * <p>Every overload delegates to the fully specified
 * {@link #transformerBlock} that accepts an attention variant, adaLN modulation, a per-position
 * additive conditioning, the normalization type, a padding mask and causal self-attention, so all
 * callers share one block assembly.</p>
 */
public interface TransformerBlockFeatures extends AttentionFeatures {

	/**
	 * Classpath location of the asset describing the pre-norm residual self-attention sub-layer. Its
	 * {@link #SELF_ATTENTION_SUBLAYER_LAYER} layers are the single definition of the sub-layer that
	 * {@link #selfAttentionResidualSublayer} builds: the pre-normalization, the optional adaptive
	 * layer-normalization (adaLN-Zero) modulation, the self-attention, the optional adaLN gate, and
	 * the residual connection around them.
	 */
	String SELF_ATTENTION_SUBLAYER_ASSET = "/pdsl/self_attention_sublayer.pdsl";

	/**
	 * Name stem of the four {@link #SELF_ATTENTION_SUBLAYER_ASSET} layers describing the residual
	 * self-attention sub-layer: the normalization family ({@code _layernorm} or {@code _rmsnorm}) and,
	 * in the {@code _modulated} layers, the adaLN modulation of the normalized activation and the gate
	 * on the attention output. {@link #selfAttentionResidualSublayer} builds the layer of the
	 * normalization family and conditioning it is asked for.
	 */
	String SELF_ATTENTION_SUBLAYER_LAYER = "self_attention_sublayer";

	/**
	 * Classpath location of the asset describing the pre-norm residual feed-forward sub-layer. Its
	 * {@link #FEED_FORWARD_SUBLAYER_LAYER} layers are the single definition of the sub-layer that
	 * {@link #feedForwardResidualSublayer} builds: the pre-normalization, the optional adaptive
	 * layer-normalization (adaLN-Zero) modulation, the gated-linear feed-forward body, the optional
	 * adaLN gate, and the residual connection around them. It is the feed-forward sibling of
	 * {@link #SELF_ATTENTION_SUBLAYER_ASSET}.
	 */
	String FEED_FORWARD_SUBLAYER_ASSET = "/pdsl/feed_forward_sublayer.pdsl";

	/**
	 * Name stem of the four {@link #FEED_FORWARD_SUBLAYER_ASSET} layers describing the residual
	 * feed-forward sub-layer: the normalization family ({@code _layernorm} or {@code _rmsnorm}) and, in
	 * the {@code _modulated} layers, the adaLN modulation of the normalized activation and the gate on
	 * the feed-forward output. {@link #feedForwardResidualSublayer} builds the layer of the
	 * normalization family and conditioning it is asked for.
	 */
	String FEED_FORWARD_SUBLAYER_LAYER = "feed_forward_sublayer";

	/**
	 * Classpath location of the asset describing decoder layers that process a whole sequence in one
	 * pass under a causal mask, the full-sequence counterparts of the one-token layers of
	 * {@link #TRANSFORMER_ASSET}. Its {@code sequence_transformer_qk_norm_mixture} layer is what
	 * {@link #sequenceMixtureDecoderLayer} builds.
	 */
	String SEQUENCE_TRANSFORMER_ASSET = "/pdsl/sequence_transformer.pdsl";

	/**
	 * Classpath location of the asset describing the pre-norm residual cross-attention sub-layer. Its
	 * {@link #CROSS_ATTENTION_SUBLAYER_LAYER} layers are the single definition of the sub-layer that
	 * {@link #crossAttentionResidualSublayer} builds: the pre-normalization, the cross-attention over
	 * the encoder context, and the residual connection around them. It is the cross-attention sibling
	 * of {@link #SELF_ATTENTION_SUBLAYER_ASSET} and {@link #FEED_FORWARD_SUBLAYER_ASSET}, but carries
	 * no {@code _modulated} layers because a transformer block never adaLN-modulates its
	 * cross-attention.
	 */
	String CROSS_ATTENTION_SUBLAYER_ASSET = "/pdsl/cross_attention_sublayer.pdsl";

	/**
	 * Name stem of the two {@link #CROSS_ATTENTION_SUBLAYER_ASSET} layers describing the residual
	 * cross-attention sub-layer, distinguished only by normalization family ({@code _layernorm} or
	 * {@code _rmsnorm}). {@link #crossAttentionResidualSublayer} builds the layer of the normalization
	 * family it is asked for.
	 */
	String CROSS_ATTENTION_SUBLAYER_LAYER = "cross_attention_sublayer";

	/**
	 * Classpath location of the asset describing the block-level composition of a pre-norm transformer
	 * block: the self-attention sub-layer, an optional cross-attention sub-layer, an optional
	 * per-position local conditioning add, and the feed-forward sub-layer, in sequence. Its layers are
	 * the single definition of how {@link #transformerBlockStack} sequences the residual sub-layers the
	 * {@link #transformerBlock} assembler has built; it replaces the {@code SequentialBlock} that
	 * {@code transformerBlock} used to stack them with.
	 */
	String TRANSFORMER_BLOCK_ASSET = "/pdsl/transformer_block.pdsl";

	/**
	 * Name stem of the four {@link #TRANSFORMER_BLOCK_ASSET} layers describing the transformer block,
	 * distinguished by which optional sub-layers are present: {@code _cross} for the cross-attention
	 * sub-layer and {@code _local} for the per-position local conditioning add, appended in that order.
	 * {@link #transformerBlockStack} builds the layer whose optional sub-layers it is given.
	 */
	String TRANSFORMER_BLOCK_LAYER = "transformer_block";

	/**
	 * Builds the pre-norm residual self-attention sub-layer of a transformer block as a {@link Block}
	 * from the {@link #SELF_ATTENTION_SUBLAYER_ASSET} asset.
	 *
	 * <p>The structure is not assembled here: the asset composes the pre-normalization of the given
	 * family, the optional adaLN modulation {@code (1 + scale) * norm(x) + shift} of the normalized
	 * activation, the self-attention sub-block, the optional adaLN gate {@code gate * attention(...)},
	 * and the residual connection around all of them. This method binds the normalization weights and
	 * the modulation producers, and loads the layer of the normalization family and conditioning it is
	 * asked for. The modulation producers are either all supplied (adaLN-Zero conditioning) or all
	 * {@code null} (the plain pre-norm residual block); they are supplied this way by
	 * {@link #transformerBlock}, which forms {@code modScale = 1 + scale} and
	 * {@code gate = sigmoid(1 - gate)} from the packed modulation.</p>
	 *
	 * @param blockShape     the sub-layer input and output shape {@code [batch, seqLen, dim]}
	 * @param normType       the normalization family of the pre-normalization
	 * @param preNormWeight  the pre-normalization scale weights
	 * @param preNormBias    the pre-normalization shift weights, or {@code null} for none
	 * @param modScale       the adaLN multiplicative modulation {@code 1 + scale}, shape
	 *                       {@code [batch, dim]}, or {@code null} for no modulation
	 * @param modShift       the adaLN additive modulation {@code shift}, shape {@code [batch, dim]}, or
	 *                       {@code null} for no modulation
	 * @param gate           the adaLN output gate {@code sigmoid(1 - gate)}, shape {@code [batch, dim]},
	 *                       or {@code null} for no modulation
	 * @param attention      the self-attention sub-block, mapping {@code blockShape} to {@code blockShape}
	 * @return the residual self-attention sub-layer block
	 * @throws IllegalArgumentException if the {@code modScale}, {@code modShift} and {@code gate}
	 *                                  producers are not either all supplied or all {@code null}
	 */
	default Block selfAttentionResidualSublayer(TraversalPolicy blockShape, NormalizationType normType,
												PackedCollection preNormWeight, PackedCollection preNormBias,
												Producer<PackedCollection> modScale,
												Producer<PackedCollection> modShift,
												Producer<PackedCollection> gate,
												Block attention) {
		return selfAttentionResidualSublayer(blockShape, normType, normType.defaultEpsilon(),
				preNormWeight, preNormBias, modScale, modShift, gate, attention);
	}

	/**
	 * Builds the pre-norm residual self-attention sub-layer of a transformer block with an explicit
	 * pre-normalization epsilon, for a checkpoint trained with an epsilon other than the family's
	 * {@link NormalizationType#defaultEpsilon() default}. Otherwise as
	 * {@link #selfAttentionResidualSublayer(TraversalPolicy, NormalizationType, PackedCollection,
	 * PackedCollection, Producer, Producer, Producer, Block)}.
	 *
	 * @param blockShape     the sub-layer input and output shape {@code [batch, seqLen, dim]}
	 * @param normType       the normalization family of the pre-normalization
	 * @param epsilon        the epsilon the pre-normalization adds to its statistic
	 * @param preNormWeight  the pre-normalization scale weights
	 * @param preNormBias    the pre-normalization shift weights, or {@code null} for none
	 * @param modScale       the adaLN multiplicative modulation, or {@code null} for no modulation
	 * @param modShift       the adaLN additive modulation, or {@code null} for no modulation
	 * @param gate           the adaLN output gate, or {@code null} for no modulation
	 * @param attention      the self-attention sub-block, mapping {@code blockShape} to {@code blockShape}
	 * @return the residual self-attention sub-layer block
	 * @throws IllegalArgumentException if the {@code modScale}, {@code modShift} and {@code gate}
	 *                                  producers are not either all supplied or all {@code null}
	 */
	default Block selfAttentionResidualSublayer(TraversalPolicy blockShape, NormalizationType normType,
												double epsilon,
												PackedCollection preNormWeight, PackedCollection preNormBias,
												Producer<PackedCollection> modScale,
												Producer<PackedCollection> modShift,
												Producer<PackedCollection> gate,
												Block attention) {
		boolean modulated = modScale != null;
		if (modulated != (modShift != null) || modulated != (gate != null)) {
			throw new IllegalArgumentException("adaLN conditioning producers (modScale, modShift, gate) " +
					"must be either all present (adaLN-Zero modulation) or all null (plain pre-norm residual)");
		}

		Map<String, Object> args = new HashMap<>();
		args.put("pre_norm_weight", preNormWeight);
		args.put("pre_norm_bias", preNormBias);
		args.put("epsilon", epsilon);
		args.put("attention", attention);
		if (modulated) {
			args.put("batch", blockShape.length(0));
			args.put("dim", blockShape.length(2));
			args.put("mod_scale", modScale);
			args.put("mod_shift", modShift);
			args.put("gate", gate);
		}

		String layer = SELF_ATTENTION_SUBLAYER_LAYER
				+ (normType == NormalizationType.RMS ? "_rmsnorm" : "_layernorm")
				+ (modulated ? "_modulated" : "");
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SELF_ATTENTION_SUBLAYER_ASSET), layer, blockShape, args);
	}

	/**
	 * Builds the pre-norm residual feed-forward sub-layer of a transformer block as a {@link Block} from
	 * the {@link #FEED_FORWARD_SUBLAYER_ASSET} asset.
	 *
	 * <p>The structure is not assembled here: the asset composes the pre-normalization of the given
	 * family, the optional adaLN modulation {@code (1 + scale) * norm(x) + shift} of the normalized
	 * activation, the gated-linear feed-forward body, the optional adaLN gate {@code gate * feed_forward(...)},
	 * and the residual connection around all of them. This method binds the normalization weights and the
	 * modulation producers, and loads the layer of the normalization family and conditioning it is asked
	 * for. The modulation producers are either all supplied (adaLN-Zero conditioning) or all {@code null}
	 * (the plain pre-norm residual block); they are supplied this way by {@link #transformerBlock}, which
	 * forms {@code modScale = 1 + scale} and {@code gate = sigmoid(1 - gate)} from the packed modulation.
	 * It is the feed-forward counterpart of {@link #selfAttentionResidualSublayer}.</p>
	 *
	 * @param blockShape    the sub-layer input and output shape {@code [batch, seqLen, dim]}
	 * @param normType      the normalization family of the pre-normalization
	 * @param ffnNormWeight the pre-normalization scale weights
	 * @param ffnNormBias   the pre-normalization shift weights, or {@code null} for none
	 * @param modScale      the adaLN multiplicative modulation {@code 1 + scale}, shape
	 *                      {@code [batch, dim]}, or {@code null} for no modulation
	 * @param modShift      the adaLN additive modulation {@code shift}, shape {@code [batch, dim]}, or
	 *                      {@code null} for no modulation
	 * @param gate          the adaLN output gate {@code sigmoid(1 - gate)}, shape {@code [batch, dim]}, or
	 *                      {@code null} for no modulation
	 * @param feedForward   the norm-free gated-linear feed-forward body, mapping {@code blockShape} to
	 *                      {@code blockShape} (see {@link FeedForwardFeatures#gluFeedForward})
	 * @return the residual feed-forward sub-layer block
	 * @throws IllegalArgumentException if the {@code modScale}, {@code modShift} and {@code gate}
	 *                                  producers are not either all supplied or all {@code null}
	 */
	default Block feedForwardResidualSublayer(TraversalPolicy blockShape, NormalizationType normType,
											  PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
											  Producer<PackedCollection> modScale,
											  Producer<PackedCollection> modShift,
											  Producer<PackedCollection> gate,
											  Block feedForward) {
		return feedForwardResidualSublayer(blockShape, normType, normType.defaultEpsilon(),
				ffnNormWeight, ffnNormBias, modScale, modShift, gate, feedForward);
	}

	/**
	 * Builds the pre-norm residual feed-forward sub-layer of a transformer block with an explicit
	 * pre-normalization epsilon, for a checkpoint trained with an epsilon other than the family's
	 * {@link NormalizationType#defaultEpsilon() default}. Otherwise as
	 * {@link #feedForwardResidualSublayer(TraversalPolicy, NormalizationType, PackedCollection,
	 * PackedCollection, Producer, Producer, Producer, Block)}.
	 *
	 * @param blockShape    the sub-layer input and output shape {@code [batch, seqLen, dim]}
	 * @param normType      the normalization family of the pre-normalization
	 * @param epsilon       the epsilon the pre-normalization adds to its statistic
	 * @param ffnNormWeight the pre-normalization scale weights
	 * @param ffnNormBias   the pre-normalization shift weights, or {@code null} for none
	 * @param modScale      the adaLN multiplicative modulation, or {@code null} for no modulation
	 * @param modShift      the adaLN additive modulation, or {@code null} for no modulation
	 * @param gate          the adaLN output gate, or {@code null} for no modulation
	 * @param feedForward   the norm-free feed-forward body, mapping {@code blockShape} to {@code blockShape}
	 * @return the residual feed-forward sub-layer block
	 * @throws IllegalArgumentException if the {@code modScale}, {@code modShift} and {@code gate}
	 *                                  producers are not either all supplied or all {@code null}
	 */
	default Block feedForwardResidualSublayer(TraversalPolicy blockShape, NormalizationType normType,
											  double epsilon,
											  PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
											  Producer<PackedCollection> modScale,
											  Producer<PackedCollection> modShift,
											  Producer<PackedCollection> gate,
											  Block feedForward) {
		boolean modulated = modScale != null;
		if (modulated != (modShift != null) || modulated != (gate != null)) {
			throw new IllegalArgumentException("adaLN conditioning producers (modScale, modShift, gate) " +
					"must be either all present (adaLN-Zero modulation) or all null (plain pre-norm residual)");
		}

		Map<String, Object> args = new HashMap<>();
		args.put("pre_norm_weight", ffnNormWeight);
		args.put("pre_norm_bias", ffnNormBias);
		args.put("epsilon", epsilon);
		args.put("feed_forward", feedForward);
		if (modulated) {
			args.put("batch", blockShape.length(0));
			args.put("dim", blockShape.length(2));
			args.put("mod_scale", modScale);
			args.put("mod_shift", modShift);
			args.put("gate", gate);
		}

		String layer = FEED_FORWARD_SUBLAYER_LAYER
				+ (normType == NormalizationType.RMS ? "_rmsnorm" : "_layernorm")
				+ (modulated ? "_modulated" : "");
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FEED_FORWARD_SUBLAYER_ASSET), layer, blockShape, args);
	}

	/**
	 * Builds the pre-norm residual cross-attention sub-layer of a transformer block as a {@link Block}
	 * from the {@link #CROSS_ATTENTION_SUBLAYER_ASSET} asset.
	 *
	 * <p>The structure is not assembled here: the asset composes the pre-normalization of the given
	 * family, the cross-attention sub-block over the encoder context, and the residual connection
	 * around both of them ({@code x + cross_attention(norm(x))}). This method binds the normalization
	 * weights and loads the layer of the normalization family it is asked for. Unlike
	 * {@link #selfAttentionResidualSublayer} and {@link #feedForwardResidualSublayer} it takes no
	 * adaLN modulation producers: a transformer block attends to its encoder context unconditionally,
	 * so the cross-attention sub-layer is always the plain pre-norm residual.</p>
	 *
	 * @param blockShape            the sub-layer input and output shape {@code [batch, seqLen, dim]}
	 * @param normType              the normalization family of the pre-normalization
	 * @param crossAttPreNormWeight the pre-normalization scale weights
	 * @param crossAttPreNormBias   the pre-normalization shift weights, or {@code null} for none
	 * @param crossAttention        the cross-attention sub-block, mapping {@code blockShape} to
	 *                              {@code blockShape} (see {@link SequenceAttentionFeatures#sequenceCrossAttention})
	 * @return the residual cross-attention sub-layer block
	 */
	default Block crossAttentionResidualSublayer(TraversalPolicy blockShape, NormalizationType normType,
												 PackedCollection crossAttPreNormWeight,
												 PackedCollection crossAttPreNormBias,
												 Block crossAttention) {
		return crossAttentionResidualSublayer(blockShape, normType, normType.defaultEpsilon(),
				crossAttPreNormWeight, crossAttPreNormBias, crossAttention);
	}

	/**
	 * Builds the pre-norm residual cross-attention sub-layer of a transformer block with an explicit
	 * pre-normalization epsilon, for a checkpoint trained with an epsilon other than the family's
	 * {@link NormalizationType#defaultEpsilon() default}. Otherwise as
	 * {@link #crossAttentionResidualSublayer(TraversalPolicy, NormalizationType, PackedCollection,
	 * PackedCollection, Block)}.
	 *
	 * @param blockShape            the sub-layer input and output shape {@code [batch, seqLen, dim]}
	 * @param normType              the normalization family of the pre-normalization
	 * @param epsilon               the epsilon the pre-normalization adds to its statistic
	 * @param crossAttPreNormWeight the pre-normalization scale weights
	 * @param crossAttPreNormBias   the pre-normalization shift weights, or {@code null} for none
	 * @param crossAttention        the cross-attention sub-block, mapping {@code blockShape} to
	 *                              {@code blockShape}
	 * @return the residual cross-attention sub-layer block
	 */
	default Block crossAttentionResidualSublayer(TraversalPolicy blockShape, NormalizationType normType,
												 double epsilon,
												 PackedCollection crossAttPreNormWeight,
												 PackedCollection crossAttPreNormBias,
												 Block crossAttention) {
		Map<String, Object> args = new HashMap<>();
		args.put("pre_norm_weight", crossAttPreNormWeight);
		args.put("pre_norm_bias", crossAttPreNormBias);
		args.put("epsilon", epsilon);
		args.put("cross_attention", crossAttention);

		String layer = CROSS_ATTENTION_SUBLAYER_LAYER
				+ (normType == NormalizationType.RMS ? "_rmsnorm" : "_layernorm");
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(CROSS_ATTENTION_SUBLAYER_ASSET), layer, blockShape, args);
	}

	/**
	 * Builds the pre-norm transformer block as a {@link Block} from the {@link #TRANSFORMER_BLOCK_ASSET}
	 * asset, sequencing the residual sub-layers the caller has built.
	 *
	 * <p>The ordering is not assembled here: the asset places the self-attention sub-layer, the optional
	 * cross-attention sub-layer, the optional per-position local conditioning add and the feed-forward
	 * sub-layer in sequence, and this method loads the layer whose optional sub-layers are present. It
	 * binds only the sub-layer blocks; each sub-layer's own structure (the normalization, the adaLN
	 * modulation and gate, the attention or feed-forward body, the residual) belongs to the sub-layer
	 * build — see {@link #selfAttentionResidualSublayer}, {@link #crossAttentionResidualSublayer} and
	 * {@link #feedForwardResidualSublayer} — not to this ordering. It is the block-level counterpart of
	 * those sub-layer loaders: where they replaced the Java {@code residual(...)} of each sub-layer,
	 * this replaces the {@code SequentialBlock} {@link #transformerBlock} used to stack them.</p>
	 *
	 * @param blockShape             the block input and output shape {@code [batch, seqLen, dim]}
	 * @param selfAttentionSublayer  the residual self-attention sub-layer, mapping {@code blockShape} to
	 *                               {@code blockShape}
	 * @param crossAttentionSublayer the residual cross-attention sub-layer, or {@code null} when the
	 *                               block has no cross-attention
	 * @param localConditioning      the per-position local conditioning add {@code x + conditioning}, or
	 *                               {@code null} when the block has no local conditioning
	 * @param feedForwardSublayer    the residual feed-forward sub-layer, mapping {@code blockShape} to
	 *                               {@code blockShape}
	 * @return the assembled transformer block
	 */
	default Block transformerBlockStack(TraversalPolicy blockShape,
										Block selfAttentionSublayer, Block crossAttentionSublayer,
										Block localConditioning, Block feedForwardSublayer) {
		Map<String, Object> args = new HashMap<>();
		args.put("self_attention_sublayer", selfAttentionSublayer);
		args.put("feed_forward_sublayer", feedForwardSublayer);

		String layer = TRANSFORMER_BLOCK_LAYER;
		if (crossAttentionSublayer != null) {
			args.put("cross_attention_sublayer", crossAttentionSublayer);
			layer += "_cross";
		}
		if (localConditioning != null) {
			args.put("local_conditioning", localConditioning);
			layer += "_local";
		}

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(TRANSFORMER_BLOCK_ASSET), layer, blockShape, args);
	}

	/**
	 * Creates a complete transformer block with self-attention, optional cross-attention, and feed-forward.
	 * Simplified version without attention score capturing - delegates to the full transformerBlock method.
	 *
	 * @param batchSize Batch dimension
	 * @param dim Model dimension
	 * @param seqLen Sequence length
	 * @param heads Number of attention heads
	 * @param crossAttend Whether to include cross-attention layer
	 * @param contextSeqLen Context sequence length (for cross-attention)
	 * @param context Context input block (for cross-attention)
	 * @param preNormWeight Self-attention pre-normalization weights
	 * @param preNormBias Self-attention pre-normalization biases
	 * @param selfQkv Self-attention QKV projection weights
	 * @param selfWo Self-attention output projection weights
	 * @param selfQNormWeight Self-attention Q normalization weights
	 * @param selfQNormBias Self-attention Q normalization biases
	 * @param selfKNormWeight Self-attention K normalization weights
	 * @param selfKNormBias Self-attention K normalization biases
	 * @param invFreq RoPE inverse frequencies
	 * @param crossAttPreNormWeight Cross-attention pre-normalization weights
	 * @param crossAttPreNormBias Cross-attention pre-normalization biases
	 * @param crossWq Cross-attention Q projection weights
	 * @param crossKv Cross-attention KV projection weights
	 * @param crossWo Cross-attention output projection weights
	 * @param crossQNormWeight Cross-attention Q normalization weights
	 * @param crossQNormBias Cross-attention Q normalization biases
	 * @param crossKNormWeight Cross-attention K normalization weights
	 * @param crossKNormBias Cross-attention K normalization biases
	 * @param ffnNormWeight Feed-forward pre-normalization weights
	 * @param ffnNormBias Feed-forward pre-normalization biases
	 * @param w1 Feed-forward gate projection weights
	 * @param w2 Feed-forward output projection weights
	 * @param w1Bias Feed-forward gate projection bias
	 * @param w2Bias Feed-forward output projection bias
	 * @return Complete transformer block
	 */
	default Block transformerBlock(int batchSize, int dim, int seqLen, int heads,
								   boolean crossAttend,
								   int contextSeqLen, Block context,
								   PackedCollection preNormWeight, PackedCollection preNormBias,
								   PackedCollection selfQkv, PackedCollection selfWo,
								   PackedCollection selfQNormWeight, PackedCollection selfQNormBias,
								   PackedCollection selfKNormWeight, PackedCollection selfKNormBias,
								   PackedCollection invFreq,
								   PackedCollection crossAttPreNormWeight, PackedCollection crossAttPreNormBias,
								   PackedCollection crossWq, PackedCollection crossKv, PackedCollection crossWo,
								   PackedCollection crossQNormWeight, PackedCollection crossQNormBias,
								   PackedCollection crossKNormWeight, PackedCollection crossKNormBias,
								   PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
								   PackedCollection w1, PackedCollection w2,
								   PackedCollection w1Bias, PackedCollection w2Bias) {
		return transformerBlock(batchSize, dim, seqLen, heads, crossAttend,
				contextSeqLen, context,
				preNormWeight, preNormBias,
				selfQkv, selfWo,
				selfQNormWeight, selfQNormBias,
				selfKNormWeight, selfKNormBias,
				invFreq,
				crossAttPreNormWeight, crossAttPreNormBias,
				crossWq, crossKv, crossWo,
				crossQNormWeight, crossQNormBias,
				crossKNormWeight, crossKNormBias,
				ffnNormWeight, ffnNormBias,
				w1, w2, w1Bias, w2Bias,
				null, ProjectionFactory.dense());
	}

	/**
	 * Creates a complete transformer block with self-attention, optional cross-attention, and feed-forward.
	 * This is the full version that supports capturing attention scores via a Receptor.
	 *
	 * <p>The transformer block structure:
	 * <pre>
	 * x = x + self_attn(norm(x))
	 * x = x + cross_attn(norm(x), context)  [optional]
	 * x = x + ffn(norm(x))
	 * </pre></p>
	 *
	 * @param batchSize Batch dimension
	 * @param dim Model dimension
	 * @param seqLen Sequence length
	 * @param heads Number of attention heads
	 * @param crossAttend Whether to include cross-attention layer
	 * @param contextSeqLen Context sequence length (for cross-attention)
	 * @param context Context input block (for cross-attention)
	 * @param preNormWeight Self-attention pre-normalization weights
	 * @param preNormBias Self-attention pre-normalization biases
	 * @param selfQkv Self-attention QKV projection weights
	 * @param selfWo Self-attention output projection weights
	 * @param selfQNormWeight Self-attention Q normalization weights
	 * @param selfQNormBias Self-attention Q normalization biases
	 * @param selfKNormWeight Self-attention K normalization weights
	 * @param selfKNormBias Self-attention K normalization biases
	 * @param invFreq RoPE inverse frequencies
	 * @param crossAttPreNormWeight Cross-attention pre-normalization weights
	 * @param crossAttPreNormBias Cross-attention pre-normalization biases
	 * @param crossWq Cross-attention Q projection weights
	 * @param crossKv Cross-attention KV projection weights
	 * @param crossWo Cross-attention output projection weights
	 * @param crossQNormWeight Cross-attention Q normalization weights
	 * @param crossQNormBias Cross-attention Q normalization biases
	 * @param crossKNormWeight Cross-attention K normalization weights
	 * @param crossKNormBias Cross-attention K normalization biases
	 * @param ffnNormWeight Feed-forward pre-normalization weights
	 * @param ffnNormBias Feed-forward pre-normalization biases
	 * @param w1 Feed-forward gate projection weights
	 * @param w2 Feed-forward output projection weights
	 * @param w1Bias Feed-forward gate projection bias
	 * @param w2Bias Feed-forward output projection bias
	 * @param attentionScores Optional receptor to capture cross-attention scores
	 * @return Complete transformer block
	 */
	default Block transformerBlock(int batchSize, int dim, int seqLen, int heads,
								   boolean crossAttend,
								   int contextSeqLen, Block context,
								   PackedCollection preNormWeight, PackedCollection preNormBias,
								   PackedCollection selfQkv, PackedCollection selfWo,
								   PackedCollection selfQNormWeight, PackedCollection selfQNormBias,
								   PackedCollection selfKNormWeight, PackedCollection selfKNormBias,
								   PackedCollection invFreq,
								   PackedCollection crossAttPreNormWeight, PackedCollection crossAttPreNormBias,
								   PackedCollection crossWq, PackedCollection crossKv, PackedCollection crossWo,
								   PackedCollection crossQNormWeight, PackedCollection crossQNormBias,
								   PackedCollection crossKNormWeight, PackedCollection crossKNormBias,
								   PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
								   PackedCollection w1, PackedCollection w2,
								   PackedCollection w1Bias, PackedCollection w2Bias,
								   Receptor<PackedCollection> attentionScores) {
		return transformerBlock(batchSize, dim, seqLen, heads, crossAttend,
				contextSeqLen, context,
				preNormWeight, preNormBias,
				selfQkv, selfWo,
				selfQNormWeight, selfQNormBias,
				selfKNormWeight, selfKNormBias,
				invFreq,
				crossAttPreNormWeight, crossAttPreNormBias,
				crossWq, crossKv, crossWo,
				crossQNormWeight, crossQNormBias,
				crossKNormWeight, crossKNormBias,
				ffnNormWeight, ffnNormBias,
				w1, w2, w1Bias, w2Bias,
				attentionScores, ProjectionFactory.dense());
	}

	/**
	 * Creates a complete transformer block with self-attention, optional cross-attention, and feed-forward.
	 *
	 * <p>This version accepts a {@link ProjectionFactory} to customize how projection layers
	 * (QKV, output, FFN) are created. This enables LoRA (Low-Rank Adaptation) support
	 * without code duplication.</p>
	 *
	 * <p>The transformer block structure:
	 * <pre>
	 * x = x + self_attn(norm(x))
	 * x = x + cross_attn(norm(x), context)  [optional]
	 * x = x + ffn(norm(x))
	 * </pre></p>
	 *
	 * @param batchSize Batch dimension
	 * @param dim Model dimension
	 * @param seqLen Sequence length
	 * @param heads Number of attention heads
	 * @param crossAttend Whether to include cross-attention layer
	 * @param contextSeqLen Context sequence length (for cross-attention)
	 * @param context Context input block (for cross-attention)
	 * @param preNormWeight Self-attention pre-normalization weights
	 * @param preNormBias Self-attention pre-normalization biases
	 * @param selfQkv Self-attention QKV projection weights
	 * @param selfWo Self-attention output projection weights
	 * @param selfQNormWeight Self-attention Q normalization weights
	 * @param selfQNormBias Self-attention Q normalization biases
	 * @param selfKNormWeight Self-attention K normalization weights
	 * @param selfKNormBias Self-attention K normalization biases
	 * @param invFreq RoPE inverse frequencies
	 * @param crossAttPreNormWeight Cross-attention pre-normalization weights
	 * @param crossAttPreNormBias Cross-attention pre-normalization biases
	 * @param crossWq Cross-attention Q projection weights
	 * @param crossKv Cross-attention KV projection weights
	 * @param crossWo Cross-attention output projection weights
	 * @param crossQNormWeight Cross-attention Q normalization weights
	 * @param crossQNormBias Cross-attention Q normalization biases
	 * @param crossKNormWeight Cross-attention K normalization weights
	 * @param crossKNormBias Cross-attention K normalization biases
	 * @param ffnNormWeight Feed-forward pre-normalization weights
	 * @param ffnNormBias Feed-forward pre-normalization biases
	 * @param w1 Feed-forward gate projection weights
	 * @param w2 Feed-forward output projection weights
	 * @param w1Bias Feed-forward gate projection bias
	 * @param w2Bias Feed-forward output projection bias
	 * @param attentionScores Optional receptor to capture cross-attention scores
	 * @param projectionFactory Factory for creating projection layers (enables LoRA support)
	 * @return Complete transformer block
	 */
	default Block transformerBlock(int batchSize, int dim, int seqLen, int heads,
								   boolean crossAttend,
								   int contextSeqLen, Block context,
								   PackedCollection preNormWeight, PackedCollection preNormBias,
								   PackedCollection selfQkv, PackedCollection selfWo,
								   PackedCollection selfQNormWeight, PackedCollection selfQNormBias,
								   PackedCollection selfKNormWeight, PackedCollection selfKNormBias,
								   PackedCollection invFreq,
								   PackedCollection crossAttPreNormWeight, PackedCollection crossAttPreNormBias,
								   PackedCollection crossWq, PackedCollection crossKv, PackedCollection crossWo,
								   PackedCollection crossQNormWeight, PackedCollection crossQNormBias,
								   PackedCollection crossKNormWeight, PackedCollection crossKNormBias,
								   PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
								   PackedCollection w1, PackedCollection w2,
								   PackedCollection w1Bias, PackedCollection w2Bias,
								   Receptor<PackedCollection> attentionScores,
								   ProjectionFactory projectionFactory) {
		return transformerBlock(batchSize, dim, seqLen, heads, crossAttend,
				contextSeqLen, context,
				preNormWeight, preNormBias,
				selfQkv, selfWo,
				selfQNormWeight, selfQNormBias,
				selfKNormWeight, selfKNormBias,
				invFreq,
				crossAttPreNormWeight, crossAttPreNormBias,
				crossWq, crossKv, crossWo,
				crossQNormWeight, crossQNormBias,
				crossKNormWeight, crossKNormBias,
				ffnNormWeight, ffnNormBias,
				w1, w2, w1Bias, w2Bias,
				attentionScores, projectionFactory,
				AttentionVariant.STANDARD, null, null, null);
	}

	/**
	 * Creates a complete transformer block, selecting the self-attention implementation via an
	 * {@link AttentionVariant}.
	 *
	 * <p>This is the variant-aware base overload. All other {@code transformerBlock} overloads
	 * delegate here with {@link AttentionVariant#STANDARD} and a {@code null} lambda, so the
	 * standard scaled-dot-product path is byte-for-byte identical to the previous behaviour. The
	 * only difference from the standard path is that the self-attention sub-block is built through
	 * {@link #selfAttention} rather than {@link #sequenceAttention} directly, which routes the
	 * construction to the selected variant.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param dim Model dimension
	 * @param seqLen Sequence length
	 * @param heads Number of attention heads
	 * @param crossAttend Whether to include cross-attention layer
	 * @param contextSeqLen Context sequence length (for cross-attention)
	 * @param context Context input block (for cross-attention)
	 * @param preNormWeight Self-attention pre-normalization weights
	 * @param preNormBias Self-attention pre-normalization biases
	 * @param selfQkv Self-attention fused projection weights (width depends on {@code variant})
	 * @param selfWo Self-attention output projection weights
	 * @param selfQNormWeight Self-attention Q normalization weights
	 * @param selfQNormBias Self-attention Q normalization biases
	 * @param selfKNormWeight Self-attention K normalization weights
	 * @param selfKNormBias Self-attention K normalization biases
	 * @param invFreq RoPE inverse frequencies
	 * @param crossAttPreNormWeight Cross-attention pre-normalization weights
	 * @param crossAttPreNormBias Cross-attention pre-normalization biases
	 * @param crossWq Cross-attention Q projection weights
	 * @param crossKv Cross-attention KV projection weights
	 * @param crossWo Cross-attention output projection weights
	 * @param crossQNormWeight Cross-attention Q normalization weights
	 * @param crossQNormBias Cross-attention Q normalization biases
	 * @param crossKNormWeight Cross-attention K normalization weights
	 * @param crossKNormBias Cross-attention K normalization biases
	 * @param ffnNormWeight Feed-forward pre-normalization weights
	 * @param ffnNormBias Feed-forward pre-normalization biases
	 * @param w1 Feed-forward gate projection weights
	 * @param w2 Feed-forward output projection weights
	 * @param w1Bias Feed-forward gate projection bias
	 * @param w2Bias Feed-forward output projection bias
	 * @param attentionScores Optional receptor to capture cross-attention scores
	 * @param projectionFactory Factory for creating projection layers (enables LoRA support)
	 * @param variant Attention variant for the self-attention sub-block
	 * @param diffLambda Learned lambda supplied to variants that require it (may be {@code null})
	 * @param modulation Optional packed adaLN modulation, shape {@code [batch, 6, dim]}, whose six
	 *                   {@code [batch, dim]} components are the raw scale/shift/gate for self-attention
	 *                   followed by the raw scale/shift/gate for the feed-forward; each sub-layer is
	 *                   applied as {@code x + sigmoid(1 - gate) * f((1 + scale) * norm(x) + shift)}.
	 *                   When {@code null} no modulation is applied and the block is the standard
	 *                   pre-norm residual block (the prepend path).
	 * @param localAddition Optional per-position additive conditioning, shape {@code [batch, seqLen, dim]},
	 *                      added to the hidden state after the attention sub-layers and before the
	 *                      feed-forward; {@code null} when absent.
	 * @return Complete transformer block
	 */
	default Block transformerBlock(int batchSize, int dim, int seqLen, int heads,
								   boolean crossAttend,
								   int contextSeqLen, Block context,
								   PackedCollection preNormWeight, PackedCollection preNormBias,
								   PackedCollection selfQkv, PackedCollection selfWo,
								   PackedCollection selfQNormWeight, PackedCollection selfQNormBias,
								   PackedCollection selfKNormWeight, PackedCollection selfKNormBias,
								   PackedCollection invFreq,
								   PackedCollection crossAttPreNormWeight, PackedCollection crossAttPreNormBias,
								   PackedCollection crossWq, PackedCollection crossKv, PackedCollection crossWo,
								   PackedCollection crossQNormWeight, PackedCollection crossQNormBias,
								   PackedCollection crossKNormWeight, PackedCollection crossKNormBias,
								   PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
								   PackedCollection w1, PackedCollection w2,
								   PackedCollection w1Bias, PackedCollection w2Bias,
								   Receptor<PackedCollection> attentionScores,
								   ProjectionFactory projectionFactory,
								   AttentionVariant variant,
								   Producer<PackedCollection> diffLambda,
								   Producer<PackedCollection> modulation,
								   Producer<PackedCollection> localAddition) {
		return transformerBlock(batchSize, dim, seqLen, heads, crossAttend,
				contextSeqLen, context,
				preNormWeight, preNormBias,
				selfQkv, selfWo,
				selfQNormWeight, selfQNormBias,
				selfKNormWeight, selfKNormBias,
				invFreq,
				crossAttPreNormWeight, crossAttPreNormBias,
				crossWq, crossKv, crossWo,
				crossQNormWeight, crossQNormBias,
				crossKNormWeight, crossKNormBias,
				ffnNormWeight, ffnNormBias,
				w1, w2, w1Bias, w2Bias,
				attentionScores, projectionFactory,
				variant, diffLambda, modulation, localAddition,
				NormalizationType.LAYER, null);
	}

	/**
	 * Creates a complete transformer block with every option: attention variant, adaLN modulation,
	 * per-position additive conditioning, the normalization family of the block's norms, and a
	 * padding mask, with non-causal self-attention.
	 *
	 * <p>Routes to the causal overload with {@code causal = false}. The normalization family applies to the pre-attention, cross-attention and feed-forward
	 * norms and to the query/key norms inside self-attention (with {@link NormalizationType#RMS}
	 * the bias parameters may be {@code null}). The padding mask zeroes the self-attention value
	 * vectors at padded positions, which is the value-masking form of attention padding.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param dim Model dimension
	 * @param seqLen Sequence length
	 * @param heads Number of attention heads
	 * @param crossAttend Whether to include cross-attention layer
	 * @param contextSeqLen Context sequence length (for cross-attention)
	 * @param context Context input block (for cross-attention)
	 * @param preNormWeight Self-attention pre-normalization weights
	 * @param preNormBias Self-attention pre-normalization biases ({@code null} for none)
	 * @param selfQkv Self-attention fused projection weights (width depends on {@code variant})
	 * @param selfWo Self-attention output projection weights
	 * @param selfQNormWeight Self-attention Q normalization weights
	 * @param selfQNormBias Self-attention Q normalization biases ({@code null} for none)
	 * @param selfKNormWeight Self-attention K normalization weights
	 * @param selfKNormBias Self-attention K normalization biases ({@code null} for none)
	 * @param invFreq RoPE inverse frequencies
	 * @param crossAttPreNormWeight Cross-attention pre-normalization weights
	 * @param crossAttPreNormBias Cross-attention pre-normalization biases ({@code null} for none)
	 * @param crossWq Cross-attention Q projection weights
	 * @param crossKv Cross-attention KV projection weights
	 * @param crossWo Cross-attention output projection weights
	 * @param crossQNormWeight Cross-attention Q normalization weights
	 * @param crossQNormBias Cross-attention Q normalization biases
	 * @param crossKNormWeight Cross-attention K normalization weights
	 * @param crossKNormBias Cross-attention K normalization biases
	 * @param ffnNormWeight Feed-forward pre-normalization weights
	 * @param ffnNormBias Feed-forward pre-normalization biases ({@code null} for none)
	 * @param w1 Feed-forward gate projection weights
	 * @param w2 Feed-forward output projection weights
	 * @param w1Bias Feed-forward gate projection bias
	 * @param w2Bias Feed-forward output projection bias
	 * @param attentionScores Optional receptor to capture cross-attention scores
	 * @param projectionFactory Factory for creating projection layers (enables LoRA support)
	 * @param variant Attention variant for the self-attention sub-block
	 * @param diffLambda Learned lambda supplied to variants that require it (may be {@code null})
	 * @param modulation Optional packed adaLN modulation, shape {@code [batch, 6, dim]}, applied as
	 *                   {@code x + sigmoid(1 - gate) * f((1 + scale) * norm(x) + shift)} per sub-layer;
	 *                   {@code null} for the unmodulated pre-norm block
	 * @param localAddition Optional per-position additive conditioning, shape {@code [batch, seqLen, dim]},
	 *                      added after the attention sub-layers and before the feed-forward; {@code null} when absent
	 * @param normType Family of the block's normalization layers
	 * @param paddingMask Per-position validity for self-attention, shape {@code (batch, seqLen)} with
	 *                    one for a valid position and zero for padding, or {@code null} for no masking
	 * @return Complete transformer block
	 */
	default Block transformerBlock(int batchSize, int dim, int seqLen, int heads,
								   boolean crossAttend,
								   int contextSeqLen, Block context,
								   PackedCollection preNormWeight, PackedCollection preNormBias,
								   PackedCollection selfQkv, PackedCollection selfWo,
								   PackedCollection selfQNormWeight, PackedCollection selfQNormBias,
								   PackedCollection selfKNormWeight, PackedCollection selfKNormBias,
								   PackedCollection invFreq,
								   PackedCollection crossAttPreNormWeight, PackedCollection crossAttPreNormBias,
								   PackedCollection crossWq, PackedCollection crossKv, PackedCollection crossWo,
								   PackedCollection crossQNormWeight, PackedCollection crossQNormBias,
								   PackedCollection crossKNormWeight, PackedCollection crossKNormBias,
								   PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
								   PackedCollection w1, PackedCollection w2,
								   PackedCollection w1Bias, PackedCollection w2Bias,
								   Receptor<PackedCollection> attentionScores,
								   ProjectionFactory projectionFactory,
								   AttentionVariant variant,
								   Producer<PackedCollection> diffLambda,
								   Producer<PackedCollection> modulation,
								   Producer<PackedCollection> localAddition,
								   NormalizationType normType,
								   Producer<PackedCollection> paddingMask) {
		return transformerBlock(batchSize, dim, seqLen, heads, crossAttend,
				contextSeqLen, context,
				preNormWeight, preNormBias,
				selfQkv, selfWo,
				selfQNormWeight, selfQNormBias,
				selfKNormWeight, selfKNormBias,
				invFreq,
				crossAttPreNormWeight, crossAttPreNormBias,
				crossWq, crossKv, crossWo,
				crossQNormWeight, crossQNormBias,
				crossKNormWeight, crossKNormBias,
				ffnNormWeight, ffnNormBias,
				w1, w2, w1Bias, w2Bias,
				attentionScores, projectionFactory,
				variant, diffLambda, modulation, localAddition,
				normType, paddingMask, false);
	}

	/**
	 * Creates a complete transformer block with every option: attention variant, adaLN modulation,
	 * per-position additive conditioning, the normalization family of the block's norms, a padding
	 * mask and causal self-attention.
	 *
	 * <p>This is the fully specified overload; every other {@code transformerBlock} routes here.
	 * The normalization family applies to the pre-attention, cross-attention and feed-forward
	 * norms and to the query/key norms inside self-attention (with {@link NormalizationType#RMS}
	 * the bias parameters may be {@code null}). The padding mask zeroes the self-attention value
	 * vectors at padded positions, which is the value-masking form of attention padding.</p>
	 *
	 * @param batchSize Batch dimension
	 * @param dim Model dimension
	 * @param seqLen Sequence length
	 * @param heads Number of attention heads
	 * @param crossAttend Whether to include cross-attention layer
	 * @param contextSeqLen Context sequence length (for cross-attention)
	 * @param context Context input block (for cross-attention)
	 * @param preNormWeight Self-attention pre-normalization weights
	 * @param preNormBias Self-attention pre-normalization biases ({@code null} for none)
	 * @param selfQkv Self-attention fused projection weights (width depends on {@code variant})
	 * @param selfWo Self-attention output projection weights
	 * @param selfQNormWeight Self-attention Q normalization weights
	 * @param selfQNormBias Self-attention Q normalization biases ({@code null} for none)
	 * @param selfKNormWeight Self-attention K normalization weights
	 * @param selfKNormBias Self-attention K normalization biases ({@code null} for none)
	 * @param invFreq RoPE inverse frequencies
	 * @param crossAttPreNormWeight Cross-attention pre-normalization weights
	 * @param crossAttPreNormBias Cross-attention pre-normalization biases ({@code null} for none)
	 * @param crossWq Cross-attention Q projection weights
	 * @param crossKv Cross-attention KV projection weights
	 * @param crossWo Cross-attention output projection weights
	 * @param crossQNormWeight Cross-attention Q normalization weights
	 * @param crossQNormBias Cross-attention Q normalization biases
	 * @param crossKNormWeight Cross-attention K normalization weights
	 * @param crossKNormBias Cross-attention K normalization biases
	 * @param ffnNormWeight Feed-forward pre-normalization weights
	 * @param ffnNormBias Feed-forward pre-normalization biases ({@code null} for none)
	 * @param w1 Feed-forward gate projection weights
	 * @param w2 Feed-forward output projection weights
	 * @param w1Bias Feed-forward gate projection bias
	 * @param w2Bias Feed-forward output projection bias
	 * @param attentionScores Optional receptor to capture cross-attention scores
	 * @param projectionFactory Factory for creating projection layers (enables LoRA support)
	 * @param variant Attention variant for the self-attention sub-block
	 * @param diffLambda Learned lambda supplied to variants that require it (may be {@code null})
	 * @param modulation Optional packed adaLN modulation, shape {@code [batch, 6, dim]}, applied as
	 *                   {@code x + sigmoid(1 - gate) * f((1 + scale) * norm(x) + shift)} per sub-layer;
	 *                   {@code null} for the unmodulated pre-norm block
	 * @param localAddition Optional per-position additive conditioning, shape {@code [batch, seqLen, dim]},
	 *                      added after the attention sub-layers and before the feed-forward; {@code null} when absent
	 * @param normType Family of the block's normalization layers
	 * @param paddingMask Per-position validity for self-attention, shape {@code (batch, seqLen)} with
	 *                    one for a valid position and zero for padding, or {@code null} for no masking
	 * @param causal Whether self-attention is causal: each position attends only to itself and
	 *               earlier positions, as next-token language modelling requires
	 * @return Complete transformer block
	 */
	default Block transformerBlock(int batchSize, int dim, int seqLen, int heads,
								   boolean crossAttend,
								   int contextSeqLen, Block context,
								   PackedCollection preNormWeight, PackedCollection preNormBias,
								   PackedCollection selfQkv, PackedCollection selfWo,
								   PackedCollection selfQNormWeight, PackedCollection selfQNormBias,
								   PackedCollection selfKNormWeight, PackedCollection selfKNormBias,
								   PackedCollection invFreq,
								   PackedCollection crossAttPreNormWeight, PackedCollection crossAttPreNormBias,
								   PackedCollection crossWq, PackedCollection crossKv, PackedCollection crossWo,
								   PackedCollection crossQNormWeight, PackedCollection crossQNormBias,
								   PackedCollection crossKNormWeight, PackedCollection crossKNormBias,
								   PackedCollection ffnNormWeight, PackedCollection ffnNormBias,
								   PackedCollection w1, PackedCollection w2,
								   PackedCollection w1Bias, PackedCollection w2Bias,
								   Receptor<PackedCollection> attentionScores,
								   ProjectionFactory projectionFactory,
								   AttentionVariant variant,
								   Producer<PackedCollection> diffLambda,
								   Producer<PackedCollection> modulation,
								   Producer<PackedCollection> localAddition,
								   NormalizationType normType,
								   Producer<PackedCollection> paddingMask,
								   boolean causal) {
		TraversalPolicy blockShape = shape(batchSize, seqLen, dim);

		Producer<PackedCollection> scaleSelf = modulation == null ? null : residualScale(modulationComponent(modulation, batchSize, dim, 0));
		Producer<PackedCollection> shiftSelf = modulation == null ? null : modulationComponent(modulation, batchSize, dim, 1);
		Producer<PackedCollection> gateSelf = modulation == null ? null : residualGate(modulationComponent(modulation, batchSize, dim, 2));
		Producer<PackedCollection> scaleFf = modulation == null ? null : residualScale(modulationComponent(modulation, batchSize, dim, 3));
		Producer<PackedCollection> shiftFf = modulation == null ? null : modulationComponent(modulation, batchSize, dim, 4);
		Producer<PackedCollection> gateFf = modulation == null ? null : residualGate(modulationComponent(modulation, batchSize, dim, 5));

		// Python: x = x + sigmoid(1 - gate_self) * self_attn((1 + scale_self) * pre_norm(x) + shift_self)
		Block selfAttentionBlock = selfAttention(
				batchSize, seqLen, dim, heads, variant,
				selfQkv, selfWo,
				selfQNormWeight, selfQNormBias,
				selfKNormWeight, selfKNormBias,
				invFreq, diffLambda, projectionFactory, normType, paddingMask, causal);
		Block selfAttentionSublayer = selfAttentionResidualSublayer(blockShape, normType, preNormWeight, preNormBias,
				scaleSelf, shiftSelf, gateSelf, selfAttentionBlock);

		// Python: x = x + cross_attn(cross_attend_norm(x)), never modulated
		Block crossAttentionSublayer = null;
		if (crossAttend) {
			if (context == null) {
				throw new IllegalArgumentException("Context block cannot be null for cross-attention");
			}

			Block crossAttention = sequenceCrossAttention(
					batchSize, seqLen, contextSeqLen, dim, heads,
					crossWq, crossKv, crossWo,
					crossQNormWeight, crossQNormBias,
					crossKNormWeight, crossKNormBias,
					context, attentionScores, projectionFactory, normType);
			crossAttentionSublayer = crossAttentionResidualSublayer(blockShape, normType,
					crossAttPreNormWeight, crossAttPreNormBias, crossAttention);
		}

		// Per-position local additive conditioning: x = x + localAddition
		Block localConditioning = localAddition == null ? null :
				layer("localAddCond", blockShape, blockShape, in -> add(c(in), c(localAddition)));

		// Python: x = x + sigmoid(1 - gate_ff) * ff((1 + scale_ff) * ff_norm(x) + shift_ff)
		Block feedForward = gluFeedForward(blockShape, w1, w1Bias, w2, w2Bias, silu(), projectionFactory);
		Block feedForwardSublayer = feedForwardResidualSublayer(blockShape, normType, ffnNormWeight, ffnNormBias,
				scaleFf, shiftFf, gateFf, feedForward);

		return transformerBlockStack(blockShape, selfAttentionSublayer, crossAttentionSublayer,
				localConditioning, feedForwardSublayer);
	}

	/**
	 * Builds one mixture-of-experts decoder layer of a Qwen3-style checkpoint for a whole sequence:
	 * the {@code sequence_transformer_qk_norm_mixture} layer of {@link #SEQUENCE_TRANSFORMER_ASSET},
	 * which computes for every position of a {@code [1, seqLen, dim]} sequence at once, under a causal
	 * mask, what the one-token layer of {@code /pdsl/qwen3_moe.pdsl} computes for one position from
	 * its caches. This is the form a decoder is trained in.
	 *
	 * <p>The query, key, value and output projections are built with {@code projectionFactory} (the
	 * first three as {@link AdapterConfig.TargetLayer#SELF_ATTENTION_QKV}, the last as
	 * {@link AdapterConfig.TargetLayer#SELF_ATTENTION_OUT}), so a
	 * {@link org.almostrealism.layers.LoRAProjectionFactory} wraps them with low-rank adapters. The
	 * mixture routes every position to its own {@code expertsPerToken} experts and applies the
	 * experts grouped by expert, each read once and weighed per position by its gate; the gates are
	 * constants of the backward pass, so the router receives no gradient (see
	 * {@link org.almostrealism.layers.SequenceTopKRoutingBlock}).</p>
	 *
	 * <p>{@code layer} holds one decoder layer of the checkpoint under the names
	 * {@code /pdsl/qwen3_moe.pdsl} reads: {@code input_layernorm.weight},
	 * {@code self_attn.q_proj.weight}, {@code self_attn.k_proj.weight}, {@code self_attn.v_proj.weight},
	 * {@code self_attn.o_proj.weight}, {@code self_attn.q_norm.weight}, {@code self_attn.k_norm.weight},
	 * {@code post_attention_layernorm.weight}, {@code mlp.gate.weight} and the group
	 * {@code mlp.experts}, each of whose members holds {@code gate_proj.weight},
	 * {@code up_proj.weight} and {@code down_proj.weight}.</p>
	 *
	 * @param seqLen            the number of positions of the sequence
	 * @param heads             the number of query heads
	 * @param kvHeads           the number of key/value heads, dividing {@code heads}
	 * @param headSize          the width of each head
	 * @param expertsPerToken   how many experts each position is routed to
	 * @param renormalize       whether the gates are normalized over each position's chosen experts
	 * @param epsilon           the epsilon of every RMSNorm of the layer
	 * @param ropeTheta         the base of the rotary embedding's frequencies
	 * @param layer             the weights of the decoder layer
	 * @param projectionFactory the factory of the attention's projection layers
	 * @return the decoder layer, {@code [1, seqLen, dim] -> [1, seqLen, dim]}
	 * @throws IllegalArgumentException if a weight the layer needs is missing
	 */
	default Block sequenceMixtureDecoderLayer(int seqLen, int heads, int kvHeads, int headSize,
											  int expertsPerToken, boolean renormalize,
											  double epsilon, double ropeTheta, WeightGroup layer,
											  ProjectionFactory projectionFactory) {
		PackedCollection rmsAttWeight = layer.require("input_layernorm.weight");
		int dim = rmsAttWeight.getShape().getTotalSize();
		TraversalPolicy stream = shape(1, seqLen, dim);
		TraversalPolicy attention = shape(1, seqLen, heads * headSize);

		Map<String, Object> args = new HashMap<>();
		args.put("batch", 1);
		args.put("seq_len", seqLen);
		args.put("heads", heads);
		args.put("kv_heads", kvHeads);
		args.put("head_size", headSize);
		args.put("rms_att_weight", rmsAttWeight);
		args.put("q_projection", projectionFactory.create(stream,
				layer.require("self_attn.q_proj.weight"), AdapterConfig.TargetLayer.SELF_ATTENTION_QKV));
		args.put("k_projection", projectionFactory.create(stream,
				layer.require("self_attn.k_proj.weight"), AdapterConfig.TargetLayer.SELF_ATTENTION_QKV));
		args.put("v_projection", projectionFactory.create(stream,
				layer.require("self_attn.v_proj.weight"), AdapterConfig.TargetLayer.SELF_ATTENTION_QKV));
		args.put("out_projection", projectionFactory.create(attention,
				layer.require("self_attn.o_proj.weight"), AdapterConfig.TargetLayer.SELF_ATTENTION_OUT));
		args.put("qk_norm_q", layer.require("self_attn.q_norm.weight"));
		args.put("qk_norm_k", layer.require("self_attn.k_norm.weight"));
		args.put("inv_freq", computeInvFreq(headSize, ropeTheta));
		args.put("key_mask", everyPositionValid(1, seqLen));
		args.put("rms_ffn_weight", layer.require("post_attention_layernorm.weight"));
		args.put("router", layer.require("mlp.gate.weight"));
		args.put("experts", layer.group("mlp.experts"));
		args.put("k", expertsPerToken);
		args.put("renormalize", renormalize);
		args.put("epsilon", epsilon);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SEQUENCE_TRANSFORMER_ASSET),
				"sequence_transformer_qk_norm_mixture", stream, args);
	}
}
