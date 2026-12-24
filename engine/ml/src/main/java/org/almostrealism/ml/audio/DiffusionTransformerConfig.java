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

package org.almostrealism.ml.audio;

import org.almostrealism.layers.NormalizationType;
import org.almostrealism.ml.AdaptiveLayerNormFeatures;
import org.almostrealism.ml.AttentionVariant;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The complete architectural configuration of a {@link DiffusionTransformer}: the tensor
 * dimensions of the model plus the optional features (conditioning mode, memory tokens, local
 * additive conditioning, timestep feature type) that distinguish one released checkpoint family
 * from another.
 *
 * <p>Instances are immutable; the {@code with...} methods return modified copies so a caller can
 * start from a base configuration and enable features one at a time:</p>
 * <pre>
 * DiffusionTransformerConfig config =
 *     new DiffusionTransformerConfig(256, 1024, 20, 16, 1, 768, 768, "rf_denoiser", latentLen, 257)
 *         .withConditioningMode(ConditioningMode.ADALN)
 *         .withMemoryTokens(64)
 *         .withLocalAddCondDim(257)
 *         .withTimestepEncoding(TimestepEncoding.EXPO);
 * </pre>
 */
public final class DiffusionTransformerConfig {

	/** Number of latent channels in and out. */
	private final int ioChannels;
	/** Transformer embedding dimension. */
	private final int embedDim;
	/** Number of transformer blocks. */
	private final int depth;
	/** Number of attention heads. */
	private final int numHeads;
	/**
	 * Patch size for patchify/unpatchify ({@code 1} = none): each token of the transformer holds this
	 * many consecutive latent positions of every channel. It must divide {@link #audioSeqLen}, and a
	 * size above one excludes the inputs addressed by latent position, the local additive
	 * conditioning and the padding mask.
	 */
	private final int patchSize;
	/** Cross-attention conditioning token dimension ({@code 0} = no cross-attention). */
	private final int condTokenDim;
	/** Global conditioning vector dimension ({@code 0} = none). */
	private final int globalCondDim;
	/** Diffusion objective name (for example {@code rf_denoiser}). */
	private final String diffusionObjective;
	/** Latent sequence length. */
	private final int audioSeqLen;
	/** Cross-attention conditioning sequence length. */
	private final int condSeqLen;
	/** How timestep and global conditioning are injected. */
	private final ConditioningMode conditioningMode;
	/** Number of learned memory/register tokens ({@code 0} = none). */
	private final int numMemoryTokens;
	/** Channel count of the local additive conditioning input ({@code 0} = path absent). */
	private final int localAddCondDim;
	/** How the timestep is turned into Fourier features. */
	private final TimestepEncoding timestepEncoding;

	/** Family of every normalization layer in the transformer blocks. */
	private final NormalizationType normalization;

	/** Whether self-attention takes a per-position padding mask. */
	private final boolean maskPadding;

	/** The attention of the transformer blocks, which also fixes the widths of their projections. */
	private final AttentionVariant attentionVariant;

	/**
	 * Creates a configuration with the default features: prepended conditioning, no memory tokens,
	 * no local additive conditioning and learned timestep features.
	 *
	 * @param ioChannels         number of latent channels in and out
	 * @param embedDim           transformer embedding dimension
	 * @param depth              number of transformer blocks
	 * @param numHeads           number of attention heads
	 * @param patchSize          patch size ({@code 1} = none)
	 * @param condTokenDim       cross-attention token dimension ({@code 0} = none)
	 * @param globalCondDim      global conditioning dimension ({@code 0} = none)
	 * @param diffusionObjective diffusion objective name
	 * @param audioSeqLen        latent sequence length
	 * @param condSeqLen         cross-attention conditioning sequence length
	 */
	public DiffusionTransformerConfig(int ioChannels, int embedDim, int depth, int numHeads,
									  int patchSize, int condTokenDim, int globalCondDim,
									  String diffusionObjective, int audioSeqLen, int condSeqLen) {
		this(ioChannels, embedDim, depth, numHeads, patchSize, condTokenDim, globalCondDim,
				diffusionObjective, audioSeqLen, condSeqLen,
				ConditioningMode.PREPEND, 0, 0, TimestepEncoding.LEARNED, NormalizationType.LAYER, false,
				AttentionVariant.STANDARD);
	}

	/**
	 * Creates a fully specified configuration; the {@code with...} methods route through here.
	 *
	 * @param ioChannels         number of latent channels in and out
	 * @param embedDim           transformer embedding dimension
	 * @param depth              number of transformer blocks
	 * @param numHeads           number of attention heads
	 * @param patchSize          patch size ({@code 1} = none)
	 * @param condTokenDim       cross-attention token dimension ({@code 0} = none)
	 * @param globalCondDim      global conditioning dimension ({@code 0} = none)
	 * @param diffusionObjective diffusion objective name
	 * @param audioSeqLen        latent sequence length
	 * @param condSeqLen         cross-attention conditioning sequence length
	 * @param conditioningMode   how timestep and global conditioning are injected
	 * @param numMemoryTokens    number of learned memory tokens
	 * @param localAddCondDim    channels of the local additive conditioning input
	 * @param timestepEncoding   how the timestep becomes Fourier features
	 * @param normalization      family of the transformer blocks' normalization layers
	 * @param maskPadding        whether self-attention takes a per-position padding mask
	 * @param attentionVariant   the attention of the transformer blocks
	 */
	private DiffusionTransformerConfig(int ioChannels, int embedDim, int depth, int numHeads,
									   int patchSize, int condTokenDim, int globalCondDim,
									   String diffusionObjective, int audioSeqLen, int condSeqLen,
									   ConditioningMode conditioningMode, int numMemoryTokens,
									   int localAddCondDim, TimestepEncoding timestepEncoding,
									   NormalizationType normalization, boolean maskPadding,
									   AttentionVariant attentionVariant) {
		if (ioChannels <= 0 || embedDim <= 0 || depth <= 0 || numHeads <= 0 || patchSize <= 0) {
			throw new IllegalArgumentException("ioChannels, embedDim, depth, numHeads and patchSize must be positive");
		}

		if (embedDim % numHeads != 0) {
			throw new IllegalArgumentException("embedDim " + embedDim + " is not divisible by numHeads " + numHeads);
		}

		if (numMemoryTokens < 0 || localAddCondDim < 0 || condTokenDim < 0 || globalCondDim < 0) {
			throw new IllegalArgumentException("Dimensions and token counts must not be negative");
		}

		if (audioSeqLen <= 0) {
			throw new IllegalArgumentException("audioSeqLen must be positive, was " + audioSeqLen);
		}

		if (audioSeqLen % patchSize != 0) {
			throw new IllegalArgumentException("audioSeqLen " + audioSeqLen
					+ " is not a whole number of patches of " + patchSize);
		}

		if (attentionVariant == AttentionVariant.DIFFERENTIAL) {
			throw new IllegalArgumentException("The diffusion transformer reads no learned differential lambda; "
					+ "use " + AttentionVariant.PAIRED_DIFFERENTIAL + " or " + AttentionVariant.STANDARD);
		}

		if (patchSize > 1 && (localAddCondDim > 0 || maskPadding)) {
			throw new IllegalArgumentException("Local additive conditioning and padding masks address latent "
					+ "positions, and are not supported with patches of " + patchSize + " positions");
		}

		this.ioChannels = ioChannels;
		this.embedDim = embedDim;
		this.depth = depth;
		this.numHeads = numHeads;
		this.patchSize = patchSize;
		this.condTokenDim = condTokenDim;
		this.globalCondDim = globalCondDim;
		this.diffusionObjective = diffusionObjective;
		this.audioSeqLen = audioSeqLen;
		this.condSeqLen = condSeqLen;
		this.conditioningMode = conditioningMode == null ? ConditioningMode.PREPEND : conditioningMode;
		this.numMemoryTokens = numMemoryTokens;
		this.localAddCondDim = localAddCondDim;
		this.timestepEncoding = timestepEncoding == null ? TimestepEncoding.LEARNED : timestepEncoding;
		this.normalization = normalization == null ? NormalizationType.LAYER : normalization;
		this.maskPadding = maskPadding;
		this.attentionVariant = attentionVariant == null ? AttentionVariant.STANDARD : attentionVariant;
	}

	/**
	 * Returns a copy with the given conditioning mode.
	 *
	 * @param mode how timestep and global conditioning are injected
	 * @return the modified configuration
	 */
	public DiffusionTransformerConfig withConditioningMode(ConditioningMode mode) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				mode, numMemoryTokens, localAddCondDim, timestepEncoding, normalization, maskPadding, attentionVariant);
	}

	/**
	 * Returns a copy with the given number of learned memory/register tokens.
	 *
	 * @param count number of memory tokens ({@code 0} disables them)
	 * @return the modified configuration
	 */
	public DiffusionTransformerConfig withMemoryTokens(int count) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				conditioningMode, count, localAddCondDim, timestepEncoding, normalization, maskPadding, attentionVariant);
	}

	/**
	 * Returns a copy with a local additive conditioning input of the given channel count.
	 *
	 * @param dim channels of the per-position conditioning tensor ({@code 0} removes the path)
	 * @return the modified configuration
	 */
	public DiffusionTransformerConfig withLocalAddCondDim(int dim) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				conditioningMode, numMemoryTokens, dim, timestepEncoding, normalization, maskPadding, attentionVariant);
	}

	/**
	 * Returns a copy with the given timestep feature type.
	 *
	 * @param features how the timestep becomes Fourier features
	 * @return the modified configuration
	 */
	public DiffusionTransformerConfig withTimestepEncoding(TimestepEncoding features) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				conditioningMode, numMemoryTokens, localAddCondDim, features, normalization, maskPadding, attentionVariant);
	}

	/**
	 * Returns a copy whose transformer blocks use the given normalization family. With
	 * {@link NormalizationType#RMS} the checkpoint carries only the scale ({@code gamma}) of each
	 * norm and the query/key norms are RMS norms as well.
	 *
	 * @param type family of the normalization layers
	 * @return the modified configuration
	 */
	public DiffusionTransformerConfig withNormalization(NormalizationType type) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				conditioningMode, numMemoryTokens, localAddCondDim, timestepEncoding, type, maskPadding, attentionVariant);
	}

	/**
	 * Returns a copy whose self-attention takes a per-position padding mask over the latent
	 * sequence, exposed by {@link DiffusionTransformer#getPaddingMask()}.
	 *
	 * @param enabled whether the padding mask input is present
	 * @return the modified configuration
	 */
	public DiffusionTransformerConfig withPaddingMask(boolean enabled) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				conditioningMode, numMemoryTokens, localAddCondDim, timestepEncoding, normalization, enabled, attentionVariant);
	}

	/**
	 * Returns a copy whose transformer blocks use the given attention. The variant fixes the widths
	 * of the attention projections the checkpoint must carry: for
	 * {@link AttentionVariant#PAIRED_DIFFERENTIAL} a self-attention {@code to_qkv} of
	 * {@code 5 * embedDim}, a cross-attention {@code to_q} of {@code 2 * embedDim} and a
	 * cross-attention {@code to_kv} of {@code 3 * embedDim}.
	 *
	 * <p>{@link AttentionVariant#DIFFERENTIAL} is rejected: its lambda is learned from weights the
	 * transformer does not read.</p>
	 *
	 * @param variant the attention of the transformer blocks
	 * @return the modified configuration
	 * @throws IllegalArgumentException if {@code variant} is {@link AttentionVariant#DIFFERENTIAL}
	 */
	public DiffusionTransformerConfig withAttentionVariant(AttentionVariant variant) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				conditioningMode, numMemoryTokens, localAddCondDim, timestepEncoding, normalization, maskPadding,
				variant);
	}

	/**
	 * Returns a copy with the given latent and conditioning sequence lengths.
	 *
	 * @param audioSeqLen latent sequence length
	 * @param condSeqLen  cross-attention conditioning sequence length
	 * @return the modified configuration
	 */
	public DiffusionTransformerConfig withSequenceLengths(int audioSeqLen, int condSeqLen) {
		return new DiffusionTransformerConfig(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective, audioSeqLen, condSeqLen,
				conditioningMode, numMemoryTokens, localAddCondDim, timestepEncoding, normalization, maskPadding, attentionVariant);
	}

	/**
	 * Returns the number of latent channels in and out.
	 *
	 * @return the channel count
	 */
	public int getIoChannels() { return ioChannels; }

	/**
	 * Returns the transformer embedding dimension.
	 *
	 * @return the embedding dimension
	 */
	public int getEmbedDim() { return embedDim; }

	/**
	 * Returns the number of transformer blocks.
	 *
	 * @return the depth
	 */
	public int getDepth() { return depth; }

	/**
	 * Returns the number of attention heads.
	 *
	 * @return the head count
	 */
	public int getNumHeads() { return numHeads; }

	/**
	 * Returns the patch size ({@code 1} = none).
	 *
	 * @return the patch size
	 */
	public int getPatchSize() { return patchSize; }

	/**
	 * Returns the cross-attention token dimension ({@code 0} = none).
	 *
	 * @return the conditioning token dimension
	 */
	public int getCondTokenDim() { return condTokenDim; }

	/**
	 * Returns the global conditioning dimension ({@code 0} = none).
	 *
	 * @return the global conditioning dimension
	 */
	public int getGlobalCondDim() { return globalCondDim; }

	/**
	 * Returns the diffusion objective name.
	 *
	 * @return the objective
	 */
	public String getDiffusionObjective() { return diffusionObjective; }

	/**
	 * Returns the latent sequence length.
	 *
	 * @return the audio sequence length
	 */
	public int getAudioSeqLen() { return audioSeqLen; }

	/**
	 * Returns the cross-attention conditioning sequence length.
	 *
	 * @return the conditioning sequence length
	 */
	public int getCondSeqLen() { return condSeqLen; }

	/**
	 * Returns how timestep and global conditioning are injected.
	 *
	 * @return the conditioning mode
	 */
	public ConditioningMode getConditioningMode() { return conditioningMode; }

	/**
	 * Returns the number of learned memory tokens.
	 *
	 * @return the memory token count
	 */
	public int getNumMemoryTokens() { return numMemoryTokens; }

	/**
	 * Returns the channel count of the local additive conditioning input ({@code 0} = absent).
	 *
	 * @return the local conditioning dimension
	 */
	public int getLocalAddCondDim() { return localAddCondDim; }

	/**
	 * Returns how the timestep becomes Fourier features.
	 *
	 * @return the timestep feature type
	 */
	public TimestepEncoding getTimestepEncoding() { return timestepEncoding; }

	/**
	 * Returns the family of the transformer blocks' normalization layers.
	 *
	 * @return the normalization family
	 */
	public NormalizationType getNormalization() { return normalization; }

	/**
	 * Returns whether self-attention takes a per-position padding mask.
	 *
	 * @return true when the padding mask input is present
	 */
	public boolean isPaddingMasked() { return maskPadding; }

	/**
	 * Returns the attention of the transformer blocks.
	 *
	 * @return the attention variant
	 */
	public AttentionVariant getAttentionVariant() { return attentionVariant; }

	/**
	 * Width of the self-attention fused projection, as a multiple of {@code embedDim}: three sections
	 * ({@code Q, K, V}) for standard attention and five for the differential variants.
	 *
	 * @return the number of {@code embedDim}-wide sections of {@code to_qkv}
	 */
	public int getSelfAttentionSections() {
		return attentionVariant == AttentionVariant.STANDARD ? 3 : 5;
	}

	/**
	 * Width of the cross-attention query projection, as a multiple of {@code embedDim}: two query
	 * sections for {@link AttentionVariant#PAIRED_DIFFERENTIAL}, one otherwise.
	 *
	 * @return the number of {@code embedDim}-wide sections of the cross-attention {@code to_q}
	 */
	public int getCrossQuerySections() {
		return attentionVariant == AttentionVariant.PAIRED_DIFFERENTIAL ? 2 : 1;
	}

	/**
	 * Width of the cross-attention context projection, as a multiple of {@code embedDim}: keys and
	 * values, plus a second key section for {@link AttentionVariant#PAIRED_DIFFERENTIAL}.
	 *
	 * @return the number of {@code embedDim}-wide sections of the cross-attention {@code to_kv}
	 */
	public int getCrossContextSections() {
		return attentionVariant == AttentionVariant.PAIRED_DIFFERENTIAL ? 3 : 2;
	}

	/**
	 * The parameters a {@link DiffusionTransformer} with this configuration reads from a checkpoint,
	 * mapped from the checkpoint's own key to the tensor shape it must have: the conditioning
	 * projections, the input and output stages, the rotary frequencies, the memory tokens, the
	 * adaLN embedder and, per block, the norms, the attention projections (whose widths the
	 * {@link #getAttentionVariant() attention variant} fixes), the query/key norms, the feed-forward,
	 * the modulation parameter and the local conditioning embedding. Keys the configuration does
	 * not use are absent. The map is insertion-ordered as listed here.
	 *
	 * <p>The released checkpoints use these names under {@code model.model.} unchanged, so this map is
	 * also the checkpoint key mapping: a state dictionary holding exactly these keys at these shapes is
	 * what the transformer consumes, every key of it.</p>
	 *
	 * @return weight key to shape, for every parameter the transformer consumes
	 */
	public Map<String, int[]> weightShapes() {
		int dim = embedDim;
		int dimHead = embedDim / numHeads;
		boolean crossAttention = condTokenDim > 0 && condSeqLen > 0;
		int modulation = AdaptiveLayerNormFeatures.MODULATION_COMPONENTS * dim;
		String root = "model.model.";
		String transformer = root + "transformer.";

		Map<String, int[]> shapes = new LinkedHashMap<>();
		shapes.put(root + "to_timestep_embed.0.weight", new int[] {dim, DiffusionTransformer.TIMESTEP_FEATURE_DIM});
		shapes.put(root + "to_timestep_embed.0.bias", new int[] {dim});
		shapes.put(root + "to_timestep_embed.2.weight", new int[] {dim, dim});
		shapes.put(root + "to_timestep_embed.2.bias", new int[] {dim});
		if (timestepEncoding == TimestepEncoding.LEARNED) {
			shapes.put(root + "timestep_features.weight", new int[] {DiffusionTransformer.TIMESTEP_FEATURE_DIM / 2, 1});
		}
		if (crossAttention) {
			shapes.put(root + "to_cond_embed.0.weight", new int[] {dim, condTokenDim});
			shapes.put(root + "to_cond_embed.2.weight", new int[] {dim, dim});
		}
		if (globalCondDim > 0) {
			shapes.put(root + "to_global_embed.0.weight", new int[] {dim, globalCondDim});
			shapes.put(root + "to_global_embed.2.weight", new int[] {dim, dim});
		}
		shapes.put(root + "preprocess_conv.weight", new int[] {ioChannels, ioChannels, 1});
		shapes.put(transformer + "project_in.weight", new int[] {dim, ioChannels * patchSize});
		if (numMemoryTokens > 0) {
			shapes.put(transformer + "memory_tokens", new int[] {numMemoryTokens, dim});
		}
		shapes.put(transformer + "rotary_pos_emb.inv_freq", new int[] {dimHead / 4});
		if (conditioningMode == ConditioningMode.ADALN) {
			shapes.put(transformer + "global_cond_embedder.0.weight", new int[] {dim, dim});
			shapes.put(transformer + "global_cond_embedder.0.bias", new int[] {dim});
			shapes.put(transformer + "global_cond_embedder.2.weight", new int[] {modulation, dim});
			shapes.put(transformer + "global_cond_embedder.2.bias", new int[] {modulation});
		}

		for (int i = 0; i < depth; i++) {
			String layer = transformer + "layers." + i + ".";
			putNorm(shapes, layer + "pre_norm");
			shapes.put(layer + "self_attn.to_qkv.weight", new int[] {getSelfAttentionSections() * dim, dim});
			shapes.put(layer + "self_attn.to_out.weight", new int[] {dim, dim});
			putQueryKeyNorms(shapes, layer + "self_attn.");
			if (crossAttention) {
				putNorm(shapes, layer + "cross_attend_norm");
				shapes.put(layer + "cross_attn.to_q.weight", new int[] {getCrossQuerySections() * dim, dim});
				shapes.put(layer + "cross_attn.to_kv.weight", new int[] {getCrossContextSections() * dim, dim});
				shapes.put(layer + "cross_attn.to_out.weight", new int[] {dim, dim});
				putQueryKeyNorms(shapes, layer + "cross_attn.");
			}
			putNorm(shapes, layer + "ff_norm");
			shapes.put(layer + "ff.ff.0.proj.weight", new int[] {8 * dim, dim});
			shapes.put(layer + "ff.ff.0.proj.bias", new int[] {8 * dim});
			shapes.put(layer + "ff.ff.2.weight", new int[] {dim, 4 * dim});
			shapes.put(layer + "ff.ff.2.bias", new int[] {dim});
			if (conditioningMode == ConditioningMode.ADALN) {
				shapes.put(layer + "to_scale_shift_gate", new int[] {modulation});
			}
			if (localAddCondDim > 0) {
				shapes.put(layer + "to_local_embed.0.weight", new int[] {dim, localAddCondDim});
				shapes.put(layer + "to_local_embed.0.bias", new int[] {dim});
				shapes.put(layer + "to_local_embed.2.weight", new int[] {dim, dim});
				shapes.put(layer + "to_local_embed.2.bias", new int[] {dim});
			}
		}

		shapes.put(transformer + "project_out.weight", new int[] {ioChannels * patchSize, dim});
		shapes.put(root + "postprocess_conv.weight", new int[] {ioChannels, ioChannels, 1});
		return shapes;
	}

	/**
	 * Adds the parameters of one of this configuration's block normalizations to a shape map: its
	 * scale ({@code gamma}) over {@code embedDim} features and, for layer normalization, its shift
	 * ({@code beta}).
	 *
	 * @param shapes the map to add to
	 * @param prefix the key prefix of the normalization module
	 */
	private void putNorm(Map<String, int[]> shapes, String prefix) {
		shapes.put(prefix + ".gamma", new int[] {embedDim});
		if (normalization != NormalizationType.RMS) {
			shapes.put(prefix + ".beta", new int[] {embedDim});
		}
	}

	/**
	 * Adds the query and key normalization parameters of one of this configuration's attention
	 * modules to a shape map, over the per-head width: the RMS normalization module stores only
	 * {@code gamma}, the layer normalization module {@code weight} and {@code bias}.
	 *
	 * @param shapes the map to add to
	 * @param prefix the key prefix of the attention module, ending in a dot
	 */
	private void putQueryKeyNorms(Map<String, int[]> shapes, String prefix) {
		int dimHead = embedDim / numHeads;
		for (String norm : new String[] {"q_norm", "k_norm"}) {
			if (normalization == NormalizationType.RMS) {
				shapes.put(prefix + norm + ".gamma", new int[] {dimHead});
			} else {
				shapes.put(prefix + norm + ".weight", new int[] {dimHead});
				shapes.put(prefix + norm + ".bias", new int[] {dimHead});
			}
		}
	}
}
