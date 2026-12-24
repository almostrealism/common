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

package org.almostrealism.ml.magi;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.SequenceAttentionFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;

import java.util.HashMap;
import java.util.Map;

/**
 * The MAGI-1 denoiser: a diffusion transformer over the flattened space-time tokens of a window
 * of video chunks, which predicts the flow-matching velocity of every latent from its chunk's
 * noise level, the earlier chunks and a text caption. It is built from the published
 * description and checkpoint layout (see {@link Magi1Config} and the design document
 * {@code engine/ml/docs/magi1-video-diffusion.md}). Every method returns a block or a
 * computation; nothing is evaluated here. A layer is a block of stages, each one
 * {@link org.almostrealism.layers.CellularLayer}, as the framework composes its models.
 *
 * <p>One transformer layer, as the reference's {@code TransformerLayer} computes it:</p>
 * <ol>
 *   <li>A LayerNorm of the tokens feeds four projections: the queries of self-attention and of
 *       cross-attention, and the keys and values of self-attention ({@code linear_qkv}).</li>
 *   <li>Self-attention: the queries and keys are LayerNorm-ed per head (QK-norm), rotated by the
 *       learnable 3-D rotary embedding over (time, height, width), and attend over the tokens
 *       with grouped keys and values (GQA) under the block-causal chunk mask: full attention
 *       within a chunk, causal across chunks, bounded by each chunk's lookback.</li>
 *   <li>Cross-attention, in parallel with self-attention from the same normalized input: the
 *       cross queries (QK-normed, not rotated) attend over the projected caption tokens.</li>
 *   <li>The two outputs are concatenated and projected ({@code linear_proj}).</li>
 *   <li>Each chunk's condition (its timestep embedding plus the caption's adaLN embedding) gives,
 *       through {@code SiLU} and a projection soft-capped by {@code tanh}, two gates; the attention
 *       output is gated, LayerNorm-ed ({@code self_attn_post_norm}) and added to the residual.
 *       There is no shift or scale modulation of the input, only this output gate.</li>
 *   <li>The feed-forward network is LayerNorm, a projection to the feed-forward width, the exact
 *       GELU and a projection back; its output is gated, LayerNorm-ed ({@code mlp_post_norm}) and
 *       added to the residual — the sandwich normalization of the paper.</li>
 * </ol>
 *
 * <p>The checkpoint's zero-centred LayerNorms (the reference's {@code FusedLayerNorm} with
 * {@code apply_layernorm_1p}: QK-norms, post-norms and the final norm) store their scale as an
 * offset from one; the denoiser adds the one inside the graph. The output projection's columns
 * are grouped as the reference's tensor-parallel layout leaves them
 * ({@link Magi1Config#getProjectionGroups()}); the denoiser permutes them inside the graph to the
 * order in which it concatenates the self- and cross-attention heads.</p>
 *
 * <p>Not covered in this stage: the key/value cache of clean chunks (the whole window, including
 * any context chunks, is attended in one pass, which the cache only accelerates), classifier-free
 * guidance, per-chunk captions (one caption is shared by the window), distillation's step-size
 * embedding, and batches of more than one video.</p>
 */
public class Magi1Denoiser implements SequenceAttentionFeatures {
	// TODO(review): consider implementing DiffusionModel (generalized for per-chunk t) so DiffusionSampler can drive it

	/** The configuration. */
	private final Magi1Config config;

	/** The weights, by their published names, in the shapes of {@link Magi1Config#checkpointShapes()}. */
	private final Map<String, PackedCollection> weights;

	/**
	 * Creates the denoiser over the given weights, which carry the published checkpoint names.
	 * Every weight of {@link Magi1Config#checkpointShapes()} must be present with that number of
	 * elements; it is read in that shape.
	 *
	 * @param config     the configuration
	 * @param stateDict  the weights by published name
	 * @throws IllegalArgumentException if a weight is missing or has the wrong number of elements
	 */
	public Magi1Denoiser(Magi1Config config, StateDictionary stateDict) {
		this.config = config;
		this.weights = new HashMap<>();

		for (Map.Entry<String, TraversalPolicy> entry : config.checkpointShapes().entrySet()) {
			PackedCollection value = stateDict.require(entry.getKey());
			if (value.getShape().getTotalSize() != entry.getValue().getTotalSize()) {
				throw new IllegalArgumentException("Weight " + entry.getKey() + " has shape " + value.getShape()
						+ " where the checkpoint layout has " + entry.getValue());
			}

			weights.put(entry.getKey(), value.reshape(entry.getValue()));
		}
	}

	/**
	 * Returns the configuration.
	 *
	 * @return the configuration
	 */
	public Magi1Config getConfig() { return config; }

	/**
	 * Returns a weight by its published name.
	 *
	 * @param key the published name
	 * @return the weight, in its checkpoint shape
	 */
	protected PackedCollection weight(String key) {
		PackedCollection value = weights.get(key);
		if (value == null) {
			throw new IllegalArgumentException("No weight " + key);
		}

		return value;
	}

	/**
	 * Projects every row of {@code input} by a published linear weight, and bias when one is named.
	 *
	 * @param input   the rows, shape {@code (rows, in)}
	 * @param weight  the published name of the {@code (out, in)} weight
	 * @param bias    the published name of the bias, or {@code null}
	 * @return the projection, shape {@code (rows, out)}
	 */
	protected CollectionProducer linear(CollectionProducer input, String weight, String bias) {
		return c(denseOperator(input.getShape(), weight(weight), bias == null ? null : weight(bias))
				.getResultant(input));
	}

	/**
	 * The zero-centred LayerNorm of the reference's {@code FusedLayerNorm}: a LayerNorm whose
	 * stored scale is an offset from one.
	 *
	 * @param input  the input, normalized along its last axis
	 * @param prefix the published name of the norm, without {@code .weight} or {@code .bias}
	 * @return the normalized input
	 */
	protected CollectionProducer centredNorm(CollectionProducer input, String prefix) {
		return layerNorm(input, cp(weight(prefix + ".weight")).add(1.0), cp(weight(prefix + ".bias")),
				Magi1Config.LAYER_NORM_EPS);
	}

	/**
	 * A plain LayerNorm with a published scale and shift.
	 *
	 * @param input  the input, normalized along its last axis
	 * @param prefix the published name of the norm, without {@code .weight} or {@code .bias}
	 * @return the normalized input
	 */
	protected CollectionProducer plainNorm(CollectionProducer input, String prefix) {
		return layerNorm(input, cp(weight(prefix + ".weight")), cp(weight(prefix + ".bias")),
				Magi1Config.LAYER_NORM_EPS);
	}

	/**
	 * Embeds the noise level of every chunk ({@code t_embedder}): the sinusoidal features of
	 * {@code 1000 * t} — cosines then sines over {@code 128} frequencies
	 * {@code 10000^(-i / 128)} — through a {@code SiLU} MLP.
	 *
	 * @param times the flow-matching time of each chunk (0 noise, 1 clean), shape {@code (chunks)}
	 * @return the embeddings, shape {@code (chunks, conditionSize)}
	 */
	public CollectionProducer timestepEmbedding(CollectionProducer times) {
		int chunks = times.getShape().getTotalSize();
		int half = Magi1Config.FREQUENCY_EMBEDDING_SIZE / 2;
		CollectionProducer frequencies = exp(integers(0, half)
				.multiply(-Math.log(Magi1Config.TIMESTEP_MAX_PERIOD) / half))
				.multiply(Magi1Config.TIMESTEP_RESCALE);
		CollectionProducer arguments = matmul(times.reshape(shape(chunks, 1)), frequencies.reshape(shape(1, half)));
		CollectionProducer features = concat(1, cos(arguments), sin(arguments));

		CollectionProducer hidden = silu(linear(features, "t_embedder.mlp.0.weight", "t_embedder.mlp.0.bias"));
		return linear(hidden, "t_embedder.mlp.2.weight", "t_embedder.mlp.2.bias");
	}

	/**
	 * The condition of every chunk: its timestep embedding plus the caption's adaLN embedding.
	 * In the published inference path the adaLN embedding is the projection
	 * ({@code y_proj_adaln}) of one learned row of {@code null_caption_embedding}, the second to
	 * last for a conditional pass and the last for an unconditional one, whatever the caption.
	 *
	 * @param times         the flow-matching time of each chunk, shape {@code (chunks)}
	 * @param unconditional whether this is the unconditional pass of classifier-free guidance
	 * @return the conditions, shape {@code (chunks, conditionSize)}
	 */
	public CollectionProducer condition(CollectionProducer times, boolean unconditional) {
		int chunks = times.getShape().getTotalSize();
		int row = config.getCaptionLength() - (unconditional ? 1 : 2);
		CollectionProducer nullCaption = cp(weight("y_embedder.null_caption_embedding"))
				.subset(shape(1, config.getCaptionChannels()), row, 0);
		CollectionProducer adaptive = linear(nullCaption, "y_embedder.y_proj_adaln.0.weight",
				"y_embedder.y_proj_adaln.0.bias");
		return timestepEmbedding(times).add(adaptive.repeat(chunks).reshape(shape(chunks, config.getConditionSize())));
	}

	/**
	 * Projects the text encoder's caption embeddings to the tokens cross-attention reads
	 * ({@code y_proj_xattn}: a projection and {@code SiLU}).
	 *
	 * @param caption the caption embeddings, shape {@code (captionTokens, captionChannels)}
	 * @return the caption tokens, shape {@code (captionTokens, hidden)}
	 */
	public CollectionProducer captionTokens(CollectionProducer caption) {
		return silu(linear(caption, "y_embedder.y_proj_xattn.0.weight", "y_embedder.y_proj_xattn.0.bias"));
	}

	/**
	 * The rotary angle table of a window of tokens: the learnable bands ({@code rope.bands})
	 * applied to the time index (offset by the frames that precede the window, as the reference
	 * computes the table over the whole sequence and keeps its last rows) and to the height and
	 * width indices centred on the middle of the frame and rescaled to the reference area of
	 * 16×16 tokens: an axis of {@code f} tokens is stretched to {@code f / s - 1} with
	 * {@code s = sqrt(height * width / 256)}.
	 *
	 * @param frames          the token frames of the window
	 * @param height          the token rows
	 * @param width           the token columns
	 * @param precedingFrames the token frames before the window
	 * @return the angles, shape {@code (frames * height * width, 3 * bands)}
	 */
	public CollectionProducer ropeAngles(int frames, int height, int width, int precedingFrames) {
		double rescale = Math.sqrt(height * width / Magi1Config.ROPE_REFERENCE_AREA);
		return axialRotaryAngles(new int[] { frames, height, width },
				new double[] { -precedingFrames, (height - 1) / 2.0, (width - 1) / 2.0 },
				new double[] { 1.0, referenceScale(height, rescale), referenceScale(width, rescale) },
				cp(weight("rope.bands")));
	}

	/**
	 * The coordinate step of an axis of {@code length} tokens stretched to the reference length
	 * {@code length / rescale}: {@code (length / rescale - 1) / (length - 1)}, or one for an axis
	 * of a single token.
	 *
	 * @param length  the tokens along the axis
	 * @param rescale the ratio of the frame to the reference resolution
	 * @return the step
	 */
	private double referenceScale(int length, double rescale) {
		return length > 1 ? (length / rescale - 1.0) / (length - 1.0) : 1.0;
	}

	/**
	 * One transformer layer over a window of tokens (see the class description), as a block from
	 * the tokens to the layer's output. The block is the framework's usual composition of layers,
	 * each the output buffer of one stage: the parallel self- and cross-attention, the gated and
	 * post-normalized attention residual, the feed-forward input, and the gated and
	 * post-normalized feed-forward residual. The condition, caption, rotary table and masks are
	 * read by the stages that need them.
	 *
	 * @param index       the layer index
	 * @param count       the number of tokens, chunk-major
	 * @param condition   the condition of each chunk, shape {@code (chunks, conditionSize)}
	 * @param caption     the caption tokens, shape {@code (captionTokens, hidden)}
	 * @param captionMask one for each caption token that may be attended and zero for padding,
	 *                    shape {@code (captionTokens)}
	 * @param angles      the rotary angle table, shape {@code (tokens, 3 * bands)}
	 * @param selfMask    the additive self-attention mask, shape {@code (1, heads, tokens, tokens)}
	 * @return the layer, from and to shape {@code (tokens, hidden)}
	 */
	public Block layer(int index, int count, CollectionProducer condition,
					   CollectionProducer caption, Producer<PackedCollection> captionMask,
					   CollectionProducer angles, CollectionProducer selfMask) {
		String p = config.layerPrefix(index);
		int width = config.getHiddenSize();
		TraversalPolicy tokens = shape(count, width);
		TraversalPolicy concatenated = shape(count, 2 * width);
		TraversalPolicy expanded = shape(count, config.getFfnHiddenSize());

		CollectionProducer gates = tanh(linear(silu(condition), p + "ada_modulate_layer.proj.0.weight",
				p + "ada_modulate_layer.proj.0.bias").multiply(1.0 / Magi1Config.GATE_SOFTCAP))
				.multiply(Magi1Config.GATE_SOFTCAP);
		int chunks = condition.getShape().length(0);
		CollectionProducer attentionGate = perToken(gates.subset(shape(chunks, width), 0, 0), count);
		CollectionProducer mlpGate = perToken(gates.subset(shape(chunks, width), 0, width), count);

		SequentialBlock attention = new SequentialBlock(tokens);
		attention.add(layer("magiAttention", tokens, concatenated,
				input -> attention(p, c(input), caption, captionMask, angles, selfMask)));
		attention.add(layer("magiAttentionResidual", concatenated, tokens,
				input -> centredNorm(outputProjection(c(input), p + "self_attention.linear_proj.weight")
						.multiply(attentionGate), p + "self_attn_post_norm")));

		SequentialBlock mlp = new SequentialBlock(tokens);
		mlp.add(layer("magiMlpIn", tokens, expanded,
				input -> geluErf(linear(plainNorm(c(input), p + "mlp.layer_norm"), p + "mlp.linear_fc1.weight", null))));
		mlp.add(layer("magiMlpResidual", expanded, tokens,
				input -> centredNorm(linear(c(input), p + "mlp.linear_fc2.weight", null).multiply(mlpGate),
						p + "mlp_post_norm")));

		SequentialBlock block = new SequentialBlock(tokens);
		block.accum(attention);
		block.accum(mlp);
		return block;
	}

	/**
	 * The parallel self- and cross-attention of a layer from its tokens: both read the same
	 * LayerNorm of the tokens, and their outputs are concatenated, self-attention first.
	 *
	 * @param p           the layer's published name prefix
	 * @param tokens      the tokens, shape {@code (tokens, hidden)}
	 * @param caption     the caption tokens, shape {@code (captionTokens, hidden)}
	 * @param captionMask the caption validity, shape {@code (captionTokens)}
	 * @param angles      the rotary angle table
	 * @param selfMask    the additive self-attention mask
	 * @return the concatenated outputs, shape {@code (tokens, 2 * hidden)}
	 */
	private CollectionProducer attention(String p, CollectionProducer tokens, CollectionProducer caption,
										 Producer<PackedCollection> captionMask, CollectionProducer angles,
										 CollectionProducer selfMask) {
		int count = tokens.getShape().length(0);
		int heads = config.getHeads();
		int groups = config.getQueryGroups();
		int captionCount = caption.getShape().length(0);

		CollectionProducer normalized = plainNorm(tokens, p + "self_attention.linear_qkv.layer_norm");

		CollectionProducer query = attentionHeads(centredNorm(perHead(linear(normalized,
				p + "self_attention.linear_qkv.q.weight", null), heads), p + "self_attention.q_layernorm"));
		CollectionProducer key = attentionHeads(centredNorm(perHead(linear(normalized,
				p + "self_attention.linear_qkv.k.weight", null), groups), p + "self_attention.k_layernorm"));
		CollectionProducer value = attentionHeads(perHead(linear(normalized,
				p + "self_attention.linear_qkv.v.weight", null), groups));
		CollectionProducer self = attentionRows(scaledDotProductAttention(applyRotaryPositionEmbedding(query, angles),
				groupedQueryHeads(applyRotaryPositionEmbedding(key, angles), heads),
				groupedQueryHeads(value, heads), selfMask));

		CollectionProducer crossQuery = attentionHeads(centredNorm(perHead(linear(normalized,
				p + "self_attention.linear_qkv.qx.weight", null), heads), p + "self_attention.q_layernorm_xattn"));
		CollectionProducer crossKeyValue = linear(caption, p + "self_attention.linear_kv_xattn.weight", null)
				.reshape(captionCount, groups, 2, config.getHeadDim());
		TraversalPolicy half = shape(captionCount, groups, 1, config.getHeadDim());
		CollectionProducer crossKey = attentionHeads(centredNorm(crossKeyValue.subset(half, 0, 0, 0, 0)
				.reshape(captionCount, groups, config.getHeadDim()), p + "self_attention.k_layernorm_xattn"));
		CollectionProducer crossValue = attentionHeads(crossKeyValue.subset(half, 0, 0, 1, 0)
				.reshape(captionCount, groups, config.getHeadDim()));
		CollectionProducer captionBias = broadcast(shape(1, heads, count, captionCount), 3,
				c(captionMask).reshape(shape(1, captionCount)).add(-1.0).multiply(MASKED_LOGIT_PENALTY));
		CollectionProducer cross = attentionRows(scaledDotProductAttention(crossQuery,
				groupedQueryHeads(crossKey, heads), groupedQueryHeads(crossValue, heads), captionBias));

		return concat(1, self, cross);
	}

	/**
	 * The denoiser as a block from a window's latents to their flow-matching velocities: the
	 * patch embedding ({@code x_embedder}, exactly {@link #patchEmbedding3d}), the transformer
	 * layers, the final zero-centred LayerNorm and projection, and the inverse patch
	 * rearrangement ({@link #patchUnembedding3d}).
	 *
	 * @param latentShape     the window's latent shape {@code (1, channels, frames, height, width)}
	 *                        with a whole number of chunks of frames
	 * @param times           the flow-matching time of each chunk, shape {@code (chunks)}
	 * @param caption         the text encoder's caption embeddings, shape
	 *                        {@code (captionTokens, captionChannels)}
	 * @param captionMask     one for each caption token that may be attended, shape
	 *                        {@code (captionTokens)}
	 * @param lookback        the number of chunks, ending with its own, each chunk attends to,
	 *                        shape {@code (chunks)}, or {@code null} for every earlier chunk
	 * @param precedingChunks the chunks of the video before the window, which offset the rotary
	 *                        time coordinate
	 * @param layers          the number of transformer layers to apply, from the first
	 * @param unconditional   whether this is the unconditional pass of classifier-free guidance
	 * @return the block, whose output has the shape of the latent
	 */
	public Block velocity(TraversalPolicy latentShape, CollectionProducer times,
						  CollectionProducer caption, Producer<PackedCollection> captionMask,
						  Producer<PackedCollection> lookback, int precedingChunks,
						  int layers, boolean unconditional) {
		int[] patch = config.getPatch();
		int[] grid = { latentShape.length(2) / patch[0], latentShape.length(3) / patch[1],
				latentShape.length(4) / patch[2] };
		int chunks = times.getShape().getTotalSize();
		int count = grid[0] * grid[1] * grid[2];
		int width = config.getHiddenSize();
		int patchSize = patch[0] * patch[1] * patch[2] * config.getChannels();

		if (latentShape.length(2) != chunks * config.getChunkFrames()) {
			throw new IllegalArgumentException("A window of " + chunks + " chunks has "
					+ chunks * config.getChunkFrames() + " latent frames, not " + latentShape.length(2));
		}

		CollectionProducer condition = condition(times, unconditional);
		CollectionProducer captionTokens = captionTokens(caption);
		CollectionProducer angles = ropeAngles(grid[0], grid[1], grid[2],
				precedingChunks * config.getChunkFrames() / patch[0]);
		CollectionProducer selfMask = chunkCausalLogitMask(shape(1, config.getHeads(), count, count),
				count / chunks, 0, lookback);

		SequentialBlock block = new SequentialBlock(latentShape);
		block.add(patchEmbedding3d(latentShape, weight("x_embedder.weight"), null));
		block.reshape(count, width);
		for (int i = 0; i < layers; i++) {
			block.add(layer(i, count, condition, captionTokens, captionMask, angles, selfMask));
		}

		block.add(layer("magiFinal", shape(count, width), shape(count, patchSize),
				input -> linear(centredNorm(c(input), "videodit_blocks.final_layernorm"),
						"final_linear.linear.weight", null)));
		block.reshape(1, count, patchSize);
		block.add(patchUnembedding3d(1, config.getChannels(), grid, patch));
		return block;
	}

	/**
	 * Splits projected rows into heads: {@code (rows, heads * headDim)} becomes
	 * {@code (rows, heads, headDim)}.
	 *
	 * @param rows  the projected rows
	 * @param count the number of heads
	 * @return the rows by head
	 */
	private CollectionProducer perHead(CollectionProducer rows, int count) {
		return rows.reshape(rows.getShape().length(0), count, config.getHeadDim());
	}

	/**
	 * The attention output projection over the concatenated self- and cross-attention heads.
	 * The published weight reads its input in the reference's grouped order
	 * {@code (groups, [self, cross], width / groups)}; it is permuted here to the concatenated
	 * order {@code ([self, cross], groups, width / groups)}.
	 *
	 * @param heads  the concatenated heads, shape {@code (rows, 2 * hidden)}
	 * @param weight the published name of the projection
	 * @return the projection, shape {@code (rows, hidden)}
	 */
	private CollectionProducer outputProjection(CollectionProducer heads, String weight) {
		int width = config.getHiddenSize();
		int groups = config.getProjectionGroups();
		CollectionProducer reordered = cp(weight(weight)).reshape(width, groups, 2, width / groups)
				.permute(0, 2, 1, 3).reshape(width, 2 * width);
		return c(denseOperator(heads.getShape(), shape(width, 2 * width), reordered, null).getResultant(heads));
	}

	/**
	 * Repeats one row per chunk for every token of the chunk.
	 *
	 * @param perChunk the rows, shape {@code (chunks, width)}
	 * @param tokens   the total number of tokens, a multiple of the chunks
	 * @return the rows by token, shape {@code (tokens, width)}
	 */
	private CollectionProducer perToken(CollectionProducer perChunk, int tokens) {
		TraversalPolicy shape = perChunk.getShape();
		return perChunk.repeat(1, tokens / shape.length(0)).reshape(tokens, shape.length(1));
	}
}
