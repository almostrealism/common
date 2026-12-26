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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.ml.AdaptiveLayerNormFeatures;
import org.almostrealism.ml.AttentionVariant;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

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

	/**
	 * Prefix of the key of every parameter the released checkpoints hold for the transformer. The
	 * reference code names the transformer's modules relative to it (as in
	 * {@code transformer.layers.0.self_attn.to_qkv}), so it is also the prefix to give
	 * {@link org.almostrealism.ml.AdapterCheckpoint#applyTo} for an adapter of the transformer.
	 */
	public static final String KEY_ROOT = "model.model.";

	/** Prefix of the keys of the transformer stack's parameters. */
	static final String TRANSFORMER_KEY = KEY_ROOT + "transformer.";

	/** Keys of the timestep-embedding MLP: first weight and bias, then second weight and bias. */
	static final List<String> TIMESTEP_EMBED_KEYS = mlpKeys(KEY_ROOT + "to_timestep_embed.", true);

	/** Key of the learned timestep Fourier frequency matrix ({@link TimestepEncoding#LEARNED}). */
	static final String TIMESTEP_FEATURES_KEY = KEY_ROOT + "timestep_features.weight";

	/** Keys of the cross-attention conditioning MLP's two weights, which have no biases. */
	static final List<String> COND_EMBED_KEYS = mlpKeys(KEY_ROOT + "to_cond_embed.", false);

	/** Keys of the global conditioning MLP's two weights, which have no biases. */
	static final List<String> GLOBAL_EMBED_KEYS = mlpKeys(KEY_ROOT + "to_global_embed.", false);

	/** Keys of the adaLN global conditioning embedder ({@link ConditioningMode#ADALN}), with biases. */
	static final List<String> GLOBAL_COND_EMBEDDER_KEYS = mlpKeys(TRANSFORMER_KEY + "global_cond_embedder.", true);

	/** Key of the input convolution. */
	static final String PREPROCESS_CONV_KEY = KEY_ROOT + "preprocess_conv.weight";

	/** Key of the input projection into the transformer width. */
	static final String PROJECT_IN_KEY = TRANSFORMER_KEY + "project_in.weight";

	/** Key of the learned memory tokens. */
	static final String MEMORY_TOKENS_KEY = TRANSFORMER_KEY + "memory_tokens";

	/** Key of the rotary inverse frequencies. */
	static final String ROTARY_INV_FREQ_KEY = TRANSFORMER_KEY + "rotary_pos_emb.inv_freq";

	/** Key of the output projection out of the transformer width. */
	static final String PROJECT_OUT_KEY = TRANSFORMER_KEY + "project_out.weight";

	/** Key of the output convolution. */
	static final String POSTPROCESS_CONV_KEY = KEY_ROOT + "postprocess_conv.weight";

	/** Name, within a block, of the normalization before the self-attention. */
	static final String PRE_NORM = "pre_norm";

	/** Name, within a block, of the self-attention module, ending in a dot. */
	static final String SELF_ATTN = "self_attn.";

	/** Name, within a block, of the normalization before the cross-attention. */
	static final String CROSS_ATTEND_NORM = "cross_attend_norm";

	/** Name, within a block, of the cross-attention module, ending in a dot. */
	static final String CROSS_ATTN = "cross_attn.";

	/** Name, within a block, of the normalization before the feed-forward. */
	static final String FF_NORM = "ff_norm";

	/** Name, within an attention module, of the fused self-attention projection. */
	static final String TO_QKV = "to_qkv.weight";

	/** Name, within an attention module, of the cross-attention query projection. */
	static final String TO_Q = "to_q.weight";

	/** Name, within an attention module, of the cross-attention context projection. */
	static final String TO_KV = "to_kv.weight";

	/** Name, within an attention module, of the output projection. */
	static final String TO_OUT = "to_out.weight";

	/** Name, within an attention module, of the query normalization. */
	static final String Q_NORM = "q_norm";

	/** Name, within an attention module, of the key normalization. */
	static final String K_NORM = "k_norm";

	/** Names, within a block, of the feed-forward's input weight and bias, then output weight and bias. */
	static final List<String> FF_KEYS =
			List.of("ff.ff.0.proj.weight", "ff.ff.0.proj.bias", "ff.ff.2.weight", "ff.ff.2.bias");

	/** Name, within a block, of the adaLN scale/shift/gate parameter ({@link ConditioningMode#ADALN}). */
	static final String SCALE_SHIFT_GATE = "to_scale_shift_gate";

	/** Names, within a block, of the local conditioning MLP's weights and biases. */
	static final List<String> LOCAL_EMBED_KEYS = mlpKeys("to_local_embed.", true);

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
	 * The weight manifest ({@link #weightShapes()}), built the first time it is requested. The
	 * configuration is immutable, so the manifest is built once rather than for every weight read.
	 */
	private Map<String, TraversalPolicy> weightShapes;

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
	 * @return weight key to shape, for every parameter the transformer consumes; unmodifiable
	 */
	public Map<String, TraversalPolicy> weightShapes() {
		if (weightShapes == null) {
			weightShapes = Collections.unmodifiableMap(buildWeightShapes());
		}

		return weightShapes;
	}

	/**
	 * Builds the weight manifest that {@link #weightShapes()} returns.
	 *
	 * @return weight key to shape, insertion-ordered
	 */
	private Map<String, TraversalPolicy> buildWeightShapes() {
		int dim = embedDim;
		int dimHead = embedDim / numHeads;
		boolean crossAttention = condTokenDim > 0 && condSeqLen > 0;
		int modulation = AdaptiveLayerNormFeatures.MODULATION_COMPONENTS * dim;

		Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
		putMlp(shapes, TIMESTEP_EMBED_KEYS, DiffusionTransformer.TIMESTEP_FEATURE_DIM, dim, dim);
		if (timestepEncoding == TimestepEncoding.LEARNED) {
			shapes.put(TIMESTEP_FEATURES_KEY, new TraversalPolicy(DiffusionTransformer.TIMESTEP_FEATURE_DIM / 2, 1));
		}
		if (crossAttention) {
			putMlp(shapes, COND_EMBED_KEYS, condTokenDim, dim, dim);
		}
		if (globalCondDim > 0) {
			putMlp(shapes, GLOBAL_EMBED_KEYS, globalCondDim, dim, dim);
		}
		shapes.put(PREPROCESS_CONV_KEY, new TraversalPolicy(ioChannels, ioChannels, 1));
		shapes.put(PROJECT_IN_KEY, new TraversalPolicy(dim, ioChannels * patchSize));
		if (numMemoryTokens > 0) {
			shapes.put(MEMORY_TOKENS_KEY, new TraversalPolicy(numMemoryTokens, dim));
		}
		shapes.put(ROTARY_INV_FREQ_KEY, new TraversalPolicy(dimHead / 4));
		if (conditioningMode == ConditioningMode.ADALN) {
			putMlp(shapes, GLOBAL_COND_EMBEDDER_KEYS, dim, dim, modulation);
		}

		for (int i = 0; i < depth; i++) {
			putNorm(shapes, layerKey(i, PRE_NORM));
			shapes.put(layerKey(i, SELF_ATTN + TO_QKV),
					new TraversalPolicy(attentionVariant.getSelfAttentionSections() * dim, dim));
			shapes.put(layerKey(i, SELF_ATTN + TO_OUT), new TraversalPolicy(dim, dim));
			putQueryKeyNorms(shapes, layerKey(i, SELF_ATTN));
			if (crossAttention) {
				putCrossAttention(shapes, i);
			}
			putNorm(shapes, layerKey(i, FF_NORM));
			shapes.put(layerKey(i, FF_KEYS.get(0)), new TraversalPolicy(8 * dim, dim));
			shapes.put(layerKey(i, FF_KEYS.get(1)), new TraversalPolicy(8 * dim));
			shapes.put(layerKey(i, FF_KEYS.get(2)), new TraversalPolicy(dim, 4 * dim));
			shapes.put(layerKey(i, FF_KEYS.get(3)), new TraversalPolicy(dim));
			if (conditioningMode == ConditioningMode.ADALN) {
				shapes.put(layerKey(i, SCALE_SHIFT_GATE), new TraversalPolicy(modulation));
			}
			if (localAddCondDim > 0) {
				putMlp(shapes, layerKeys(i, LOCAL_EMBED_KEYS), localAddCondDim, dim, dim);
			}
		}

		shapes.put(PROJECT_OUT_KEY, new TraversalPolicy(ioChannels * patchSize, dim));
		shapes.put(POSTPROCESS_CONV_KEY, new TraversalPolicy(ioChannels, ioChannels, 1));
		return shapes;
	}

	/**
	 * The key of a parameter of one transformer block.
	 *
	 * @param layer the block index
	 * @param name  the parameter's name within the block, such as {@link #PRE_NORM} or
	 *              {@code SELF_ATTN + TO_QKV}
	 * @return the checkpoint key
	 */
	static String layerKey(int layer, String name) {
		return TRANSFORMER_KEY + "layers." + layer + "." + name;
	}

	/**
	 * The keys of several parameters of one transformer block, in the order of their names.
	 *
	 * @param layer the block index
	 * @param names the parameters' names within the block
	 * @return the checkpoint keys
	 */
	static List<String> layerKeys(int layer, List<String> names) {
		return names.stream().map(name -> layerKey(layer, name)).collect(Collectors.toUnmodifiableList());
	}

	/**
	 * The key of the scale ({@code gamma}) of a block normalization, which every normalization family
	 * carries.
	 *
	 * @param prefix the key of the normalization module
	 * @return the key of its scale
	 */
	String normScaleKey(String prefix) {
		return prefix + ".gamma";
	}

	/**
	 * The key of the shift ({@code beta}) of a block normalization, which only layer normalization
	 * carries.
	 *
	 * @param prefix the key of the normalization module
	 * @return the key of its shift, or {@code null} under RMS normalization
	 */
	String normShiftKey(String prefix) {
		return normalization == NormalizationType.RMS ? null : prefix + ".beta";
	}

	/**
	 * The key of the scale of a query/key normalization, which the RMS normalization module stores
	 * as {@code gamma} and the layer normalization module as {@code weight}.
	 *
	 * @param prefix the key of the normalization module
	 * @return the key of its scale
	 */
	String queryKeyNormScaleKey(String prefix) {
		return prefix + (normalization == NormalizationType.RMS ? ".gamma" : ".weight");
	}

	/**
	 * The key of the shift of a query/key normalization, which only the layer normalization module
	 * carries, as {@code bias}.
	 *
	 * @param prefix the key of the normalization module
	 * @return the key of its shift, or {@code null} under RMS normalization
	 */
	String queryKeyNormShiftKey(String prefix) {
		return normalization == NormalizationType.RMS ? null : prefix + ".bias";
	}

	/**
	 * Adds the parameters of a two-layer MLP to a shape map: its first weight {@code [hidden, in]}, then
	 * its second weight {@code [out, hidden]}, each followed by its bias when {@code keys} names one.
	 *
	 * @param shapes the map to add to
	 * @param keys   the MLP's keys as {@link #mlpKeys} lists them
	 * @param in     input features
	 * @param hidden hidden features
	 * @param out    output features
	 */
	private static void putMlp(Map<String, TraversalPolicy> shapes, List<String> keys, int in, int hidden, int out) {
		boolean biases = keys.size() == 4;
		shapes.put(keys.get(0), new TraversalPolicy(hidden, in));
		if (biases) shapes.put(keys.get(1), new TraversalPolicy(hidden));
		shapes.put(keys.get(biases ? 2 : 1), new TraversalPolicy(out, hidden));
		if (biases) shapes.put(keys.get(3), new TraversalPolicy(out));
	}

	/**
	 * The keys of a two-layer MLP module whose layers sit at indices 0 and 2 (index 1 being its
	 * activation): the first weight and, with {@code biases}, its bias, then the second weight and bias.
	 *
	 * @param prefix the key of the module, ending in a dot
	 * @param biases whether the layers carry biases
	 * @return the keys
	 */
	private static List<String> mlpKeys(String prefix, boolean biases) {
		return biases
				? List.of(prefix + "0.weight", prefix + "0.bias", prefix + "2.weight", prefix + "2.bias")
				: List.of(prefix + "0.weight", prefix + "2.weight");
	}

	/**
	 * Adds the parameters of one of this configuration's block normalizations to a shape map: its
	 * scale ({@code gamma}) over {@code embedDim} features and, for layer normalization, its shift
	 * ({@code beta}).
	 *
	 * @param shapes the map to add to
	 * @param prefix the key prefix of the normalization module
	 */
	private void putNorm(Map<String, TraversalPolicy> shapes, String prefix) {
		shapes.put(normScaleKey(prefix), new TraversalPolicy(embedDim));
		String shift = normShiftKey(prefix);
		if (shift != null) {
			shapes.put(shift, new TraversalPolicy(embedDim));
		}
	}

	/**
	 * The keys of the cross-attention parameters of one transformer block under this configuration's
	 * normalization family and attention variant, whether or not the configuration enables
	 * cross-attention. A model whose cross-attention is disabled uses these to accept a checkpoint
	 * that carries them.
	 *
	 * @param layer the block index
	 * @return the block's cross-attention keys, in manifest order
	 */
	Set<String> crossAttentionKeys(int layer) {
		Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
		putCrossAttention(shapes, layer);
		return Collections.unmodifiableSet(shapes.keySet());
	}

	/**
	 * Adds the cross-attention parameters of one transformer block to a shape map: the normalization
	 * before it, the query, context and output projections (whose widths the attention variant fixes)
	 * and the query/key norms.
	 *
	 * @param shapes the map to add to
	 * @param layer  the block index
	 */
	private void putCrossAttention(Map<String, TraversalPolicy> shapes, int layer) {
		int dim = embedDim;
		putNorm(shapes, layerKey(layer, CROSS_ATTEND_NORM));
		shapes.put(layerKey(layer, CROSS_ATTN + TO_Q),
				new TraversalPolicy(attentionVariant.getCrossQuerySections() * dim, dim));
		shapes.put(layerKey(layer, CROSS_ATTN + TO_KV),
				new TraversalPolicy(attentionVariant.getCrossContextSections() * dim, dim));
		shapes.put(layerKey(layer, CROSS_ATTN + TO_OUT), new TraversalPolicy(dim, dim));
		putQueryKeyNorms(shapes, layerKey(layer, CROSS_ATTN));
	}

	/**
	 * Adds the query and key normalization parameters of one of this configuration's attention
	 * modules to a shape map, over the per-head width: the RMS normalization module stores only
	 * {@code gamma}, the layer normalization module {@code weight} and {@code bias}.
	 *
	 * @param shapes the map to add to
	 * @param prefix the key prefix of the attention module, ending in a dot
	 */
	private void putQueryKeyNorms(Map<String, TraversalPolicy> shapes, String prefix) {
		int dimHead = embedDim / numHeads;
		for (String norm : List.of(Q_NORM, K_NORM)) {
			shapes.put(queryKeyNormScaleKey(prefix + norm), new TraversalPolicy(dimHead));
			String shift = queryKeyNormShiftKey(prefix + norm);
			if (shift != null) {
				shapes.put(shift, new TraversalPolicy(dimHead));
			}
		}
	}
}
