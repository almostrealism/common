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
import org.almostrealism.ml.ChunkDenoisingSchedule;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The configuration of the MAGI-1 autoregressive video diffusion transformer (the denoiser), and
 * the checkpoint key mapping that goes with it: the published name and shape of every weight the
 * denoiser reads.
 *
 * <p>The values of {@link #base4_5B()} are those of the published reference configuration of the
 * smallest released variant ({@code example/4.5B/4.5B_base_config.json} in the reference
 * repository, {@code model_config} and {@code runtime_config}); the weight names and shapes of
 * {@link #checkpointShapes()} are those of the published safetensors index and headers of
 * {@code ckpt/magi/4.5B_base}. Where the reference code fixes a value that is not in the
 * configuration file (the timestep frequency size, the rotary band count, the grouping of the
 * attention output projection) the javadoc of the accessor names where it comes from. The
 * design document {@code engine/ml/docs/magi1-video-diffusion.md} cites each source.</p>
 */
public final class Magi1Config {

	/** Epsilon of every LayerNorm of the denoiser ({@code layernorm_epsilon}). */
	public static final double LAYER_NORM_EPS = 1e-6;

	/** Size of the sinusoidal timestep features ({@code TimestepEmbedder}'s {@code frequency_embedding_size}). */
	public static final int FREQUENCY_EMBEDDING_SIZE = 256;

	/** Factor the timestep is multiplied by before its sinusoidal features ({@code timestep_rescale_factor}). */
	public static final double TIMESTEP_RESCALE = 1000.0;

	/** Period bound of the sinusoidal timestep features ({@code max_period}). */
	public static final double TIMESTEP_MAX_PERIOD = 10000.0;

	/** Spatial token area at which the rotary coordinates are not rescaled (the reference's {@code 16 * 16}). */
	public static final double ROPE_REFERENCE_AREA = 16 * 16;

	/** Soft cap of the gates ({@code softcap_gate_cap}): the gates are {@code tanh} of the projection. */
	public static final double GATE_SOFTCAP = 1.0;

	/** The number of transformer layers. */
	private final int layers;
	/** The model width. */
	private final int hiddenSize;
	/** The width of the feed-forward network. */
	private final int ffnHiddenSize;
	/** The number of query heads. */
	private final int heads;
	/** The number of key/value heads. */
	private final int queryGroups;
	/** The width of a head. */
	private final int headDim;
	/** The latent channels in and out. */
	private final int channels;
	/** The patch size along time, height and width. */
	private final int[] patch;
	/** The width of the text encoder's embeddings. */
	private final int captionChannels;
	/** The number of caption tokens the null caption holds. */
	private final int captionLength;
	/** The width of the timestep condition. */
	private final int conditionSize;
	/** The groups in which the attention output projection reads its input. */
	private final int projectionGroups;

	/** The latent frames of a chunk. */
	private final int chunkFrames;
	/** The greatest number of chunks denoised together. */
	private final int window;
	/** The denoising steps of every chunk. */
	private final int steps;
	/** The resolution shift of the time grid. */
	private final double shift;
	/** The chunks attended by a chunk in each quarter of its steps. */
	private final int[] noisyLookback;
	/** The chunks attended by a clean chunk. */
	private final int cleanLookback;

	/**
	 * Creates a configuration with the published runtime schedule of the base model (chunks of
	 * 6 latent frames, a window of 4 chunks, 64 steps, a shift of 3 and the published key
	 * ranges) and the given model shape.
	 *
	 * @param layers           the number of transformer layers ({@code num_layers})
	 * @param hiddenSize       the model width ({@code hidden_size})
	 * @param ffnHiddenSize    the width of the feed-forward network ({@code ffn_hidden_size})
	 * @param heads            the number of query heads ({@code num_attention_heads})
	 * @param queryGroups      the number of key/value heads ({@code num_query_groups})
	 * @param headDim          the width of a head ({@code kv_channels})
	 * @param channels         the latent channels in and out ({@code in_channels}, {@code out_channels})
	 * @param patch            the patch size along time, height and width
	 *                         ({@code t_patch_size}, {@code patch_size}, {@code patch_size})
	 * @param captionChannels  the width of the text encoder's embeddings ({@code caption_channels})
	 * @param captionLength    the number of caption tokens ({@code caption_max_length})
	 * @param conditionSize    the width of the timestep condition
	 *                         ({@code hidden_size * cond_hidden_ratio})
	 * @param projectionGroups the groups in which the attention output projection reads the
	 *                         self- and cross-attention heads
	 * @throws IllegalArgumentException if the shape is inconsistent
	 */
	public Magi1Config(int layers, int hiddenSize, int ffnHiddenSize, int heads, int queryGroups, int headDim,
					   int channels, int[] patch, int captionChannels, int captionLength,
					   int conditionSize, int projectionGroups) {
		if (queryGroups < 1 || projectionGroups < 1 || patch == null
				|| heads * headDim != hiddenSize || heads % queryGroups != 0 || heads % projectionGroups != 0
				|| headDim % 8 != 0 || patch.length != 3) {
			throw new IllegalArgumentException("Inconsistent MAGI-1 configuration: hidden " + hiddenSize
					+ ", heads " + heads + ", groups " + queryGroups + ", head " + headDim
					+ ", projection groups " + projectionGroups);
		}

		this.layers = layers;
		this.hiddenSize = hiddenSize;
		this.ffnHiddenSize = ffnHiddenSize;
		this.heads = heads;
		this.queryGroups = queryGroups;
		this.headDim = headDim;
		this.channels = channels;
		this.patch = patch.clone();
		this.captionChannels = captionChannels;
		this.captionLength = captionLength;
		this.conditionSize = conditionSize;
		this.projectionGroups = projectionGroups;

		this.chunkFrames = 6;
		this.window = 4;
		this.steps = 64;
		this.shift = 3.0;
		this.noisyLookback = new int[] { 5, 4, 3, 2 };
		this.cleanLookback = 1;
	}

	/**
	 * The published configuration of the 4.5B base model: 34 layers of width 3072, a
	 * feed-forward width of 12288 with a (non-gated) GELU, 24 query heads in 8 key/value groups
	 * of width 128, 16 latent channels, 1×2×2 patches, T5 captions of 4096 channels and up to 800
	 * tokens, and a timestep condition of 3072 * 0.25 = 768.
	 *
	 * @return the configuration
	 */
	public static Magi1Config base4_5B() {
		return new Magi1Config(34, 3072, 12288, 24, 8, 128,
				16, new int[] { 1, 2, 2 }, 4096, 800, 768, 8);
	}

	/**
	 * Returns this configuration with a different number of transformer layers, for a
	 * checkpoint, a fixture or a measurement that holds only the first layers of the model.
	 *
	 * @param count the number of layers
	 * @return the configuration
	 */
	public Magi1Config withLayers(int count) {
		return new Magi1Config(count, hiddenSize, ffnHiddenSize, heads, queryGroups, headDim,
				channels, patch, captionChannels, captionLength, conditionSize, projectionGroups);
	}

	/**
	 * Returns the number of transformer layers.
	 *
	 * @return the number of transformer layers
	 */
	public int getLayers() { return layers; }

	/**
	 * Returns the model width.
	 *
	 * @return the model width
	 */
	public int getHiddenSize() { return hiddenSize; }

	/**
	 * Returns the width of the feed-forward network.
	 *
	 * @return the width of the feed-forward network
	 */
	public int getFfnHiddenSize() { return ffnHiddenSize; }

	/**
	 * Returns the number of query heads.
	 *
	 * @return the number of query heads
	 */
	public int getHeads() { return heads; }

	/**
	 * Returns the number of key/value heads.
	 *
	 * @return the number of key/value heads
	 */
	public int getQueryGroups() { return queryGroups; }

	/**
	 * Returns the width of a head.
	 *
	 * @return the width of a head
	 */
	public int getHeadDim() { return headDim; }

	/**
	 * Returns the latent channels in and out.
	 *
	 * @return the latent channels in and out
	 */
	public int getChannels() { return channels; }

	/**
	 * Returns the patch size along time, height and width.
	 *
	 * @return the patch size along time, height and width
	 */
	public int[] getPatch() { return patch.clone(); }

	/**
	 * Returns the width of the text encoder's embeddings.
	 *
	 * @return the width of the text encoder's embeddings
	 */
	public int getCaptionChannels() { return captionChannels; }

	/**
	 * Returns the number of caption tokens the null caption holds.
	 *
	 * @return the number of caption tokens the null caption holds
	 */
	public int getCaptionLength() { return captionLength; }

	/**
	 * Returns the width of the timestep condition.
	 *
	 * @return the width of the timestep condition
	 */
	public int getConditionSize() { return conditionSize; }

	/**
	 * Returns the number of groups in which the attention output projection reads its input:
	 * the reference rearranges the concatenated self- and cross-attention heads as
	 * {@code (n hn hd) -> (hn n hd)} with {@code n = 2} and {@code hn = 8} fixed in
	 * {@code TransformerLayer.attn_linear_proj} ("hardcoded to align with TP8 training"), so the
	 * columns of {@code linear_proj.weight} hold, for each of 8 groups of heads, the group's
	 * self-attention heads followed by its cross-attention heads.
	 *
	 * @return the number of projection groups
	 */
	public int getProjectionGroups() { return projectionGroups; }

	/**
	 * Returns the number of rotary frequency bands per axis: the reference's
	 * {@code LearnableRotaryEmbeddingCat(dim = hidden_size / heads)} builds {@code dim // 8}
	 * bands, shared by the time, height and width axes, so {@code 3 * dim / 8} feature pairs of
	 * each head rotate and the rest pass through.
	 *
	 * @return the band count
	 */
	public int getRopeBands() { return headDim / 8; }

	/**
	 * Returns the number of latent frames in a chunk ({@code chunk_width}).
	 *
	 * @return the number of latent frames in a chunk ({@code chunk_width})
	 */
	public int getChunkFrames() { return chunkFrames; }

	/**
	 * Returns the greatest number of chunks denoised together ({@code window_size}).
	 *
	 * @return the greatest number of chunks denoised together ({@code window_size})
	 */
	public int getWindow() { return window; }

	/**
	 * Returns the denoising steps per chunk ({@code num_steps}).
	 *
	 * @return the denoising steps per chunk ({@code num_steps})
	 */
	public int getSteps() { return steps; }

	/**
	 * Returns the number of tokens a chunk becomes for a latent of the given spatial size.
	 *
	 * @param latentHeight the latent height
	 * @param latentWidth  the latent width
	 * @return the tokens per chunk
	 */
	public int tokensPerChunk(int latentHeight, int latentWidth) {
		return (chunkFrames / patch[0]) * (latentHeight / patch[1]) * (latentWidth / patch[2]);
	}

	/**
	 * Returns the staggered noise schedule for generating the given number of chunks: the
	 * published shifted-square time grid over {@link #getSteps()} steps with a window of
	 * {@link #getWindow()} chunks.
	 *
	 * @param chunks the number of chunks to generate
	 * @return the schedule
	 */
	public ChunkDenoisingSchedule schedule(int chunks) {
		return ChunkDenoisingSchedule.shiftedSquare(chunks, steps, window, shift);
	}

	/**
	 * Returns how many chunks, ending with its own, a chunk at the given denoising step attends
	 * to: the published {@code noise2clean_kvrange} gives 5, 4, 3 and 2 chunks for the four
	 * quarters of the steps (a noisier chunk sees more history) and {@code clean_chunk_kvrange}
	 * gives 1 for a clean chunk, at step {@link #getSteps()}.
	 *
	 * @param step the chunk's denoising step, in {@code [0, steps]}
	 * @return the number of chunks attended
	 * @throws IllegalArgumentException if the step lies outside {@code [0, steps]}
	 */
	public int lookback(int step) {
		if (step < 0 || step > steps) {
			throw new IllegalArgumentException("A denoising step lies in [0, " + steps + "], not " + step);
		}

		if (step == steps) {
			return cleanLookback;
		}

		return noisyLookback[step / (steps / noisyLookback.length)];
	}

	/**
	 * Returns the checkpoint name prefix of a transformer layer.
	 *
	 * @param layer the layer index
	 * @return the prefix, ending with a dot
	 */
	public String layerPrefix(int layer) {
		return "videodit_blocks.layers." + layer + ".";
	}

	/**
	 * Returns the checkpoint key mapping of the denoiser: the published name of every weight it
	 * reads, grouped by part of the model, with the shape it has for this configuration. For
	 * {@link #base4_5B()} these are the 898 tensors of the published checkpoint.
	 *
	 * @return the weight names and shapes
	 */
	public Map<String, TraversalPolicy> checkpointShapes() {
		int d = hiddenSize;
		int kv = queryGroups * headDim;
		Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
		shapes.put("x_embedder.weight", new TraversalPolicy(d, channels, patch[0], patch[1], patch[2]));
		shapes.put("t_embedder.mlp.0.weight", new TraversalPolicy(conditionSize, FREQUENCY_EMBEDDING_SIZE));
		shapes.put("t_embedder.mlp.0.bias", new TraversalPolicy(conditionSize));
		shapes.put("t_embedder.mlp.2.weight", new TraversalPolicy(conditionSize, conditionSize));
		shapes.put("t_embedder.mlp.2.bias", new TraversalPolicy(conditionSize));
		shapes.put("y_embedder.y_proj_xattn.0.weight", new TraversalPolicy(d, captionChannels));
		shapes.put("y_embedder.y_proj_xattn.0.bias", new TraversalPolicy(d));
		shapes.put("y_embedder.y_proj_adaln.0.weight", new TraversalPolicy(conditionSize, captionChannels));
		shapes.put("y_embedder.y_proj_adaln.0.bias", new TraversalPolicy(conditionSize));
		shapes.put("y_embedder.null_caption_embedding", new TraversalPolicy(captionLength, captionChannels));
		shapes.put("rope.bands", new TraversalPolicy(getRopeBands()));

		for (int i = 0; i < layers; i++) {
			String p = layerPrefix(i);
			shapes.put(p + "ada_modulate_layer.proj.0.weight", new TraversalPolicy(2 * d, conditionSize));
			shapes.put(p + "ada_modulate_layer.proj.0.bias", new TraversalPolicy(2 * d));
			shapes.put(p + "self_attention.linear_qkv.layer_norm.weight", new TraversalPolicy(d));
			shapes.put(p + "self_attention.linear_qkv.layer_norm.bias", new TraversalPolicy(d));
			shapes.put(p + "self_attention.linear_qkv.q.weight", new TraversalPolicy(d, d));
			shapes.put(p + "self_attention.linear_qkv.qx.weight", new TraversalPolicy(d, d));
			shapes.put(p + "self_attention.linear_qkv.k.weight", new TraversalPolicy(kv, d));
			shapes.put(p + "self_attention.linear_qkv.v.weight", new TraversalPolicy(kv, d));
			shapes.put(p + "self_attention.linear_kv_xattn.weight", new TraversalPolicy(2 * kv, d));
			shapes.put(p + "self_attention.linear_proj.weight", new TraversalPolicy(d, 2 * d));
			for (String norm : new String[] { "q_layernorm", "k_layernorm", "q_layernorm_xattn", "k_layernorm_xattn" }) {
				shapes.put(p + "self_attention." + norm + ".weight", new TraversalPolicy(headDim));
				shapes.put(p + "self_attention." + norm + ".bias", new TraversalPolicy(headDim));
			}
			shapes.put(p + "self_attn_post_norm.weight", new TraversalPolicy(d));
			shapes.put(p + "self_attn_post_norm.bias", new TraversalPolicy(d));
			shapes.put(p + "mlp.layer_norm.weight", new TraversalPolicy(d));
			shapes.put(p + "mlp.layer_norm.bias", new TraversalPolicy(d));
			shapes.put(p + "mlp.linear_fc1.weight", new TraversalPolicy(ffnHiddenSize, d));
			shapes.put(p + "mlp.linear_fc2.weight", new TraversalPolicy(d, ffnHiddenSize));
			shapes.put(p + "mlp_post_norm.weight", new TraversalPolicy(d));
			shapes.put(p + "mlp_post_norm.bias", new TraversalPolicy(d));
		}

		shapes.put("videodit_blocks.final_layernorm.weight", new TraversalPolicy(d));
		shapes.put("videodit_blocks.final_layernorm.bias", new TraversalPolicy(d));
		shapes.put("final_linear.linear.weight",
				new TraversalPolicy(patch[0] * patch[1] * patch[2] * channels, d));
		return shapes;
	}
}
