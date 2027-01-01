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

package org.almostrealism.ml.mdlm;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * Tests of the checkpoint key mapping of {@link MaskedDiffusionConfig}: the names and shapes it
 * declares for the released {@code kuleshov-group/mdlm-owt} checkpoint are exactly those of the
 * checkpoint's safetensors header (recorded, names and shapes only, in
 * {@code mdlm/mdlm-owt-tensors.txt}); a synthetic checkpoint written in the published safetensors
 * format under those names loads through {@link StateDictionary} and builds the model; and a
 * checkpoint missing a tensor or holding one of the wrong shape is rejected.
 */
public class MaskedDiffusionConfigTest extends TestSuiteBase {
	/** Classpath location of the published tensor list. */
	private static final String PUBLISHED_TENSORS = "/mdlm/mdlm-owt-tensors.txt";

	/** Number of tensors in the released checkpoint. */
	private static final int PUBLISHED_TENSOR_COUNT = 131;

	/** Number of weights in the released checkpoint, the rotary frequencies included. */
	private static final long PUBLISHED_WEIGHT_COUNT = 169627250L;

	/** A small configuration of the same architecture. */
	private final MaskedDiffusionConfig tiny = new MaskedDiffusionConfig(12, 11, 6, 8, 2, 2, 4, 1, false);

	/**
	 * The released configuration declares every published tensor, with its published shape, and
	 * nothing else; every published tensor is single precision; and the parameter count is the
	 * published total less the 32 rotary frequencies, which are a buffer and not a parameter.
	 *
	 * @throws IOException if the tensor list cannot be read
	 */
	@Test(timeout = 60000)
	public void keyMappingMatchesPublishedCheckpoint() throws IOException {
		Map<String, TraversalPolicy> published = new LinkedHashMap<>();
		long total = 0;
		try (InputStream in = getClass().getResourceAsStream(PUBLISHED_TENSORS)) {
			Assert.assertNotNull(PUBLISHED_TENSORS + " is missing", in);
			BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
			for (String line : reader.lines().collect(Collectors.toList())) {
				if (line.isBlank() || line.startsWith("#")) continue;

				String[] fields = line.trim().split("\\s+");
				Assert.assertEquals(line, "F32", fields[1]);
				TraversalPolicy shape = new TraversalPolicy(Arrays.stream(fields[2].split(","))
						.mapToInt(Integer::parseInt).toArray());
				published.put(fields[0], shape);
				total += shape.getTotalSize();
			}
		}

		Assert.assertEquals(PUBLISHED_TENSOR_COUNT, published.size());
		Assert.assertEquals(PUBLISHED_WEIGHT_COUNT, total);

		MaskedDiffusionConfig released = MaskedDiffusionConfig.mdlmOwt(1024, 1);
		Map<String, TraversalPolicy> declared = released.getWeightShapes();
		Assert.assertEquals(published.keySet(), declared.keySet());
		published.forEach((key, shape) ->
				Assert.assertArrayEquals(key, shape.extent(), declared.get(key).extent()));
		Assert.assertEquals(PUBLISHED_WEIGHT_COUNT - released.headSize / 2, released.getParameterCount());
		Assert.assertEquals(50257, released.maskIndex);
		Assert.assertEquals(released.vocabSize - 1, released.maskIndex);
	}

	/**
	 * A synthetic checkpoint written as a safetensors file under the published names loads through
	 * {@link StateDictionary}, keeps every value, passes the configuration's check, and builds the
	 * model.
	 *
	 * @throws IOException if the checkpoint cannot be written or read
	 */
	@Test(timeout = 5 * 60000)
	public void syntheticSafetensorsCheckpointLoads() throws IOException {
		StateDictionary created = tiny.createWeights(MaskedDiffusionConfig.ROPE_BASE, 0.1, new Random(3));
		Path dir = Files.createTempDirectory("mdlm-checkpoint");
		dir.toFile().deleteOnExit();
		Path file = dir.resolve("model.safetensors");
		file.toFile().deleteOnExit();
		Files.write(file, safetensors(created, tiny.getWeightShapes()));

		try (StateDictionary loaded = new StateDictionary(dir.toString())) {
			tiny.requireWeights(loaded);
			for (String key : tiny.getWeightShapes().keySet()) {
				Assert.assertArrayEquals(key, created.get(key).toArray(), loaded.get(key).toArray(), 1e-7);
			}

			MaskedDiffusionLanguageModel model = new MaskedDiffusionLanguageModel(tiny, loaded);
			Assert.assertEquals(tiny.getOutputShape(), model.getOutputShape());
		} finally {
			created.destroy();
		}
	}

	/**
	 * Created weights hold the rotary frequencies of the requested base and ones for every LayerNorm
	 * scale, and draw the rest: no other weight is constant.
	 */
	@Test(timeout = 60000)
	public void createdWeightsFollowTheirRole() {
		try (StateDictionary created = tiny.createWeights(MaskedDiffusionConfig.ROPE_BASE, 0.1, new Random(3))) {
			tiny.requireWeights(created);
			for (String key : tiny.getWeightShapes().keySet()) {
				double[] values = created.get(key).toArray();
				if (key.equals(MaskedDiffusionConfig.INV_FREQ_KEY)) {
					for (int i = 0; i < values.length; i++) {
						double expected = Math.pow(MaskedDiffusionConfig.ROPE_BASE, -2.0 * i / tiny.headSize);
						Assert.assertEquals(key, expected, values[i], 1e-5);
					}
				} else {
					boolean ones = Arrays.stream(values).allMatch(v -> v == 1.0);
					Assert.assertEquals(key, key.contains("norm"), ones);
					Assert.assertEquals(key, ones, Arrays.stream(values).distinct().count() == 1);
				}
			}
		}
	}

	/**
	 * A seed draws the weights in the order the configuration declares them, not in alphabetical
	 * order of their names: the weights it gives are those of one pass over
	 * {@link MaskedDiffusionConfig#getWeightShapes()}. More than ten blocks are declared, since their
	 * numeric and alphabetical orders differ.
	 */
	@Test(timeout = 120000)
	public void createdWeightsAreDrawnInDeclaredOrder() {
		MaskedDiffusionConfig config = new MaskedDiffusionConfig(12, 11, 6, 8, 2, 11, 4, 1, false);
		Random random = new Random(3);

		try (StateDictionary created = config.createWeights(MaskedDiffusionConfig.ROPE_BASE, 0.1, new Random(3))) {
			config.getWeightShapes().forEach((key, shape) -> {
				if (key.contains("norm") || key.equals(MaskedDiffusionConfig.INV_FREQ_KEY)) return;

				try (PackedCollection expected = randn(shape, 0.0, 0.1, random).evaluate()) {
					Assert.assertArrayEquals(key, expected.toArray(), created.get(key).toArray(), 1e-6);
				}
			});
		}
	}

	/**
	 * A checkpoint missing any one tensor, or holding a tensor of the wrong shape, is rejected when
	 * the model is created, with a message naming the tensor.
	 */
	@Test(timeout = 60000)
	public void rejectsIncompatibleCheckpoint() {
		StateDictionary created = tiny.createWeights(MaskedDiffusionConfig.ROPE_BASE, 0.1, new Random(3));
		try {
			for (String key : tiny.getWeightShapes().keySet()) {
				Map<String, PackedCollection> missing = new HashMap<>(created.getAllWeights());
				missing.remove(key);
				assertRejected(key, () -> new MaskedDiffusionLanguageModel(tiny, new StateDictionary(missing)));
			}

			String qkv = tiny.blockKey(1, "attn_qkv.weight");
			Map<String, PackedCollection> transposed = new HashMap<>(created.getAllWeights());
			transposed.put(qkv, new PackedCollection(shape(tiny.dim, 3 * tiny.dim)));
			assertRejected(qkv, () -> new MaskedDiffusionLanguageModel(tiny, new StateDictionary(transposed)));
			assertRejected("weights", () -> new MaskedDiffusionLanguageModel(tiny, null));
		} finally {
			created.destroy();
		}
	}

	/**
	 * A configuration with an odd head dimension, a non-positive conditioning width or batch size, or
	 * a mask index outside the vocabulary is rejected when it is created.
	 */
	@Test(timeout = 60000)
	public void rejectsInvalidSizes() {
		assertRejected("head dimension", () -> new MaskedDiffusionConfig(12, 11, 6, 6, 2, 2, 4, 1, false));
		assertRejected("condDim", () -> new MaskedDiffusionConfig(12, 11, 6, 8, 2, 2, 0, 1, false));
		assertRejected("batchSize", () -> new MaskedDiffusionConfig(12, 11, 6, 8, 2, 2, 4, 0, false));
		assertRejected("Mask index -1", () -> new MaskedDiffusionConfig(12, -1, 6, 8, 2, 2, 4, 1, false));
		assertRejected("Mask index 12", () -> new MaskedDiffusionConfig(12, 12, 6, 8, 2, 2, 4, 1, false));
	}

	/**
	 * A configuration resized for another sequence length and batch size keeps every architectural
	 * size, and therefore the weight mapping, while its input and output shapes follow the new sizes.
	 */
	@Test(timeout = 60000)
	public void withSequenceKeepsArchitecture() {
		MaskedDiffusionConfig resized = tiny.withSequence(10, 3);
		Assert.assertEquals(10, resized.seqLen);
		Assert.assertEquals(3, resized.batchSize);
		Assert.assertEquals(tiny.vocabSize, resized.vocabSize);
		Assert.assertEquals(tiny.maskIndex, resized.maskIndex);
		Assert.assertEquals(tiny.dim, resized.dim);
		Assert.assertEquals(tiny.headCount, resized.headCount);
		Assert.assertEquals(tiny.layerCount, resized.layerCount);
		Assert.assertEquals(tiny.condDim, resized.condDim);
		Assert.assertEquals(tiny.timeConditioning, resized.timeConditioning);
		Assert.assertEquals(tiny.getWeightShapes(), resized.getWeightShapes());
		Assert.assertEquals(new TraversalPolicy(3, 10), resized.getInputShape());
		Assert.assertEquals(new TraversalPolicy(3, 1), resized.getNoiseLevelShape());
		Assert.assertEquals(new TraversalPolicy(3, 10, 12), resized.getOutputShape());
	}

	/**
	 * Asserts that an action throws {@link IllegalArgumentException} with a message naming
	 * {@code subject}.
	 *
	 * @param subject text the message must contain
	 * @param action  the action
	 */
	private void assertRejected(String subject, Runnable action) {
		try {
			action.run();
			Assert.fail("Expected IllegalArgumentException naming " + subject);
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(subject));
		}
	}

	/**
	 * Serializes weights in the safetensors format the published checkpoint uses: an eight-byte
	 * little-endian header length, a JSON header giving each tensor's dtype, shape and byte range,
	 * and the little-endian single-precision values.
	 *
	 * @param weights the weights
	 * @param shapes  the tensors to write, with their shapes, in order
	 * @return the file contents
	 */
	private static byte[] safetensors(StateDictionary weights, Map<String, TraversalPolicy> shapes) {
		StringBuilder header = new StringBuilder("{");
		long offset = 0;
		for (Map.Entry<String, TraversalPolicy> entry : shapes.entrySet()) {
			long size = 4L * entry.getValue().getTotalSize();
			if (header.length() > 1) header.append(',');
			header.append('"').append(entry.getKey()).append("\":{\"dtype\":\"F32\",\"shape\":")
					.append(Arrays.toString(entry.getValue().extent()).replace(" ", ""))
					.append(",\"data_offsets\":[").append(offset).append(',').append(offset + size).append("]}");
			offset += size;
		}

		header.append('}');
		byte[] json = header.toString().getBytes(StandardCharsets.UTF_8);
		ByteBuffer buffer = ByteBuffer.allocate((int) (8 + json.length + offset)).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putLong(json.length).put(json);
		for (String key : shapes.keySet()) {
			for (double value : weights.get(key).toArray()) buffer.putFloat((float) value);
		}

		return buffer.array();
	}
}
