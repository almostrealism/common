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

package org.almostrealism.ml.gptoss;

import com.fasterxml.jackson.databind.JsonNode;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.ml.CheckpointJson;
import org.almostrealism.ml.TransformerConfig;

import java.util.List;
import java.util.Map;

/**
 * Configuration of a gpt-oss decoder, computed by {@code /pdsl/gpt_oss.pdsl}.
 *
 * <p>The decoder's layers alternate between attention over a sliding window of the last
 * {@link #slidingWindow} tokens and attention over the whole sequence, starting with a sliding
 * layer; the PDSL model iterates over the layers in pairs, so the layer count must be even and the
 * alternation strict. Every attention head has a learned sink logit. Each layer's feed-forward
 * stage is a mixture of {@link #experts} clamped SwiGLU experts, {@link #expertsPerToken} of which
 * a router with a bias chooses for each token, gated by the softmax over the chosen logits.</p>
 *
 * <p>The rotary embedding is extended with YaRN: {@link #ropeFactor},
 * {@link #ropeOriginalContext}, {@link #ropeBetaFast} and {@link #ropeBetaSlow} are the
 * published {@code rope_scaling} fields.</p>
 *
 * <p>{@link #swigluAlpha}, the slope of the sigmoid in the expert's gate, is not a field of the
 * published {@code config.json}; the published reference implementation fixes it at
 * {@link #SWIGLU_ALPHA}.</p>
 */
public class GptOssConfig extends TransformerConfig {
	/** The sigmoid slope of the published expert gate, {@code glu = gate * sigmoid(1.702 * gate)}. */
	public static final double SWIGLU_ALPHA = 1.702;

	/** The {@code layer_types} entry of a sliding-window attention layer. */
	public static final String SLIDING_ATTENTION = "sliding_attention";

	/** The {@code layer_types} entry of a full attention layer. */
	public static final String FULL_ATTENTION = "full_attention";

	/** The published name of each expert's fused gate and up projection. */
	public static final String GATE_UP_PROJ = "gate_up_proj";

	/** The published name of each expert's down projection. */
	public static final String DOWN_PROJ = "down_proj";

	/** Number of tokens a sliding-window layer attends to, the current one included. */
	public final int slidingWindow;

	/** Number of experts in each layer. */
	public final int experts;

	/** Number of experts the router chooses for each token. */
	public final int expertsPerToken;

	/** Slope of the sigmoid in each expert's gate. */
	public final double swigluAlpha;

	/** Bound of each expert's clamped gate and up projections. */
	public final double swigluLimit;

	/** Epsilon of every RMS normalization. */
	public final double epsilon;

	/** Base frequency of the rotary embedding. */
	public final double ropeTheta;

	/** YaRN's context extension factor. */
	public final double ropeFactor;

	/** The context length the rotary frequencies were trained for before extension. */
	public final int ropeOriginalContext;

	/** YaRN's rotation count above which a frequency is kept unscaled. */
	public final double ropeBetaFast;

	/** YaRN's rotation count below which a frequency is fully interpolated. */
	public final double ropeBetaSlow;

	/**
	 * Creates a configuration from explicit sizes.
	 *
	 * @param dim                 width of the residual stream
	 * @param hiddenDim           width of each expert's hidden layer
	 * @param layerCount          number of decoder layers; even, alternating sliding and full
	 * @param headCount           number of query heads
	 * @param kvHeadCount         number of key/value heads
	 * @param headSize            size of each attention head
	 * @param vocabSize           vocabulary size
	 * @param seqLen              number of positions the full-attention caches hold
	 * @param slidingWindow       number of tokens a sliding-window layer attends to
	 * @param experts             number of experts in each layer
	 * @param expertsPerToken     number of experts chosen for each token
	 * @param swigluAlpha         slope of the sigmoid in each expert's gate
	 * @param swigluLimit         bound of each expert's clamped projections
	 * @param epsilon             epsilon of every RMS normalization
	 * @param ropeTheta           base frequency of the rotary embedding
	 * @param ropeFactor          YaRN's context extension factor
	 * @param ropeOriginalContext the context length before extension
	 * @param ropeBetaFast        YaRN's fast boundary, in rotations
	 * @param ropeBetaSlow        YaRN's slow boundary, in rotations
	 * @throws IllegalArgumentException if a size is not positive, the layer count is odd, or more
	 *                                  experts are chosen than there are
	 */
	public GptOssConfig(int dim, int hiddenDim, int layerCount, int headCount, int kvHeadCount,
						int headSize, int vocabSize, int seqLen, int slidingWindow,
						int experts, int expertsPerToken, double swigluAlpha, double swigluLimit,
						double epsilon, double ropeTheta, double ropeFactor, int ropeOriginalContext,
						double ropeBetaFast, double ropeBetaSlow) {
		super(dim, hiddenDim, layerCount, headCount, kvHeadCount, vocabSize, seqLen, false, headSize);
		if (layerCount % 2 != 0) {
			throw new IllegalArgumentException("gpt-oss layers alternate sliding and full attention"
					+ " in pairs, so the layer count must be even, not " + layerCount);
		}

		if (slidingWindow <= 0) {
			throw new IllegalArgumentException("The sliding window must be positive, not " + slidingWindow);
		}

		requireExpertChoice(expertsPerToken, experts);
		this.slidingWindow = slidingWindow;
		this.experts = experts;
		this.expertsPerToken = expertsPerToken;
		this.swigluAlpha = swigluAlpha;
		this.swigluLimit = swigluLimit;
		this.epsilon = epsilon;
		this.ropeTheta = ropeTheta;
		this.ropeFactor = ropeFactor;
		this.ropeOriginalContext = ropeOriginalContext;
		this.ropeBetaFast = ropeBetaFast;
		this.ropeBetaSlow = ropeBetaSlow;
	}

	/**
	 * Reads a configuration from a published gpt-oss {@code config.json}: {@code hidden_size},
	 * {@code intermediate_size}, {@code num_hidden_layers}, {@code num_attention_heads},
	 * {@code num_key_value_heads}, {@code head_dim}, {@code vocab_size}, {@code sliding_window},
	 * {@code layer_types}, {@code num_local_experts}, {@code num_experts_per_tok},
	 * {@code swiglu_limit}, {@code rms_norm_eps}, {@code rope_theta} and the {@code yarn}
	 * {@code rope_scaling} section. The expert gate's sigmoid slope is {@link #SWIGLU_ALPHA}.
	 *
	 * <p>YaRN's {@code truncate} option, which rounds the bounds of its frequency ramp to whole
	 * pairs, is published as {@code false} and is not computed here. YaRN rounds them when the option
	 * is absent, so a section that sets it or omits it is rejected rather than read as the unrounded
	 * frequencies.</p>
	 *
	 * @param config the parsed {@code config.json}
	 * @param seqLen number of positions the full-attention caches hold
	 * @return the configuration
	 * @throws IllegalArgumentException if a field is absent or has the wrong JSON type, the rotary
	 *                                  scaling is not {@code yarn} or sets {@code truncate}, or
	 *                                  {@code layer_types} does not alternate strictly, starting
	 *                                  with a sliding layer
	 */
	public static GptOssConfig fromCheckpoint(JsonNode config, int seqLen) {
		int layers = CheckpointJson.integer(config, "num_hidden_layers");
		requireAlternating(CheckpointJson.texts(config, "layer_types"), layers);

		JsonNode rope = CheckpointJson.object(config, "rope_scaling");
		String ropeType = CheckpointJson.text(rope, "rope_type");
		if (!"yarn".equals(ropeType)) {
			throw new IllegalArgumentException("gpt-oss rotary scaling is yarn, not " + ropeType);
		}

		if (CheckpointJson.bool(rope, "truncate")) {
			throw new IllegalArgumentException("gpt-oss computes YaRN with unrounded ramp bounds,"
					+ " but rope_scaling sets truncate");
		}

		return new GptOssConfig(CheckpointJson.integer(config, "hidden_size"),
				CheckpointJson.integer(config, "intermediate_size"), layers,
				CheckpointJson.integer(config, "num_attention_heads"),
				CheckpointJson.integer(config, "num_key_value_heads"),
				CheckpointJson.integer(config, "head_dim"),
				CheckpointJson.integer(config, "vocab_size"), seqLen,
				CheckpointJson.integer(config, "sliding_window"),
				CheckpointJson.integer(config, "num_local_experts"),
				CheckpointJson.integer(config, "num_experts_per_tok"), SWIGLU_ALPHA,
				CheckpointJson.number(config, "swiglu_limit"),
				CheckpointJson.number(config, "rms_norm_eps"),
				CheckpointJson.number(config, "rope_theta"),
				CheckpointJson.number(rope, "factor"),
				CheckpointJson.integer(rope, "original_max_position_embeddings"),
				CheckpointJson.number(rope, "beta_fast"),
				CheckpointJson.number(rope, "beta_slow"));
	}

	/**
	 * Requires the published layer types to be the alternation the PDSL model computes: one entry
	 * per layer, {@link #SLIDING_ATTENTION} at every even index and {@link #FULL_ATTENTION} at
	 * every odd one.
	 *
	 * @param layerTypes the {@code layer_types} entries
	 * @param layers     the number of layers
	 * @throws IllegalArgumentException if the entries are not that alternation
	 */
	static void requireAlternating(List<String> layerTypes, int layers) {
		if (layerTypes.size() != layers) {
			throw new IllegalArgumentException(layerTypes.size() + " layer types for " + layers + " layers");
		}

		for (int i = 0; i < layers; i++) {
			String expected = i % 2 == 0 ? SLIDING_ATTENTION : FULL_ATTENTION;
			if (!expected.equals(layerTypes.get(i))) {
				throw new IllegalArgumentException("Layer " + i + " is " + layerTypes.get(i)
						+ ", but gpt_oss.pdsl computes " + expected + " there");
			}
		}
	}

	/**
	 * Returns the decoded shape of one of a layer's stacked expert projections, in the published
	 * {@code [experts, out, in]} layout: the fused gate and up projection produces both halves of
	 * every expert's hidden layer, interleaved, and the down projection returns to the residual
	 * stream.
	 *
	 * @param projection {@link #GATE_UP_PROJ} or {@link #DOWN_PROJ}
	 * @return {@code [experts, 2 * hiddenDim, dim]} or {@code [experts, dim, hiddenDim]}
	 * @throws IllegalArgumentException if {@code projection} is neither
	 */
	public TraversalPolicy expertProjectionShape(String projection) {
		if (GATE_UP_PROJ.equals(projection)) {
			return new TraversalPolicy(experts, 2 * hiddenDim, dim);
		} else if (DOWN_PROJ.equals(projection)) {
			return new TraversalPolicy(experts, dim, hiddenDim);
		}

		throw new IllegalArgumentException("gpt-oss experts have no projection " + projection);
	}

	/**
	 * Returns the number of key/value cache rows of a sliding-window layer: the window, or the
	 * sequence length when that is shorter.
	 *
	 * @return {@code min(slidingWindow, seqLen)}
	 */
	public int getSlidingRows() {
		return Math.min(slidingWindow, seqLen);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A gpt-oss layer's caches hold its own number of rows: {@link #getSlidingRows()} for a
	 * sliding-window layer and {@link #seqLen} for a full-attention layer. The caches of every layer
	 * are stacked one after another in layer order, so each pair of layers, a sliding layer and
	 * then a full one, takes {@code slidingRows + seqLen} rows, and {@code gpt_oss.pdsl} gives each
	 * layer its {@code range(...)} of them. The width is that of the projected keys,
	 * {@code headCount * headSize}.</p>
	 *
	 * @return {@code [layerCount / 2 * (slidingRows + seqLen), headCount * headSize]}
	 */
	@Override
	public TraversalPolicy keyValueCacheShape() {
		return new TraversalPolicy(layerCount / 2 * (getSlidingRows() + seqLen), headCount * headSize);
	}

	/**
	 * Returns the {@link TransformerConfig#toPdslSettings() transformer entries} together with
	 * {@code sliding_rows}, {@code experts}, {@code experts_per_token},
	 * {@code swiglu_alpha}, {@code swiglu_limit}, {@code epsilon} and the rotary settings
	 * {@code rope_theta}, {@code rope_factor}, {@code rope_original_context},
	 * {@code rope_beta_fast} and {@code rope_beta_slow}.
	 *
	 * @return a mutable map from PDSL entry name to value
	 */
	@Override
	public Map<String, Object> toPdslSettings() {
		Map<String, Object> settings = super.toPdslSettings();
		settings.put("sliding_rows", getSlidingRows());
		settings.put("experts", experts);
		settings.put("experts_per_token", expertsPerToken);
		settings.put("swiglu_alpha", swigluAlpha);
		settings.put("swiglu_limit", swigluLimit);
		settings.put("epsilon", epsilon);
		settings.put("rope_theta", ropeTheta);
		settings.put("rope_factor", ropeFactor);
		settings.put("rope_original_context", ropeOriginalContext);
		settings.put("rope_beta_fast", ropeBetaFast);
		settings.put("rope_beta_slow", ropeBetaSlow);
		return settings;
	}

	@Override
	public String toString() {
		return String.format("GptOssConfig{dim=%d, expertHiddenDim=%d, layers=%d, heads=%d/%d,"
						+ " headSize=%d, vocab=%d, seqLen=%d, window=%d, experts=%d, perToken=%d}",
				dim, hiddenDim, layerCount, headCount, kvHeadCount, headSize, vocabSize, seqLen,
				slidingWindow, experts, expertsPerToken);
	}
}
