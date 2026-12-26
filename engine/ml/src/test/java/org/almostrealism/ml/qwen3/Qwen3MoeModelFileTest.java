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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Checks {@code /pdsl/qwen3_moe.pdsl} and {@link Qwen3MoeConfig}.
 *
 * <p>The model file is checked against {@code /pdsl/qwen3.pdsl} through an identity: when every
 * expert of a layer holds that layer's dense feed-forward weights and the gates are normalized over
 * the chosen experts, the mixture is the dense network whichever experts the router chooses, so the
 * two model files must give the same logits. Everything the mixture-of-experts file adds around the
 * mixture is exercised by that comparison: iterating the layers, binding each layer's attention,
 * router and expert group by checkpoint path, giving each layer its own caches, the rotary table,
 * the final RMSNorm and the separate output projection, which here holds the embedding table so the
 * dense file's tied projection agrees with it. The routing and gating themselves are checked against
 * a host computation in {@code MixturePrimitivesTest}.</p>
 */
public class Qwen3MoeModelFileTest extends TestSuiteBase {

	/** Number of token positions each model is run for. */
	private static final int STEPS = 4;

	/** Number of experts in each layer of the synthetic checkpoint. */
	private static final int EXPERTS = 4;

	/**
	 * A small dense configuration with grouped-query attention, whose head size is the stream
	 * width divided by the head count, as {@code qwen3.pdsl} requires.
	 *
	 * @return the configuration
	 */
	private static Qwen3Config denseConfig() {
		return new Qwen3Config(64, 96, 2, 4, 2, 100, 16, true, 1000000.0);
	}

	/**
	 * The mixture-of-experts configuration with the sizes of {@link #denseConfig()}, choosing two of
	 * {@link #EXPERTS} experts with renormalized gates.
	 *
	 * @param dense the dense configuration
	 * @return the configuration
	 */
	private static Qwen3MoeConfig mixtureConfig(Qwen3Config dense) {
		return new Qwen3MoeConfig(dense.dim, dense.hiddenDim, dense.layerCount, dense.headCount,
				dense.kvHeadCount, dense.headSize, dense.vocabSize, dense.seqLen, dense.ropeTheta,
				EXPERTS, 2, true, 1e-6);
	}

	/** Experts that all equal the dense network make qwen3_moe.pdsl compute what qwen3.pdsl does. */
	@Test(timeout = 900000)
	public void identicalExpertsMatchDenseModel() {
		Qwen3Config dense = denseConfig();
		StateDictionary denseWeights = Qwen3InferenceProfileTest.createRandomWeights(dense, 7L, false);
		StateDictionary mixtureWeights = mixtureOfDense(denseWeights, dense, new Random(8));

		Qwen3 denseModel = new Qwen3(dense, denseWeights, Qwen3Tokenizer.createTestTokenizer());
		Qwen3 mixtureModel = new Qwen3(mixtureConfig(dense), mixtureWeights,
				Qwen3Tokenizer.createTestTokenizer());

		try {
			PackedCollection embeddings = denseWeights.get("model.embed_tokens.weight");
			int[] tokens = { 3, 41, 17, 88 };

			for (int step = 0; step < STEPS; step++) {
				a(cp(denseModel.getPosition()), c((double) step)).get().run();
				a(cp(mixtureModel.getPosition()), c((double) step)).get().run();

				PackedCollection input = new PackedCollection(shape(1, dense.dim));
				a(cp(input), cp(embeddings.range(shape(dense.dim), tokens[step] * dense.dim))).get().run();

				double[] expected = denseModel.getCompiledModel().forward(input).toArray();
				double[] actual = mixtureModel.getCompiledModel().forward(input).toArray();

				Assert.assertEquals(dense.vocabSize, actual.length);
				for (int i = 0; i < expected.length; i++) {
					Assert.assertEquals("logit " + i + " at step " + step, expected[i], actual[i], 1e-4);
				}
			}
		} finally {
			denseModel.destroy();
			mixtureModel.destroy();
			denseWeights.destroy();
		}
	}

	/**
	 * Every size is read from a checkpoint, including a head size that is not the stream width
	 * divided by the head count.
	 */
	@Test(timeout = 60000)
	public void configurationIsReadFromCheckpoint() {
		Random random = new Random(9);
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("model.embed_tokens.weight", random(random, 50, 16));
		for (int layer = 0; layer < 3; layer++) {
			String prefix = "model.layers." + layer + ".";
			weights.put(prefix + "self_attn.q_norm.weight", random(random, 8));
			weights.put(prefix + "self_attn.q_proj.weight", random(random, 4 * 8, 16));
			weights.put(prefix + "self_attn.k_proj.weight", random(random, 2 * 8, 16));
			for (int e = 0; e < 5; e++) {
				weights.put(prefix + "mlp.experts." + e + ".gate_proj.weight", random(random, 6, 16));
			}
		}

		try (StateDictionary checkpoint = new StateDictionary(weights)) {
			Qwen3MoeConfig config = Qwen3MoeConfig.fromCheckpoint(checkpoint, 3, false, 5e5, 1e-5, 32);
			Assert.assertEquals(16, config.dim);
			Assert.assertEquals(6, config.hiddenDim);
			Assert.assertEquals(3, config.layerCount);
			Assert.assertEquals(4, config.headCount);
			Assert.assertEquals(2, config.kvHeadCount);
			Assert.assertEquals(8, config.headSize);
			Assert.assertEquals(50, config.vocabSize);
			Assert.assertEquals(32, config.seqLen);
			Assert.assertEquals(5, config.experts);
			Assert.assertEquals(3, config.expertsPerToken);
			Assert.assertFalse(config.renormalize);
			Assert.assertFalse(config.sharedWeights);

			Map<String, Object> settings = config.toPdslSettings();
			Assert.assertEquals(8, settings.get("head_size"));
			Assert.assertEquals(3, settings.get("experts_per_token"));
			Assert.assertEquals(false, settings.get("renormalize"));
			Assert.assertEquals(1e-5, (Double) settings.get("epsilon"), 0.0);
			Assert.assertEquals(5e5, (Double) settings.get("rope_theta"), 0.0);
			Assert.assertEquals("qwen3_moe", config.pdslModel(checkpoint));
		}
	}

	/**
	 * The settings the weights do not show are read from the decoder's section of
	 * {@code config.json}, and a section missing one of them, or giving one with another JSON
	 * type (a string, a fraction where an integer is published, or {@code null}), is rejected naming
	 * the field rather than coerced to a default.
	 *
	 * @throws JsonProcessingException if a test section cannot be parsed
	 */
	@Test(timeout = 60000)
	public void configSectionSuppliesWhatWeightsDoNotShow() throws JsonProcessingException {
		Random random = new Random(10);
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("model.embed_tokens.weight", random(random, 50, 16));
		String prefix = "model.layers.0.";
		weights.put(prefix + "self_attn.q_norm.weight", random(random, 8));
		weights.put(prefix + "self_attn.q_proj.weight", random(random, 4 * 8, 16));
		weights.put(prefix + "self_attn.k_proj.weight", random(random, 2 * 8, 16));
		for (int e = 0; e < 4; e++) {
			weights.put(prefix + "mlp.experts." + e + ".gate_proj.weight", random(random, 6, 16));
		}

		try (StateDictionary checkpoint = new StateDictionary(weights)) {
			Qwen3MoeConfig config = Qwen3MoeConfig.fromCheckpoint(checkpoint, new ObjectMapper().readTree(
					"{\"num_experts_per_tok\":2,\"norm_topk_prob\":true,\"rope_theta\":1000000,"
							+ "\"rms_norm_eps\":1e-6}"), 32);
			Assert.assertEquals(2, config.expertsPerToken);
			Assert.assertTrue(config.renormalize);
			Map<String, Object> settings = config.toPdslSettings();
			Assert.assertEquals(1e-6, (Double) settings.get("epsilon"), 0.0);
			Assert.assertEquals(1e6, (Double) settings.get("rope_theta"), 0.0);

			try {
				Qwen3MoeConfig.fromCheckpoint(checkpoint, new ObjectMapper().readTree(
						"{\"num_experts_per_tok\":2,\"rope_theta\":1000000,\"rms_norm_eps\":1e-6}"), 32);
				Assert.fail("a section without norm_topk_prob was accepted");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("norm_topk_prob"));
			}

			String[][] malformed = {
					{ "\"num_experts_per_tok\":\"2\"", "num_experts_per_tok" },
					{ "\"num_experts_per_tok\":2.5", "num_experts_per_tok" },
					{ "\"norm_topk_prob\":\"bad\"", "norm_topk_prob" },
					{ "\"rope_theta\":\"bad\"", "rope_theta" },
					{ "\"rms_norm_eps\":null", "rms_norm_eps" }
			};
			for (String[] m : malformed) {
				ObjectNode section = (ObjectNode) new ObjectMapper().readTree(
						"{\"num_experts_per_tok\":2,\"norm_topk_prob\":true,\"rope_theta\":1000000,"
								+ "\"rms_norm_eps\":1e-6}");
				section.setAll((ObjectNode) new ObjectMapper().readTree("{" + m[0] + "}"));
				try {
					Qwen3MoeConfig.fromCheckpoint(checkpoint, section, 32);
					Assert.fail("a section with " + m[0] + " was accepted");
				} catch (IllegalArgumentException expected) {
					Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("'" + m[1] + "'"));
				}
			}
		}
	}

	/**
	 * A checkpoint whose {@code model.layers} group is empty is rejected with the documented
	 * {@link IllegalArgumentException} naming the group, rather than an index error.
	 */
	@Test(timeout = 60000)
	public void missingLayersGroupIsRejected() {
		Random random = new Random(11);
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("model.embed_tokens.weight", random(random, 50, 16));

		try (StateDictionary checkpoint = new StateDictionary(weights)) {
			Qwen3MoeConfig.fromCheckpoint(checkpoint, 2, false, 1e6, 1e-6, 32);
			Assert.fail("a checkpoint with no model.layers members was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("model.layers"));
		}
	}

	/**
	 * A checkpoint whose {@code mlp.experts} group is empty is rejected with the documented
	 * {@link IllegalArgumentException} naming the group, rather than an index error.
	 */
	@Test(timeout = 60000)
	public void missingExpertsGroupIsRejected() {
		Random random = new Random(12);
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("model.embed_tokens.weight", random(random, 50, 16));
		String prefix = "model.layers.0.";
		weights.put(prefix + "self_attn.q_norm.weight", random(random, 8));
		weights.put(prefix + "self_attn.q_proj.weight", random(random, 4 * 8, 16));
		weights.put(prefix + "self_attn.k_proj.weight", random(random, 2 * 8, 16));

		try (StateDictionary checkpoint = new StateDictionary(weights)) {
			Qwen3MoeConfig.fromCheckpoint(checkpoint, 2, false, 1e6, 1e-6, 32);
			Assert.fail("a checkpoint with no mlp.experts members was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("mlp.experts"));
		}
	}

	/** Choosing more experts than a layer has is rejected. */
	@Test(timeout = 60000)
	public void choosingTooManyExpertsIsRejected() {
		try {
			new Qwen3MoeConfig(16, 6, 1, 4, 2, 8, 50, 32, 1e6, 4, 5, true, 1e-6);
			Assert.fail("choosing 5 of 4 experts was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("5 of 4"));
		}
	}

	/**
	 * An explicit head size is accepted, and passes {@link Qwen3Config#validate()} on the loading
	 * path, even when the residual width is not divisible by the head count. This is the case the
	 * explicit-head-size configuration exists for: a mixture-of-experts decoder whose attention
	 * width differs from its residual stream.
	 */
	@Test(timeout = 60000)
	public void explicitHeadSizeAllowsResidualWidthNotDivisibleByHeads() {
		Qwen3MoeConfig config = new Qwen3MoeConfig(18, 6, 1, 4, 2, 8, 50, 32, 1e6, 4, 2, true, 1e-6);
		Assert.assertEquals(8, config.headSize);
		Assert.assertEquals(18, config.dim);
		Assert.assertNotEquals(0, config.dim % config.headCount);
		config.validate();
	}

	/** A derived head size still requires the residual width to divide evenly among the heads. */
	@Test(timeout = 60000)
	public void derivedHeadSizeRejectsResidualWidthNotDivisibleByHeads() {
		try {
			new Qwen3Config(18, 54, 2, 4, 2, 100, 16);
			Assert.fail("a residual width not divisible by the head count was accepted with a derived head size");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("not divisible"));
		}
	}

	/**
	 * A configuration with no layers can be constructed, but {@link Qwen3Config#validate()} rejects
	 * it, because a decoder without layers cannot be loaded as a model.
	 */
	@Test(timeout = 60000)
	public void validateRejectsZeroLayers() {
		Qwen3Config config = new Qwen3Config(16, 48, 0, 4, 2, 100, 16);
		Assert.assertEquals(0, config.layerCount);
		try {
			config.validate();
			Assert.fail("a configuration with no layers passed validation");
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("at least one layer"));
		}
	}

	/** {@link Qwen3Config#validate()} accepts a single layer and returns the same configuration. */
	@Test(timeout = 60000)
	public void validateAcceptsOneLayerAndReturnsConfig() {
		Qwen3Config config = new Qwen3Config(16, 48, 1, 4, 2, 100, 16);
		Assert.assertSame(config, config.validate());
	}

	/**
	 * Grouped-query attention whose query heads do not group evenly over the key/value heads is
	 * rejected when the configuration is constructed, before {@link Qwen3Config#validate()} runs.
	 */
	@Test(timeout = 60000)
	public void unevenHeadGroupingIsRejectedAtConstruction() {
		try {
			new Qwen3Config(24, 72, 1, 6, 4, 100, 16);
			Assert.fail("6 query heads over 4 key/value heads was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("cannot be grouped evenly"));
		}
	}

	/**
	 * Builds a mixture-of-experts checkpoint from a dense one: the attention and norms are the
	 * dense checkpoint's, every expert of a layer holds that layer's dense feed-forward weights, each
	 * layer has a random router, and the output projection is the embedding table. The tensors other
	 * than the routers are shared with the dense checkpoint, which releases them, so the returned
	 * dictionary must not be destroyed.
	 *
	 * @param dense  the dense checkpoint
	 * @param config the dense configuration
	 * @param random the generator of the routers
	 * @return the mixture-of-experts checkpoint
	 */
	private StateDictionary mixtureOfDense(StateDictionary dense, Qwen3Config config, Random random) {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (String key : dense.keySet()) {
			if (!key.contains(".mlp.")) weights.put(key, dense.get(key));
		}
		weights.put("lm_head.weight", dense.get("model.embed_tokens.weight"));

		for (int layer = 0; layer < config.layerCount; layer++) {
			String prefix = "model.layers." + layer + ".mlp.";
			weights.put(prefix + "gate.weight", random(random, EXPERTS, config.dim));
			for (int e = 0; e < EXPERTS; e++) {
				for (String projection : new String[] { "gate_proj", "up_proj", "down_proj" }) {
					weights.put(prefix + "experts." + e + "." + projection + ".weight",
							dense.get(prefix + projection + ".weight"));
				}
			}
		}

		return new StateDictionary(weights);
	}

	/**
	 * Creates a collection of normally distributed values.
	 *
	 * @param random the generator
	 * @param dims   the shape
	 * @return the collection
	 */
	private PackedCollection random(Random random, int... dims) {
		return new PackedCollection(shape(dims)).randnFill(random);
	}
}
