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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Model;
import org.almostrealism.model.WeightGroup;
import org.almostrealism.persist.assets.GgmlType;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * A synthetic gpt-oss checkpoint for tests: every tensor of the published checkpoint, under its
 * published name and with its published shape for a given {@link GptOssConfig}, filled with
 * random values. The expert projections are MXFP4 blocks and scales of random byte values, as the
 * published safetensors hold them; tests may {@link #put} replacements for any tensor before
 * {@link #toStateDictionary()}.
 */
public class GptOssSyntheticCheckpoint implements RotationFeatures {
	/** The configuration whose shapes the tensors have. */
	private final GptOssConfig config;

	/** The tensors, by published name. */
	private final Map<String, PackedCollection> tensors;

	/** The generator every random tensor is drawn from. */
	private final Random random;

	/**
	 * Creates a random checkpoint for a configuration, its experts included.
	 *
	 * @param config the configuration
	 * @param seed   the seed of the random values
	 */
	public GptOssSyntheticCheckpoint(GptOssConfig config, long seed) {
		this(config, seed, true);
	}

	/**
	 * Creates a random checkpoint for a configuration. Without random experts, every expert's
	 * MXFP4 blocks and scales are zero, which costs no time on the host for a checkpoint of the
	 * published sizes.
	 *
	 * @param config        the configuration
	 * @param seed          the seed of the random values
	 * @param randomExperts whether the experts' blocks and scales are random bytes
	 */
	public GptOssSyntheticCheckpoint(GptOssConfig config, long seed, boolean randomExperts) {
		this.config = config;
		this.tensors = new HashMap<>();
		this.random = new Random(seed);

		int attention = config.headCount * config.headSize;
		int kv = config.kvHeadCount * config.headSize;
		put("model.embed_tokens.weight", normal(0.0, 0.5, config.vocabSize, config.dim));
		put("model.norm.weight", normal(1.0, 0.1, config.dim));
		put("lm_head.weight", normal(0.0, 0.2, config.vocabSize, config.dim));

		for (int layer = 0; layer < config.layerCount; layer++) {
			String prefix = layerPrefix(layer);
			put(prefix + "input_layernorm.weight", normal(1.0, 0.1, config.dim));
			put(prefix + "post_attention_layernorm.weight", normal(1.0, 0.1, config.dim));
			put(prefix + "self_attn.q_proj.weight", normal(0.0, 0.2, attention, config.dim));
			put(prefix + "self_attn.q_proj.bias", normal(0.0, 0.1, attention));
			put(prefix + "self_attn.k_proj.weight", normal(0.0, 0.2, kv, config.dim));
			put(prefix + "self_attn.k_proj.bias", normal(0.0, 0.1, kv));
			put(prefix + "self_attn.v_proj.weight", normal(0.0, 0.2, kv, config.dim));
			put(prefix + "self_attn.v_proj.bias", normal(0.0, 0.1, kv));
			put(prefix + "self_attn.o_proj.weight", normal(0.0, 0.2, config.dim, attention));
			put(prefix + "self_attn.o_proj.bias", normal(0.0, 0.1, config.dim));
			put(prefix + "self_attn.sinks", normal(0.0, 1.0, config.headCount));
			put(prefix + "mlp.router.weight", normal(0.0, 0.3, config.experts, config.dim));
			put(prefix + "mlp.router.bias", normal(0.0, 0.3, config.experts));

			for (String projection : new String[] {GptOssConfig.GATE_UP_PROJ, GptOssConfig.DOWN_PROJ}) {
				TraversalPolicy shape = config.expertProjectionShape(projection);
				int groups = shape.length(2) / GgmlType.MXFP4.getBlockSize();
				String name = prefix + "mlp.experts." + projection;
				put(name + "_blocks", randomExperts
						? bytes(0, 256, shape.length(0), shape.length(1), groups, GgmlType.MXFP4_BLOCK_BYTES)
						: zero(shape.length(0), shape.length(1), groups, GgmlType.MXFP4_BLOCK_BYTES));
				put(name + "_scales", randomExperts
						? bytes(122, 126, shape.length(0), shape.length(1), groups)
						: zero(shape.length(0), shape.length(1), groups));
				put(name + "_bias", normal(0.0, 0.1, shape.length(0), shape.length(1)));
			}
		}
	}

	/**
	 * Returns the published name prefix of one layer's tensors.
	 *
	 * @param layer the layer index
	 * @return {@code model.layers.<layer>.}
	 */
	public static String layerPrefix(int layer) {
		return "model.layers." + layer + ".";
	}

	/**
	 * Returns the configuration whose shapes the tensors have.
	 *
	 * @return the configuration
	 */
	public GptOssConfig getConfig() {
		return config;
	}

	/**
	 * Returns a tensor by its published name.
	 *
	 * @param name the name
	 * @return the tensor
	 */
	public PackedCollection get(String name) {
		return tensors.get(name);
	}

	/**
	 * Sets a tensor, replacing any tensor of the same name.
	 *
	 * @param name   the published name
	 * @param tensor the tensor
	 */
	public void put(String name, PackedCollection tensor) {
		tensors.put(name, tensor);
	}

	/**
	 * Returns a state dictionary holding every tensor under its published name.
	 *
	 * @return the dictionary, which owns the tensors
	 */
	public StateDictionary toStateDictionary() {
		return new StateDictionary(tensors);
	}

	/**
	 * Returns a model of one decoder layer, {@code gpt_oss_block} of {@code /pdsl/gpt_oss.pdsl}
	 * (the definition the full decoder repeats for every layer), over a layer of a checkpoint of
	 * this configuration. The layer's setup is part of the model's, so compiling the model
	 * decodes its experts. The rotary table is given to the layer as the producer that
	 * {@code rope_freqs} returns in the full decoder, so the layer compiles as it does there.
	 *
	 * <p>The caches are the caller's, as they are the decoder's in the full model: a
	 * {@link #cache(int) cache} of as many rows as the layer attends to, which the caller releases
	 * after the model.</p>
	 *
	 * @param block      the layer's weights, a group of the decoded checkpoint
	 * @param keyCache   the layer's key cache, {@code [rows, heads * head_size]}
	 * @param valueCache the layer's value cache, of the key cache's shape
	 * @param position   the single-element collection holding the current position
	 * @return the uncompiled model, {@code [1, dim]} to {@code [1, dim]}
	 */
	public Model blockModel(WeightGroup block, PackedCollection keyCache, PackedCollection valueCache,
							PackedCollection position) {
		Map<String, Object> args = new HashMap<>();
		args.put("settings", config.toPdslSettings());
		args.put("block", block);
		args.put("rows", keyCache.getShape().length(0));
		args.put("key_cache", keyCache);
		args.put("value_cache", valueCache);
		args.put("rope", computeYarnRopeFreqs(config.seqLen, config.headSize, config.ropeTheta,
				config.ropeFactor, config.ropeOriginalContext, config.ropeBetaFast,
				config.ropeBetaSlow));
		args.put("position", p(position));

		PdslLoader loader = new PdslLoader();
		Model model = new Model(shape(1, config.dim)).addSetup(block);
		model.add(loader.buildLayer(loader.parseResource("/pdsl/gpt_oss.pdsl"),
				"gpt_oss_block", shape(1, config.dim), args));
		return model;
	}

	/**
	 * Returns a zero-filled key or value cache of one layer of this configuration.
	 *
	 * @param rows the number of rows the layer attends to
	 * @return the cache, {@code [rows, heads * head_size]}, which the caller owns
	 */
	public PackedCollection cache(int rows) {
		return new PackedCollection(shape(rows, config.headCount * config.headSize));
	}

	/**
	 * Returns a tensor of normally distributed values.
	 *
	 * @param mean  the mean
	 * @param scale the standard deviation
	 * @param dims  the shape
	 * @return the tensor
	 */
	public PackedCollection normal(double mean, double scale, int... dims) {
		return randn(shape(dims), mean, scale, random).evaluate();
	}

	/**
	 * Returns a tensor of uniformly distributed whole numbers.
	 *
	 * @param min  the smallest value
	 * @param max  one more than the largest value
	 * @param dims the shape
	 * @return the tensor
	 */
	public PackedCollection bytes(int min, int max, int... dims) {
		TraversalPolicy shape = shape(dims);
		return floor(rand(shape, random).multiply(max - min).add(min)).reshape(shape).evaluate();
	}

	/**
	 * Returns a tensor of zeros.
	 *
	 * @param dims the shape
	 * @return the tensor
	 */
	public PackedCollection zero(int... dims) {
		return new PackedCollection(shape(dims));
	}
}
