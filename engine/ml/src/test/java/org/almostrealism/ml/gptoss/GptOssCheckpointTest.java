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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.almostrealism.code.NumberSystem;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.persist.assets.GgmlType;
import org.almostrealism.persist.assets.test.GgufTestFile;
import org.almostrealism.persist.assets.test.SafetensorsTestFile;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Tests of the gpt-oss checkpoint key mapping, the MXFP4 decoding of the experts, and the
 * configuration read from a published {@code config.json}, against a synthetic checkpoint with
 * the published names and shapes ({@link GptOssSyntheticCheckpoint}).
 */
public class GptOssCheckpointTest extends TestSuiteBase {
	/** The E2M1 value of each four-bit code, from the OCP Microscaling specification. */
	private static final double[] FP4 = {
			0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0,
			-0.0, -0.5, -1.0, -1.5, -2.0, -3.0, -4.0, -6.0
	};

	/** The published {@code config.json} of gpt-oss-20b, as its fields were read for this test. */
	private static final String PUBLISHED_20B = "{\"attention_bias\":true,\"experts_per_token\":4,"
			+ "\"head_dim\":64,\"hidden_size\":2880,\"intermediate_size\":2880,"
			+ "\"max_position_embeddings\":131072,\"model_type\":\"gpt_oss\",\"num_attention_heads\":64,"
			+ "\"num_experts_per_tok\":4,\"num_hidden_layers\":24,\"num_key_value_heads\":8,"
			+ "\"num_local_experts\":32,\"rms_norm_eps\":1e-05,\"rope_scaling\":{\"beta_fast\":32.0,"
			+ "\"beta_slow\":1.0,\"factor\":32.0,\"original_max_position_embeddings\":4096,"
			+ "\"rope_type\":\"yarn\",\"truncate\":false},\"rope_theta\":150000,\"sliding_window\":128,"
			+ "\"swiglu_limit\":7.0,\"tie_word_embeddings\":false,\"vocab_size\":201088}";

	/**
	 * Returns the small configuration the synthetic tests use: two layers (one sliding, one
	 * full), four query heads over two key/value heads, four experts of which two are chosen.
	 *
	 * @return the configuration
	 */
	static GptOssConfig smallConfig() {
		return new GptOssConfig(32, 32, 2, 4, 2, 8, 20, 8, 3,
				4, 2, GptOssConfig.SWIGLU_ALPHA, 7.0, 1e-5,
				150000, 32.0, 4096, 32.0, 1.0);
	}

	/** The stacked expert tensors are replaced by numbered members of the published shapes. */
	@Test(timeout = 120000)
	public void publishedNamesMapToExpertMembers() {
		GptOssConfig config = smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 11);

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			try {
				for (String key : published.keySet()) {
					boolean stacked = key.contains(".mlp.experts.");
					Assert.assertEquals(key, !stacked, checkpoint.containsKey(key));
				}

				Assert.assertEquals(Arrays.asList("0", "1", "2", "3"),
						checkpoint.group("model.layers.1.mlp.experts").members());
				Assert.assertEquals(Arrays.asList("0", "1"), checkpoint.group("model.layers").members());

				for (int layer = 0; layer < config.layerCount; layer++) {
					for (int e = 0; e < config.experts; e++) {
						String member = GptOssSyntheticCheckpoint.layerPrefix(layer) + "mlp.experts." + e + ".";
						assertShape(checkpoint, member + "gate_up_proj.weight", 2 * config.hiddenDim, config.dim);
						assertShape(checkpoint, member + "gate_up_proj.bias", 2 * config.hiddenDim);
						assertShape(checkpoint, member + "down_proj.weight", config.dim, config.hiddenDim);
						assertShape(checkpoint, member + "down_proj.bias", config.dim);
					}
				}

				String[] kept = {"model.embed_tokens.weight", "lm_head.weight", "model.norm.weight",
						"model.layers.0.self_attn.sinks", "model.layers.1.mlp.router.bias",
						"model.layers.1.self_attn.o_proj.weight"};
				for (String key : kept) {
					Assert.assertSame(key, published.get(key), checkpoint.get(key));
				}
			} finally {
				checkpoint.destroy();
			}
		}
	}

	/**
	 * A weight the published dictionary holds block-quantised is read through the checkpoint's
	 * {@link GptOssCheckpoint#producer(String)} as the dictionary dequantises it, rather than
	 * being rejected as a weight that is not a collection.
	 */
	@Test(timeout = 120000)
	public void quantisedWeightIsReadThroughProducer() throws IOException {
		GptOssConfig config = smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 14);

		ByteBuffer data = GgufTestFile.le(34).put(GgufTestFile.f16(0.5f));
		for (int i = 0; i < 32; i++) data.put((byte) i);
		StateDictionary norm = new StateDictionary(new GgufTestFile()
				.string("general.architecture", "llama")
				.uint32("general.quantization_version", 2)
				.tensor("model.norm.weight", new long[] { config.dim }, GgmlType.Q8_0.getCode(), data.array())
				.writeDirectory("model.gguf").toString());

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published.overlay(norm), config);
			try {
				double[] values = checkpoint.producer("model.norm.weight").evaluate().toArray();
				for (int i = 0; i < config.dim; i++) {
					Assert.assertEquals("element " + i, 0.5 * i, values[i], 0.0);
				}
			} finally {
				checkpoint.destroy();
			}
		} finally {
			norm.destroy();
		}
	}

	/**
	 * After setup, every expert's weights are the MXFP4 values of the published blocks and scales,
	 * decoded by hand here from the format's definition, and every expert's biases are its rows of
	 * the published stacked biases.
	 */
	@Test(timeout = 120000)
	public void expertsDecodeFromMxfp4() {
		GptOssConfig config = smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 12);

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			try {
				checkpoint.setup().get().run();

				for (int layer = 0; layer < config.layerCount; layer++) {
					assertLayerDecoded(config, published, checkpoint, layer);
				}
			} finally {
				checkpoint.destroy();
			}
		}
	}

	/**
	 * A checkpoint read from a safetensors file whose MXFP4 blocks and scales are unsigned bytes,
	 * the type the released shards hold them in, decodes like any other: the bytes read are those
	 * written, and every expert's weights are their MXFP4 values.
	 */
	@Test(timeout = 120000)
	public void unsignedByteSafetensorsDecode() throws IOException {
		GptOssConfig config = smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 16);

		try (StateDictionary written = synthetic.toStateDictionary()) {
			SafetensorsTestFile file = new SafetensorsTestFile();
			for (String key : written.keySet()) {
				PackedCollection tensor = written.get(key);
				file.tensor(key, isMxfp4(key) ? NumberSystem.U8 : NumberSystem.F32, tensor.getShape(), tensor);
			}

			try (StateDictionary published = new StateDictionary(
					file.writeDirectory("model.safetensors").toString())) {
				for (String key : written.keySet()) {
					if (!isMxfp4(key)) continue;
					Assert.assertArrayEquals(key, written.get(key).toArray(), published.get(key).toArray(), 0.0);
				}

				GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
				try {
					checkpoint.setup().get().run();

					for (int layer = 0; layer < config.layerCount; layer++) {
						assertLayerDecoded(config, published, checkpoint, layer);
					}
				} finally {
					checkpoint.destroy();
				}
			}
		}
	}

	/**
	 * Returns whether a published tensor is one the release stores as unsigned bytes.
	 *
	 * @param key the published name
	 * @return true for the packed blocks and the scales of an expert projection
	 */
	private static boolean isMxfp4(String key) {
		return key.endsWith("_blocks") || key.endsWith("_scales");
	}

	/**
	 * The setup of one layer's group decodes that layer's experts, so a block built over the group
	 * alone reads decoded weights once it is compiled with the group's setup ({@code Model.addSetup}).
	 */
	@Test(timeout = 120000)
	public void layerGroupSetupDecodesItsExperts() {
		GptOssConfig config = smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 15);

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			try {
				checkpoint.group("model.layers.1").setup().get().run();
				assertLayerDecoded(config, published, checkpoint, 1);
			} finally {
				checkpoint.destroy();
			}
		}
	}

	/**
	 * Checks that every expert of one layer holds the MXFP4 values of the published blocks and
	 * scales, decoded by hand here from the format's definition, and its rows of the published
	 * stacked biases.
	 *
	 * @param config     the configuration
	 * @param published  the checkpoint as published
	 * @param checkpoint the checkpoint whose experts have been decoded
	 * @param layer      the layer to check
	 */
	private static void assertLayerDecoded(GptOssConfig config, StateDictionary published,
										   GptOssCheckpoint checkpoint, int layer) {
		String prefix = GptOssSyntheticCheckpoint.layerPrefix(layer) + "mlp.experts.";
		for (String projection : new String[] {GptOssConfig.GATE_UP_PROJ, GptOssConfig.DOWN_PROJ}) {
			TraversalPolicy shape = config.expertProjectionShape(projection);
			double[] blocks = published.get(prefix + projection + "_blocks").toArray();
			double[] scales = published.get(prefix + projection + "_scales").toArray();
			double[] biases = published.get(prefix + projection + "_bias").toArray();
			int rows = shape.length(1);
			int cols = shape.length(2);

			for (int e = 0; e < config.experts; e++) {
				double[] weight = checkpoint.require(prefix + e + "." + projection + ".weight").toArray();
				double[] bias = checkpoint.require(prefix + e + "." + projection + ".bias").toArray();
				for (int r = 0; r < rows; r++) {
					for (int c = 0; c < cols; c++) {
						double expected = decode(blocks, scales, (e * rows + r) * cols + c);
						Assert.assertEquals(prefix + e + "." + projection + " [" + r + ", " + c + "]",
								expected, weight[r * cols + c], 0.0);
					}

					Assert.assertEquals(biases[e * rows + r], bias[r], 0.0);
				}
			}
		}
	}

	/** A published expert tensor of the wrong shape is reported by name. */
	@Test(timeout = 60000)
	public void misshapenExpertTensorIsRejected() {
		GptOssConfig config = smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 13);
		String name = "model.layers.1.mlp.experts.down_proj_scales";
		synthetic.put(name, synthetic.zero(config.experts, config.dim, 2));

		try (StateDictionary published = synthetic.toStateDictionary()) {
			new GptOssCheckpoint(published, config).destroy();
			Assert.fail("a misshapen " + name + " was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(name));
		}
	}

	/**
	 * A published checkpoint that already holds a name the checkpoint would give an expert member
	 * is rejected by that name rather than having the published tensor silently replaced.
	 */
	@Test(timeout = 60000)
	public void collidingExpertMemberIsRejected() {
		GptOssConfig config = smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 14);
		String name = "model.layers.0.mlp.experts.2.down_proj.bias";
		synthetic.put(name, synthetic.zero(config.dim));

		try (StateDictionary published = synthetic.toStateDictionary()) {
			new GptOssCheckpoint(published, config).destroy();
			Assert.fail("a published " + name + " was replaced by the decoded expert");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(name));
		}
	}

	/** The published gpt-oss-20b configuration is read field by field. */
	@Test(timeout = 60000)
	public void publishedConfigurationIsRead() throws Exception {
		GptOssConfig config = GptOssConfig.fromCheckpoint(published20b(24), 4096);
		Assert.assertEquals(2880, config.dim);
		Assert.assertEquals(2880, config.hiddenDim);
		Assert.assertEquals(24, config.layerCount);
		Assert.assertEquals(64, config.headCount);
		Assert.assertEquals(8, config.kvHeadCount);
		Assert.assertEquals(64, config.headSize);
		Assert.assertEquals(201088, config.vocabSize);
		Assert.assertEquals(128, config.slidingWindow);
		Assert.assertEquals(32, config.experts);
		Assert.assertEquals(4, config.expertsPerToken);
		Assert.assertEquals(7.0, config.swigluLimit, 0.0);
		Assert.assertEquals(GptOssConfig.SWIGLU_ALPHA, config.swigluAlpha, 0.0);
		Assert.assertEquals(1e-5, config.epsilon, 0.0);
		Assert.assertEquals(150000, config.ropeTheta, 0.0);
		Assert.assertEquals(32.0, config.ropeFactor, 0.0);
		Assert.assertEquals(4096, config.ropeOriginalContext);
		Assert.assertEquals(32.0, config.ropeBetaFast, 0.0);
		Assert.assertEquals(1.0, config.ropeBetaSlow, 0.0);
		Assert.assertFalse(config.sharedWeights);

		Map<String, Object> settings = config.toPdslSettings();
		Assert.assertEquals(128, settings.get("sliding_rows"));
		Assert.assertEquals(64, settings.get("head_size"));
		Assert.assertEquals(GptOssConfig.fromCheckpoint(published20b(24), 64).getSlidingRows(), 64);
		Assert.assertEquals(Arrays.asList(32, 2880, 2880),
				dims(config.expertProjectionShape(GptOssConfig.DOWN_PROJ)));
		Assert.assertEquals(Arrays.asList(32, 5760, 2880),
				dims(config.expertProjectionShape(GptOssConfig.GATE_UP_PROJ)));
	}

	/** A configuration whose layers do not alternate as gpt_oss.pdsl computes them is rejected. */
	@Test(timeout = 60000)
	public void layerTypesMustAlternate() throws Exception {
		ObjectNode swapped = published20b(24);
		((ArrayNode) swapped.get("layer_types")).set(0, GptOssConfig.FULL_ATTENTION);
		assertRejected(swapped, "Layer 0");

		ObjectNode odd = published20b(3);
		odd.put("num_hidden_layers", 3);
		assertRejected(odd, "even");

		ObjectNode linear = published20b(24);
		((ObjectNode) linear.get("rope_scaling")).put("rope_type", "linear");
		assertRejected(linear, "yarn");
	}

	/**
	 * YaRN with rounded ramp bounds, which the decoder does not compute, is rejected, and so is a
	 * {@code rope_scaling} section without the option, since YaRN rounds them by default.
	 */
	@Test(timeout = 60000)
	public void truncatedYarnIsRejected() throws Exception {
		ObjectNode rounded = published20b(24);
		((ObjectNode) rounded.get("rope_scaling")).put("truncate", true);
		assertRejected(rounded, "truncate");

		ObjectNode unstated = published20b(24);
		((ObjectNode) unstated.get("rope_scaling")).remove("truncate");
		assertRejected(unstated, "truncate");
	}

	/**
	 * A window of no tokens, and a router that chooses no experts or more than there are, are
	 * rejected; choosing every expert is accepted. A projection the experts do not have has no
	 * shape.
	 */
	@Test(timeout = 60000)
	public void impossibleSizesAreRejected() throws Exception {
		ObjectNode window = published20b(24);
		window.put("sliding_window", 0);
		assertRejected(window, "sliding window");

		ObjectNode choice = published20b(24);
		choice.put("num_experts_per_tok", 0);
		assertRejected(choice, "Cannot choose 0 of 32");
		choice.put("num_experts_per_tok", 33);
		assertRejected(choice, "Cannot choose 33 of 32");
		choice.put("num_experts_per_tok", 32);
		GptOssConfig config = GptOssConfig.fromCheckpoint(choice, 64);
		Assert.assertEquals(32, config.expertsPerToken);

		try {
			config.expertProjectionShape("up_proj");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("up_proj"));
			return;
		}

		Assert.fail("up_proj was given a shape");
	}

	/**
	 * Returns the published gpt-oss-20b configuration with a given number of alternating layer
	 * types.
	 *
	 * @param layerTypes the number of {@code layer_types} entries
	 * @return the parsed configuration
	 * @throws Exception if the JSON cannot be parsed
	 */
	private static ObjectNode published20b(int layerTypes) throws Exception {
		ObjectNode config = (ObjectNode) new ObjectMapper().readTree(PUBLISHED_20B);
		ArrayNode types = config.putArray("layer_types");
		for (int i = 0; i < layerTypes; i++) {
			types.add(i % 2 == 0 ? GptOssConfig.SLIDING_ATTENTION : GptOssConfig.FULL_ATTENTION);
		}

		return config;
	}

	/**
	 * Requires a configuration to be rejected with a message naming the problem.
	 *
	 * @param config   the configuration
	 * @param fragment text the message must contain
	 */
	private static void assertRejected(JsonNode config, String fragment) {
		try {
			GptOssConfig.fromCheckpoint(config, 64);
			Assert.fail("accepted a configuration expected to fail on " + fragment);
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(fragment));
		}
	}

	/**
	 * Decodes one MXFP4 value from its definition: value {@code k} of a block is the low four bits
	 * of byte {@code k / 2} for even {@code k} and the high four bits for odd {@code k}, an E2M1
	 * code, scaled by two to the power of the block's exponent less 127.
	 *
	 * @param blocks the packed bytes, flattened
	 * @param scales the exponents, flattened
	 * @param index  the flat index of the value in the decoded tensor
	 * @return the value
	 */
	private static double decode(double[] blocks, double[] scales, int index) {
		int block = index / GgmlType.MXFP4.getBlockSize();
		int k = index % GgmlType.MXFP4.getBlockSize();
		int packed = (int) blocks[block * GgmlType.MXFP4_BLOCK_BYTES + k / 2];
		int code = k % 2 == 0 ? packed & 0xF : packed >> 4;
		return FP4[code] * Math.pow(2.0, scales[block] - 127);
	}

	/**
	 * Requires a weight of the checkpoint to have a shape.
	 *
	 * @param checkpoint the checkpoint
	 * @param key        the weight
	 * @param dims       the expected shape
	 */
	private void assertShape(GptOssCheckpoint checkpoint, String key, int... dims) {
		PackedCollection weight = checkpoint.require(key);
		Assert.assertTrue(key + " is " + weight.getShape(), weight.getShape().equalsIgnoreAxis(shape(dims)));
	}

	/**
	 * Returns the sizes of a shape.
	 *
	 * @param shape the shape
	 * @return its sizes
	 */
	private static List<Integer> dims(TraversalPolicy shape) {
		Integer[] sizes = new Integer[shape.getDimensions()];
		for (int i = 0; i < sizes.length; i++) {
			sizes[i] = shape.length(i);
		}

		return Arrays.asList(sizes);
	}
}
