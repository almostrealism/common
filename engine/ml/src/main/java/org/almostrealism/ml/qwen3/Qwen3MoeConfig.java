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

package org.almostrealism.ml.qwen3;

import com.fasterxml.jackson.databind.JsonNode;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.WeightGroup;

import java.util.Map;

/**
 * Configuration of a Qwen3 mixture-of-experts decoder, computed by {@code /pdsl/qwen3_moe.pdsl}:
 * the text decoder of the Qwen3-Omni models and the Qwen3 MoE language models.
 *
 * <p>Each decoder layer's feed-forward network is a set of {@link #experts} SwiGLU networks, each
 * {@link #hiddenDim} wide, of which a router chooses {@link #expertsPerToken} for each token. The
 * chosen experts' outputs are summed with softmax gates, taken over the chosen experts when
 * {@link #renormalize} is set and over all of them otherwise. The attention's head size is given
 * rather than derived, since these models' attention is wider than their residual stream, and the
 * output projection is a weight of its own ({@code lm_head.weight}).</p>
 *
 * <p>{@link #fromCheckpoint} reads every size from the checkpoint's weights; the router's choice
 * count and gate normalization, the rotary base and the normalization epsilon are not visible in
 * the weights and are given.</p>
 *
 * @see Qwen3
 */
public class Qwen3MoeConfig extends Qwen3Config {

	/** Number of experts in each layer. */
	public final int experts;

	/** Number of experts the router chooses for each token. */
	public final int expertsPerToken;

	/** Whether the gates are a softmax over the chosen experts rather than over all of them. */
	public final boolean renormalize;

	/** Epsilon of every RMS normalization. */
	public final double epsilon;

	/**
	 * Creates a configuration from explicit sizes.
	 *
	 * @param dim             width of the residual stream
	 * @param hiddenDim       width of each expert's hidden layer
	 * @param layerCount      number of decoder layers
	 * @param headCount       number of query heads
	 * @param kvHeadCount     number of key/value heads
	 * @param headSize        size of each attention head
	 * @param vocabSize       vocabulary size
	 * @param seqLen          number of positions the key and value caches hold
	 * @param ropeTheta       base frequency of the rotary embedding
	 * @param experts         number of experts in each layer
	 * @param expertsPerToken number of experts chosen for each token
	 * @param renormalize     whether the gates are normalized over the chosen experts only
	 * @param epsilon         epsilon of every RMS normalization
	 * @throws IllegalArgumentException if a size is not positive, or more experts are chosen than
	 *                                  there are
	 */
	public Qwen3MoeConfig(int dim, int hiddenDim, int layerCount, int headCount, int kvHeadCount,
						  int headSize, int vocabSize, int seqLen, double ropeTheta,
						  int experts, int expertsPerToken, boolean renormalize, double epsilon) {
		super(dim, hiddenDim, layerCount, headCount, kvHeadCount, vocabSize, seqLen,
				false, ropeTheta, headSize);
		if (expertsPerToken <= 0 || expertsPerToken > experts) {
			throw new IllegalArgumentException("Cannot choose " + expertsPerToken + " of "
					+ experts + " experts");
		}

		this.experts = experts;
		this.expertsPerToken = expertsPerToken;
		this.renormalize = renormalize;
		this.epsilon = epsilon;
	}

	/**
	 * Reads a configuration's sizes from a checkpoint whose names are those of a Hugging Face
	 * Qwen3 MoE decoder: {@code model.embed_tokens.weight}, {@code model.layers.<i>.self_attn.*},
	 * {@code model.layers.<i>.mlp.experts.<e>.*} and so on. For a Qwen3-Omni checkpoint these are
	 * the weights of its {@code thinker} group.
	 *
	 * <p>The head size is the length of the last axis of the query normalization weights, and the
	 * head counts are the query and key projections' rows divided by it.</p>
	 *
	 * @param weights         the checkpoint
	 * @param expertsPerToken number of experts chosen for each token
	 * @param renormalize     whether the gates are normalized over the chosen experts only
	 * @param ropeTheta       base frequency of the rotary embedding
	 * @param epsilon         epsilon of every RMS normalization
	 * @param seqLen          number of positions the key and value caches hold
	 * @return the configuration
	 * @throws IllegalArgumentException if a weight the sizes are read from is missing, or the
	 *                                  {@code model.layers} or {@code mlp.experts} group is empty
	 */
	public static Qwen3MoeConfig fromCheckpoint(WeightGroup weights, int expertsPerToken,
												boolean renormalize, double ropeTheta,
												double epsilon, int seqLen) {
		TraversalPolicy embeddings = weights.require("model.embed_tokens.weight").getShape();
		WeightGroup layers = weights.group("model.layers");
		WeightGroup first = layers.group(layers.firstMember("read the decoder sizes from model.layers"));
		WeightGroup experts = first.group("mlp.experts");

		TraversalPolicy queryNorm = first.require("self_attn.q_norm.weight").getShape();
		int headSize = queryNorm.length(queryNorm.getDimensions() - 1);
		int heads = first.require("self_attn.q_proj.weight").getShape().length(0) / headSize;
		int kvHeads = first.require("self_attn.k_proj.weight").getShape().length(0) / headSize;
		int hiddenDim = experts.group(experts.firstMember("read the expert hidden size from mlp.experts"))
				.require("gate_proj.weight").getShape().length(0);

		return new Qwen3MoeConfig(embeddings.length(1), hiddenDim, layers.members().size(),
				heads, kvHeads, headSize, embeddings.length(0), seqLen, ropeTheta,
				experts.members().size(), expertsPerToken, renormalize, epsilon);
	}

	/**
	 * Reads a configuration from a checkpoint's weights, as
	 * {@link #fromCheckpoint(WeightGroup, int, boolean, double, double, int)} does, taking what
	 * the weights do not show from the decoder's section of the checkpoint's {@code config.json}
	 * (the {@code text_config} of a Qwen3-Omni {@code thinker_config}): {@code num_experts_per_tok},
	 * {@code norm_topk_prob}, {@code rope_theta} and {@code rms_norm_eps}.
	 *
	 * @param weights the checkpoint
	 * @param text    the decoder's section of {@code config.json}
	 * @param seqLen  number of positions the key and value caches hold
	 * @return the configuration
	 * @throws IllegalArgumentException if a field is absent or does not have its published JSON type
	 */
	public static Qwen3MoeConfig fromCheckpoint(WeightGroup weights, JsonNode text, int seqLen) {
		return fromCheckpoint(weights, CheckpointJson.integer(text, "num_experts_per_tok"),
				CheckpointJson.bool(text, "norm_topk_prob"), CheckpointJson.number(text, "rope_theta"),
				CheckpointJson.number(text, "rms_norm_eps"), seqLen);
	}

	/**
	 * {@link StateDictionary#stackMembers Lays out} the experts of every decoder layer of a
	 * checkpoint contiguously, so each layer's mixture reads every expert's weight of a name as
	 * one tensor. Without it, a layer's kernels take every expert's tensors as separate arguments,
	 * which a backend with a small limit on kernel arguments (such as Metal) rejects. Groups of the
	 * checkpoint that read the decoder are taken after this.
	 *
	 * @param checkpoint the dictionary that owns the checkpoint's weights
	 * @param prefix     the dotted path of the decoder within the checkpoint, empty or ending in a
	 *                   dot, such as {@code thinker.}
	 */
	public void stackExperts(StateDictionary checkpoint, String prefix) {
		for (int layer = 0; layer < layerCount; layer++) {
			checkpoint.stackMembers(prefix + "model.layers." + layer + ".mlp.experts");
		}
	}

	/**
	 * Returns {@code qwen3_moe}, the model that computes a mixture-of-experts decoder.
	 *
	 * @param weights the checkpoint
	 * @return {@code qwen3_moe}
	 */
	@Override
	public String pdslModel(WeightGroup weights) {
		return "qwen3_moe";
	}

	/**
	 * Returns the {@link Qwen3Config#toPdslSettings() Qwen3 entries} together with
	 * {@code head_size}, {@code experts}, {@code experts_per_token}, {@code renormalize} and
	 * {@code epsilon}.
	 *
	 * @return a mutable map from PDSL entry name to value
	 */
	@Override
	public Map<String, Object> toPdslSettings() {
		Map<String, Object> settings = super.toPdslSettings();
		settings.put("head_size", headSize);
		settings.put("experts", experts);
		settings.put("experts_per_token", expertsPerToken);
		settings.put("renormalize", renormalize);
		settings.put("epsilon", epsilon);
		return settings;
	}

	@Override
	public String toString() {
		return String.format("Qwen3MoeConfig{dim=%d, expertHiddenDim=%d, layers=%d, heads=%d/%d,"
						+ " headSize=%d, vocab=%d, seqLen=%d, experts=%d, perToken=%d,"
						+ " renormalize=%b, ropeTheta=%.0f}",
				dim, hiddenDim, layerCount, headCount, kvHeadCount, headSize, vocabSize, seqLen,
				experts, expertsPerToken, renormalize, ropeTheta);
	}
}
