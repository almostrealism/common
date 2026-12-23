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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.model.Block;

import java.util.HashMap;
import java.util.Map;

/**
 * Building blocks of the latent diffusion U-Net: the convolutional denoising network that image and
 * audio latent diffusion models run once per sampling step over a
 * {@code [batch, channels, height, width]} latent, conditioned on the diffusion timestep and, through
 * cross-attention, on an encoder context such as the hidden states of a text encoder.
 *
 * <ul>
 *   <li>{@link #unetInput} and {@link #unetOutput}: the convolutions into and out of the first
 *       resolution level</li>
 *   <li>{@link #unetSkipSave} and {@link #unetSkipJoin}: the skip connections from the encoder half
 *       to the decoder half</li>
 *   <li>{@link #unetResnetBlock}: the residual block with the timestep injected as a per-channel
 *       shift (the {@code unet_resnet_block} layers of {@link #UNET_BLOCKS_ASSET})</li>
 *   <li>{@link #unetSpatialTransformer}: a transformer over the positions of the map, added back to
 *       it (the {@code unet_spatial_transformer} layer)</li>
 *   <li>{@link #crossAttentionTransformerBlock}: the transformer block such a spatial transformer
 *       runs: self-attention, cross-attention to the context and a GELU-gated feed-forward, each
 *       a pre-norm residual sub-layer of {@link TransformerBlockFeatures}</li>
 * </ul>
 *
 * <p>The resampling stages between resolution levels are those of {@link DiffusionFeatures}
 * ({@link #upsample(TraversalPolicy, PackedCollection, PackedCollection)} and
 * {@link #stridedDownsample}), and the timestep features those of
 * {@link #timestepFeatures(int, int, boolean, double, double)}.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these operations
 * should <em>implement</em> this interface rather than accept or hold an instance of it.</p>
 *
 * @see DiffusionFeatures
 * @see TransformerBlockFeatures
 */
public interface UNetFeatures extends DiffusionFeatures, TransformerBlockFeatures {

	/**
	 * Classpath location of the asset describing the residual and attention blocks of a latent
	 * diffusion U-Net. Its layers are the single definition of the structure the methods of this
	 * interface build; the methods bind weights and load them.
	 */
	String UNET_BLOCKS_ASSET = "/pdsl/unet_blocks.pdsl";

	/**
	 * Projects a timestep embedding to the per-channel shift of a residual block,
	 * {@code linear(silu(embedding))}: the timestep injection of the latent diffusion U-Net's residual
	 * blocks, whose output the block adds to every position of its first convolution's output.
	 *
	 * @param embedding the timestep embedding, {@code [batch, embedDim]}
	 * @param weight    the projection, {@code [channels, embedDim]}
	 * @param bias      the projection bias, {@code [channels]}, or {@code null}
	 * @return the shift of every channel, {@code [batch, channels]}
	 */
	default CollectionProducer timestepShift(Producer<PackedCollection> embedding,
											 PackedCollection weight, PackedCollection bias) {
		CollectionProducer e = c(embedding);
		return linear(e.multiply(sigmoid(e)), weight, bias);
	}

	/**
	 * Builds the residual block of a latent diffusion U-Net:
	 * {@code skip(x) + conv2(silu(norm2(conv1(silu(norm1(x))) + shift)))}, where the skip path is
	 * the identity when the block keeps its channels and a 1x1 convolution when it changes them, and
	 * {@code shift} is the per-channel timestep shift (see {@link #timestepShift}). Both
	 * convolutions are 3x3 with zero padding 1, and both normalizations are channel-first group
	 * normalizations.
	 *
	 * @param inputShape     the input shape {@code [batch, inChannels, height, width]}
	 * @param groups         the number of normalization groups
	 * @param epsilon        the epsilon both normalizations add to the variance
	 * @param norm1Weight    first normalization scale, {@code [inChannels]}
	 * @param norm1Bias      first normalization shift, {@code [inChannels]}
	 * @param conv1Weight    first convolution, {@code [outChannels, inChannels, 3, 3]}
	 * @param conv1Bias      first convolution bias, {@code [outChannels]}
	 * @param timeShift      the per-channel timestep shift, {@code [batch, outChannels]}
	 * @param norm2Weight    second normalization scale, {@code [outChannels]}
	 * @param norm2Bias      second normalization shift, {@code [outChannels]}
	 * @param conv2Weight    second convolution, {@code [outChannels, outChannels, 3, 3]}
	 * @param conv2Bias      second convolution bias, {@code [outChannels]}
	 * @param shortcutWeight the skip-path convolution {@code [outChannels, inChannels, 1, 1]}, or
	 *                       {@code null} when the block keeps its channels
	 * @param shortcutBias   the skip-path convolution bias, {@code [outChannels]}, or {@code null}
	 * @return the residual block, {@code [batch, inChannels, h, w] -> [batch, outChannels, h, w]}
	 * @throws IllegalArgumentException if the block changes its channels without a skip-path
	 *                                  convolution
	 */
	default Block unetResnetBlock(TraversalPolicy inputShape, int groups, double epsilon,
								  PackedCollection norm1Weight, PackedCollection norm1Bias,
								  PackedCollection conv1Weight, PackedCollection conv1Bias,
								  Producer<PackedCollection> timeShift,
								  PackedCollection norm2Weight, PackedCollection norm2Bias,
								  PackedCollection conv2Weight, PackedCollection conv2Bias,
								  PackedCollection shortcutWeight, PackedCollection shortcutBias) {
		int batch = inputShape.length(0);
		int outChannels = conv1Weight.getShape().length(0);
		if (shortcutWeight == null && outChannels != inputShape.length(1)) {
			throw new IllegalArgumentException("A residual block from " + inputShape.length(1)
					+ " to " + outChannels + " channels requires a skip-path convolution");
		}

		Map<String, Object> args = new HashMap<>();
		args.put("groups", groups);
		args.put("epsilon", epsilon);
		args.put("norm1_weight", norm1Weight);
		args.put("norm1_bias", norm1Bias);
		args.put("conv1_weight", conv1Weight);
		args.put("conv1_bias", conv1Bias);
		args.put("time_scale", constant(shape(batch, outChannels), 1.0));
		args.put("time_shift", timeShift);
		args.put("norm2_weight", norm2Weight);
		args.put("norm2_bias", norm2Bias);
		args.put("conv2_weight", conv2Weight);
		args.put("conv2_bias", conv2Bias);

		String layer = "unet_resnet_block";
		if (shortcutWeight != null) {
			args.put("shortcut_weight", shortcutWeight);
			args.put("shortcut_bias", shortcutBias);
			layer = "unet_resnet_block_shortcut";
		}

		return unetLayer(layer, inputShape, args);
	}

	/**
	 * Builds the spatial transformer of a latent diffusion U-Net: the map is group-normalized, its
	 * positions become a {@code [batch, height * width, channels]} sequence, a linear input
	 * projection, {@code transformerBlock} and a linear output projection transform the sequence,
	 * and the result is laid back out as a map and added to the input.
	 *
	 * @param inputShape       the map shape {@code [batch, channels, height, width]}
	 * @param groups           the number of normalization groups
	 * @param epsilon          the epsilon of the group normalization
	 * @param normWeight       normalization scale, {@code [channels]}
	 * @param normBias         normalization shift, {@code [channels]}
	 * @param projInWeight     input projection, {@code [channels, channels]}
	 * @param projInBias       input projection bias, {@code [channels]}
	 * @param transformerBlock the transformer block, mapping {@code [batch, height * width, channels]}
	 *                         to itself (see {@link #crossAttentionTransformerBlock})
	 * @param projOutWeight    output projection, {@code [channels, channels]}
	 * @param projOutBias      output projection bias, {@code [channels]}
	 * @return the spatial transformer, mapping {@code inputShape} to itself
	 */
	default Block unetSpatialTransformer(TraversalPolicy inputShape, int groups, double epsilon,
										 PackedCollection normWeight, PackedCollection normBias,
										 PackedCollection projInWeight, PackedCollection projInBias,
										 Block transformerBlock,
										 PackedCollection projOutWeight, PackedCollection projOutBias) {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", inputShape.length(0));
		args.put("channels", inputShape.length(1));
		args.put("height", inputShape.length(2));
		args.put("width", inputShape.length(3));
		args.put("groups", groups);
		args.put("epsilon", epsilon);
		args.put("norm_weight", normWeight);
		args.put("norm_bias", normBias);
		args.put("proj_in_weight", projInWeight);
		args.put("proj_in_bias", projInBias);
		args.put("transformer_block", transformerBlock);
		args.put("proj_out_weight", projOutWeight);
		args.put("proj_out_bias", projOutBias);

		return unetLayer("unet_spatial_transformer", inputShape, args);
	}

	/**
	 * Builds the transformer block of a latent diffusion U-Net's spatial transformer, three pre-norm
	 * residual sub-layers over a {@code [batch, seqLen, dim]} sequence, each normalized by a
	 * LayerNorm:
	 * <pre>
	 * x = x + self_attention(norm1(x))
	 * x = x + cross_attention(norm2(x), context)
	 * x = x + feed_forward(norm3(x))
	 * </pre>
	 * The attentions have separate query, key, value and output projections, a bias on the output
	 * projection only, no position rotation and no query/key normalization
	 * ({@link #projectedSelfAttention}, {@link #projectedCrossAttention}). The feed-forward is the
	 * GELU-gated unit of {@link #gluFeedForward}: a fused projection to twice the inner width whose
	 * first half is multiplied by the exact GELU of its second half, then a down projection.
	 *
	 * @param batchSize     the batch dimension
	 * @param seqLen        the sequence length (the positions of the map)
	 * @param contextSeqLen the number of context tokens
	 * @param heads         the number of attention heads
	 * @param epsilon       the epsilon of the three LayerNorms
	 * @param norm1Weight   self-attention pre-norm scale, {@code [dim]}
	 * @param norm1Bias     self-attention pre-norm shift, {@code [dim]}
	 * @param selfQ         self-attention query projection, {@code [dim, dim]}
	 * @param selfK         self-attention key projection, {@code [dim, dim]}
	 * @param selfV         self-attention value projection, {@code [dim, dim]}
	 * @param selfOut       self-attention output projection, {@code [dim, dim]}
	 * @param selfOutBias   self-attention output bias, {@code [dim]}
	 * @param norm2Weight   cross-attention pre-norm scale, {@code [dim]}
	 * @param norm2Bias     cross-attention pre-norm shift, {@code [dim]}
	 * @param crossQ        cross-attention query projection, {@code [dim, dim]}
	 * @param crossK        cross-attention key projection, {@code [dim, contextDim]}
	 * @param crossV        cross-attention value projection, {@code [dim, contextDim]}
	 * @param crossOut      cross-attention output projection, {@code [dim, dim]}
	 * @param crossOutBias  cross-attention output bias, {@code [dim]}
	 * @param context       the context, {@code [batch, contextSeqLen, contextDim]}
	 * @param contextMask   one validity value per context token, {@code [batch, contextSeqLen]},
	 *                      or {@code null} when every token is valid
	 * @param norm3Weight   feed-forward pre-norm scale, {@code [dim]}
	 * @param norm3Bias     feed-forward pre-norm shift, {@code [dim]}
	 * @param ffInWeight    fused feed-forward projection, {@code [2 * inner, dim]}
	 * @param ffInBias      fused feed-forward projection bias, {@code [2 * inner]}
	 * @param ffOutWeight   feed-forward down projection, {@code [dim, inner]}
	 * @param ffOutBias     feed-forward down projection bias, {@code [dim]}
	 * @return the transformer block, mapping {@code [batch, seqLen, dim]} to itself
	 */
	default Block crossAttentionTransformerBlock(int batchSize, int seqLen, int contextSeqLen,
												 int heads, double epsilon,
												 PackedCollection norm1Weight, PackedCollection norm1Bias,
												 PackedCollection selfQ, PackedCollection selfK,
												 PackedCollection selfV, PackedCollection selfOut,
												 PackedCollection selfOutBias,
												 PackedCollection norm2Weight, PackedCollection norm2Bias,
												 PackedCollection crossQ, PackedCollection crossK,
												 PackedCollection crossV, PackedCollection crossOut,
												 PackedCollection crossOutBias,
												 Producer<PackedCollection> context,
												 Producer<PackedCollection> contextMask,
												 PackedCollection norm3Weight, PackedCollection norm3Bias,
												 PackedCollection ffInWeight, PackedCollection ffInBias,
												 PackedCollection ffOutWeight, PackedCollection ffOutBias) {
		TraversalPolicy blockShape = shape(batchSize, seqLen, selfQ.getShape().length(1));

		Block selfAttention = projectedSelfAttention(batchSize, seqLen, heads,
				selfQ, null, selfK, null, selfV, null, selfOut, selfOutBias);
		Block selfSublayer = selfAttentionResidualSublayer(blockShape, NormalizationType.LAYER, epsilon,
				norm1Weight, norm1Bias, null, null, null, selfAttention);

		Block crossAttention = projectedCrossAttention(batchSize, seqLen, contextSeqLen, heads,
				crossQ, null, crossK, null, crossV, null, crossOut, crossOutBias, context, contextMask);
		Block crossSublayer = crossAttentionResidualSublayer(blockShape, NormalizationType.LAYER, epsilon,
				norm2Weight, norm2Bias, crossAttention);

		Block feedForward = gluFeedForward(blockShape, ffInWeight, ffInBias, ffOutWeight, ffOutBias,
				geluErf(), ProjectionFactory.dense());
		Block feedForwardSublayer = feedForwardResidualSublayer(blockShape, NormalizationType.LAYER, epsilon,
				norm3Weight, norm3Bias, null, null, null, feedForward);

		return transformerBlockStack(blockShape, selfSublayer, crossSublayer, null, feedForwardSublayer);
	}

	/**
	 * Builds the input stage of the U-Net: a 3x3 convolution with zero padding 1 from the latent's
	 * channels to the first resolution level's (the {@code unet_input} layer).
	 *
	 * @param inputShape the latent shape {@code [batch, inChannels, height, width]}
	 * @param convWeight the convolution, {@code [channels, inChannels, 3, 3]}
	 * @param convBias   the convolution bias, {@code [channels]}
	 * @return the input stage, {@code [batch, inChannels, h, w] -> [batch, channels, h, w]}
	 */
	default Block unetInput(TraversalPolicy inputShape, PackedCollection convWeight, PackedCollection convBias) {
		Map<String, Object> args = new HashMap<>();
		args.put("conv_weight", convWeight);
		args.put("conv_bias", convBias);
		return unetLayer("unet_input", inputShape, args);
	}

	/**
	 * Builds the output stage of the U-Net: group normalization, SiLU and a 3x3 convolution with
	 * zero padding 1 back to the latent's channels (the {@code unet_output} layer).
	 *
	 * @param inputShape the map shape {@code [batch, channels, height, width]}
	 * @param groups     the number of normalization groups
	 * @param epsilon    the epsilon of the normalization
	 * @param normWeight normalization scale, {@code [channels]}
	 * @param normBias   normalization shift, {@code [channels]}
	 * @param convWeight the convolution, {@code [outChannels, channels, 3, 3]}
	 * @param convBias   the convolution bias, {@code [outChannels]}
	 * @return the output stage, {@code [batch, channels, h, w] -> [batch, outChannels, h, w]}
	 */
	default Block unetOutput(TraversalPolicy inputShape, int groups, double epsilon,
							 PackedCollection normWeight, PackedCollection normBias,
							 PackedCollection convWeight, PackedCollection convBias) {
		Map<String, Object> args = new HashMap<>();
		args.put("groups", groups);
		args.put("epsilon", epsilon);
		args.put("norm_weight", normWeight);
		args.put("norm_bias", normBias);
		args.put("conv_weight", convWeight);
		args.put("conv_bias", convBias);
		return unetLayer("unet_output", inputShape, args);
	}

	/**
	 * Builds the stage that saves a skip connection: the map is copied into {@code skip} and passes
	 * on unchanged (the {@code unet_skip_save} layer). The decoder half reads the buffer back with
	 * {@link #unetSkipJoin}; no gradient flows through the buffer.
	 *
	 * @param inputShape the map shape {@code [batch, channels, height, width]}
	 * @param skip       the buffer the map is copied into, of {@code inputShape}
	 * @return the stage, mapping {@code inputShape} to itself
	 */
	default Block unetSkipSave(TraversalPolicy inputShape, PackedCollection skip) {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", inputShape.length(0));
		args.put("channels", inputShape.length(1));
		args.put("height", inputShape.length(2));
		args.put("width", inputShape.length(3));
		args.put("skip", skip);
		return unetLayer("unet_skip_save", inputShape, args);
	}

	/**
	 * Builds the stage that joins a saved skip connection: {@code skip} is appended after the map
	 * along the channels (the {@code unet_skip_join} layer).
	 *
	 * @param inputShape the map shape {@code [batch, channels, height, width]}
	 * @param skip       the saved map, {@code [batch, skipChannels, height, width]}
	 * @return the stage, {@code [batch, channels, h, w] -> [batch, channels + skipChannels, h, w]}
	 */
	default Block unetSkipJoin(TraversalPolicy inputShape, PackedCollection skip) {
		Map<String, Object> args = new HashMap<>();
		args.put("skip", skip);
		return unetLayer("unet_skip_join", inputShape, args);
	}

	/**
	 * Builds one layer of {@link #UNET_BLOCKS_ASSET} with the given bindings.
	 *
	 * @param layer      the layer to build
	 * @param inputShape the layer's input shape
	 * @param args       the bindings
	 * @return the layer
	 */
	private Block unetLayer(String layer, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(UNET_BLOCKS_ASSET), layer, inputShape, args);
	}
}
